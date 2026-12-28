package pl.coderion.mongorestorecheck.restore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.PullResponseItem;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.Volume;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import pl.coderion.mongorestorecheck.config.RestoreCheckProperties;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.BackupTransfer;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.Network;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.Target;
import pl.coderion.mongorestorecheck.restore.DumpInfo.Format;
import pl.coderion.mongorestorecheck.source.BackupHandle;

/**
 * Restores a backup inside a throwaway MongoDB container.
 *
 * <p>Design notes:
 *
 * <ul>
 *   <li>{@code mongorestore} runs <em>inside</em> the container, so the tools and the server come
 *       from the same image.
 *   <li>The backup file is streamed into the container, or bind-mounted read-only ({@code
 *       docker.backup-transfer}); it is never loaded into memory.
 *   <li>The container has no network: the driver goes through {@code docker exec} ({@link
 *       ExecTunnel}). Authentication is on, the password is random and never logged.
 *   <li>The TTL monitor is off, so that expired documents of the backup are not deleted before they
 *       are checked.
 *   <li>Containers carry labels so that leftovers of crashed runs can be found and removed.
 * </ul>
 */
public class DockerDatabaseRestorer implements DatabaseRestorer {

    public static final String LABEL = "pl.coderion.mongo-restore-check";
    public static final String LABEL_RUN = LABEL + ".run-id";
    public static final String LABEL_TARGET = LABEL + ".target";

    // not "root": a dump with users may bring one of that name
    static final String USER = "mongo-restore-check";
    private static final String BACKUP_PATH = "/backup/dump";
    private static final int PORT = 27017;

    /** Unpacks a tar of a dump directory and restores it; $1 is the directory inside the tar. */
    private static final String TAR_SCRIPT =
            """
            set -eo pipefail
            root=$1; shift
            mkdir -p /tmp/dump
            tar -xf /backup/dump -C /tmp/dump
            exec mongorestore "$@" --dir="/tmp/dump/$root"
            """;

    /**
     * The entrypoint of the image first runs a temporary server to create the user; only the final
     * server is process 1 and named mongod.
     */
    private static final String READY_SCRIPT =
            """
            [ "$(cat /proc/1/comm)" = mongod ] || exit 1
            shell=$(command -v mongosh || command -v mongo) || exit 1
            exec "$shell" --quiet --host 127.0.0.1 -u "$1" -p "$MRC_PASSWORD" \
              --authenticationDatabase admin admin --eval 'print(db.version())'
            """;

    private static final Pattern FAILED_DOCUMENTS =
            Pattern.compile("([1-9]\\d*) document\\(s\\) failed to restore");

    // the key of a duplicate, or the details of a failed document validation: up to the line end
    private static final Pattern QUOTED_VALUES =
            Pattern.compile("(dup key:|errInfo:|keyValue:)[^\\r\\n]*");

    private static final Logger log = LoggerFactory.getLogger(DockerDatabaseRestorer.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final DockerClient docker;
    private final RestoreCheckProperties.Docker cfg;
    private final Set<String> activeContainers = ConcurrentHashMap.newKeySet();

    public DockerDatabaseRestorer(DockerClient docker, RestoreCheckProperties props) {
        this.docker = docker;
        this.cfg = props.docker();
    }

    @Override
    public void preflight() {
        try {
            docker.pingCmd().exec();
        } catch (Exception e) {
            throw new EnvironmentException(
                    "Docker is not reachable: "
                            + e.getMessage()
                            + " (check DOCKER_HOST or the Docker socket mount)",
                    e);
        }
    }

    @Override
    public int cleanupStale() {
        int removed = 0;
        try {
            List<Container> stale =
                    docker.listContainersCmd()
                            .withShowAll(true)
                            .withLabelFilter(Map.of(LABEL, "true"))
                            .exec();
            Instant cutoff = Instant.now().minus(cfg.staleContainerAge());
            for (Container c : stale) {
                if (activeContainers.contains(c.getId())) {
                    continue;
                }
                if (Instant.ofEpochSecond(c.getCreated()).isBefore(cutoff)) {
                    log.warn(
                            "Removing stale container {} left by an interrupted run",
                            c.getId().substring(0, 12));
                    removeContainer(c.getId());
                    removed++;
                }
            }
        } catch (RuntimeException e) {
            log.warn("Could not clean up stale containers: {}", e.getMessage());
        }
        return removed;
    }

    @PreDestroy
    void destroy() {
        for (String id : Set.copyOf(activeContainers)) {
            removeContainer(id);
        }
    }

    @Override
    public RestoredDatabase restore(
            Target target, BackupHandle backup, DumpContents dump, String runId) {
        List<String> warnings = new ArrayList<>();
        String password = randomPassword();
        long startedAt = System.nanoTime();
        String containerId = null;
        String serverVersion = null;
        try {
            pullIfMissing(target.image());
            Access access = access();
            Created created = createContainer(target, backup.file(), password, runId, access);
            containerId = created.id();
            docker.startContainerCmd(containerId).exec();

            serverVersion = waitUntilReady(containerId, password, target.startupTimeout());
            if (access == Access.EXEC) {
                requireTunnelTools(containerId, password, target.image());
            }
            Integer sourceMajor = dump.info().serverMajor();
            Integer targetMajor = DumpInfo.majorOf(serverVersion);
            if (sourceMajor != null && targetMajor != null && sourceMajor > targetMajor) {
                warnings.add(
                        "Dump was taken from MongoDB "
                                + sourceMajor
                                + " which is newer than the target "
                                + targetMajor
                                + "; restoring into an older server is not supported by MongoDB");
            }
            long startupMillis = startupMillis(startedAt, System.nanoTime(), created.copyNanos());

            long restoreStart = System.nanoTime();
            ExecResult result =
                    exec(
                            containerId,
                            password,
                            target.restoreTimeout(),
                            restoreCommand(target, dump, password));
            long restoreMillis = Duration.ofNanos(System.nanoTime() - restoreStart).toMillis();
            // mongorestore exits with 0 even if single documents could not be inserted
            boolean failedDocuments = FAILED_DOCUMENTS.matcher(result.stderr()).find();
            if (result.exitCode() != 0 || failedDocuments) {
                throw new RestoreException(
                        "Restore failed (exit code "
                                + result.exitCode()
                                + "): "
                                + redact(result.errorSummary(), password),
                        restoreMillis,
                        serverVersion,
                        warnings,
                        null);
            }
            Route route = route(containerId, access, password);
            String id = containerId;
            return new RestoredDatabase(
                    route.connectionString(),
                    () -> {
                        route.close().run();
                        activeContainers.remove(id);
                        removeContainer(id);
                    },
                    startupMillis,
                    restoreMillis,
                    serverVersion,
                    warnings);
        } catch (RestoreException e) {
            cleanupAfterFailure(containerId);
            throw e;
        } catch (Exception e) {
            cleanupAfterFailure(containerId);
            throw new RestoreException(describe(e), 0, serverVersion, warnings, e);
        }
    }

    /**
     * The error text ends up in reports and notifications, so the password and the values that
     * mongorestore quotes from documents are removed.
     */
    static String redact(String error, String password) {
        return QUOTED_VALUES.matcher(error.replace(password, "***")).replaceAll("$1 {...}");
    }

    // ---- container lifecycle ------------------------------------------------------------------

    private Created createContainer(
            Target target, Path backupFile, String password, String runId, Access access)
            throws IOException, InterruptedException {
        List<String> cmd =
                new ArrayList<>(List.of("mongod", "--setParameter", "ttlMonitorEnabled=false"));
        cmd.addAll(target.serverArgs());
        List<String> env =
                List.of(
                        "MONGO_INITDB_ROOT_USERNAME=" + USER,
                        "MONGO_INITDB_ROOT_PASSWORD=" + password);
        return createWithFiles(
                containerCommand(target, runId, access).withEnv(env).withCmd(cmd),
                Map.of(BACKUP_PATH, backupFile),
                target.restoreTimeout());
    }

    /** A created container and how long copying files into it took. */
    private record Created(String id, long copyNanos) {}

    /** Time to a ready server; copying the backup grows with its size, so it is not included. */
    static long startupMillis(long startedAt, long now, long copyNanos) {
        return Duration.ofNanos(now - startedAt - copyNanos).toMillis();
    }

    /**
     * Creates the container and makes the files available at the given paths, read-only mounted or
     * copied. The container is registered as active; it is removed again if the files cannot be
     * provided.
     */
    private Created createWithFiles(
            CreateContainerCmd create, Map<String, Path> files, Duration copyTimeout)
            throws IOException, InterruptedException {
        boolean mount = cfg.backupTransfer() == BackupTransfer.MOUNT;
        if (mount) {
            create.getHostConfig()
                    .withBinds(
                            files.entrySet().stream()
                                    .map(f ->
                                            new Bind(
                                                    f.getValue().toAbsolutePath().toString(),
                                                    new Volume(f.getKey()),
                                                    AccessMode.ro))
                                    .toArray(Bind[]::new));
        }
        String id = create.exec().getId();
        activeContainers.add(id);
        boolean ready = false;
        try {
            long copyNanos = 0;
            if (!mount) {
                long copyStart = System.nanoTime();
                ContainerFiles.copy(docker, id, files, name -> true, copyTimeout);
                copyNanos = System.nanoTime() - copyStart;
                log.info(
                        "Copied the backup into the container in {} ms",
                        Duration.ofNanos(copyNanos).toMillis());
            }
            ready = true;
            return new Created(id, copyNanos);
        } finally {
            if (!ready) {
                cleanupAfterFailure(id);
            }
        }
    }

    /** The parts every throwaway container shares: name, labels and port. */
    private CreateContainerCmd containerCommand(Target target, String runId, Access access) {
        HostConfig host = HostConfig.newHostConfig();
        ExposedPort port = ExposedPort.tcp(PORT);
        if (access == Access.EXEC) {
            // the restored data is real: nothing in this container can send it anywhere
            host.withNetworkMode("none");
        } else if (access == Access.PUBLISHED_PORT) {
            host.withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), port));
        }
        return docker.createContainerCmd(target.image())
                .withName("mrc-" + runId + "-" + sanitize(target.name()))
                .withLabels(Map.of(LABEL, "true", LABEL_RUN, runId, LABEL_TARGET, target.name()))
                .withExposedPorts(port)
                .withHostConfig(host);
    }

    private void cleanupAfterFailure(String containerId) {
        if (containerId != null) {
            activeContainers.remove(containerId);
            removeContainer(containerId);
        }
    }

    void removeContainer(String id) {
        try {
            docker.removeContainerCmd(id).withForce(true).withRemoveVolumes(true).exec();
        } catch (NotFoundException e) {
            // already gone
        } catch (RuntimeException e) {
            log.warn(
                    "Could not remove container {}: {}",
                    id.substring(0, Math.min(12, id.length())),
                    e.getMessage());
        }
    }

    private void pullIfMissing(String image) throws InterruptedException {
        try {
            docker.inspectImageCmd(image).exec();
            return;
        } catch (NotFoundException e) {
            log.info("Pulling image {}", image);
        }
        boolean done =
                docker.pullImageCmd(image)
                        .exec(new ResultCallback.Adapter<PullResponseItem>())
                        .awaitCompletion(cfg.pullTimeout().toMillis(), TimeUnit.MILLISECONDS);
        if (!done) {
            throw new RestoreException("Pulling image " + image + " timed out");
        }
        try {
            docker.inspectImageCmd(image).exec();
        } catch (NotFoundException e) {
            throw new RestoreException(
                    "Image " + image + " could not be pulled (does the tag exist?)");
        }
    }

    // ---- readiness and connection
    // ----------------------------------------------------------------
    /**
     * @return the server version
     */
    private String waitUntilReady(String containerId, String password, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            InspectContainerResponse info = docker.inspectContainerCmd(containerId).exec();
            if (!Boolean.TRUE.equals(info.getState().getRunning())) {
                throw new RestoreException(
                        "Container exited during startup: " + logTail(containerId));
            }
            ExecResult r =
                    exec(
                            containerId,
                            password,
                            Duration.ofSeconds(30),
                            "bash",
                            "-c",
                            READY_SCRIPT,
                            "mrc-ready",
                            USER);
            if (r.exitCode() == 0) {
                return r.stdout().trim();
            }
            Thread.sleep(500);
        }
        throw new RestoreException(
                "MongoDB did not become ready within " + timeout + ": " + logTail(containerId));
    }

    /** How the driver gets to the database; without a network there is only one way. */
    private enum Access {
        EXEC,
        PUBLISHED_PORT,
        CONTAINER_IP
    }

    private Access access() {
        if (cfg.network() == Network.NONE) {
            return Access.EXEC;
        }
        boolean containerIp =
                switch (cfg.connectMode()) {
                    case CONTAINER_IP -> true;
                    case PUBLISHED_PORT -> false;
                    case AUTO -> Files.exists(Path.of("/.dockerenv"));
                };
        return containerIp ? Access.CONTAINER_IP : Access.PUBLISHED_PORT;
    }

    /** Where the driver connects to, and how to shut that way again. */
    private record Route(String connectionString, Runnable close) {}

    private Route route(String containerId, Access access, String password) throws IOException {
        if (access == Access.EXEC) {
            ExecTunnel tunnel = ExecTunnel.open(docker, containerId);
            return new Route(connectionString("127.0.0.1", tunnel.port(), password), tunnel::close);
        }
        InspectContainerResponse info = docker.inspectContainerCmd(containerId).exec();
        if (access == Access.PUBLISHED_PORT) {
            Ports.Binding[] bindings =
                    info.getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(PORT));
            if (bindings == null || bindings.length == 0) {
                throw new RestoreException("Docker did not publish the MongoDB port");
            }
            return new Route(
                    connectionString("127.0.0.1", bindings[0].getHostPortSpec(), password),
                    () -> {});
        }
        String ip = info.getNetworkSettings().getIpAddress();
        if (ip == null || ip.isBlank()) {
            ip =
                    info.getNetworkSettings().getNetworks().values().stream()
                            .map(n -> n.getIpAddress())
                            .filter(a -> a != null && !a.isBlank())
                            .findFirst()
                            .orElse(null);
        }
        if (ip == null) {
            throw new RestoreException("Could not determine the container IP address");
        }
        return new Route(connectionString(ip, PORT, password), () -> {});
    }

    /** The password is hex, so it needs no encoding. */
    private static String connectionString(String host, Object port, String password) {
        return "mongodb://"
                + USER
                + ":"
                + password
                + "@"
                + host
                + ":"
                + port
                + "/?authSource=admin&directConnection=true";
    }

    // ---- commands -----------------------------------------------------------------------------

    static String[] restoreCommand(Target target, DumpContents dump, String password) {
        List<String> options =
                new ArrayList<>(
                        List.of(
                                "--host=127.0.0.1",
                                "--port=" + PORT,
                                "--username=" + USER,
                                "--password=" + password,
                                "--authenticationDatabase=admin",
                                "--stopOnError"));
        if (dump.info().gzip()) {
            options.add("--gzip");
        }
        if (dump.oplog()) {
            // mongorestore refuses to filter namespaces together with the oplog
            options.add("--oplogReplay");
        } else {
            // users and roles of the source are not part of the check
            options.add("--nsExclude=admin.system.*");
        }
        if (target.jobs() > 1) {
            options.add("--numParallelCollections=" + target.jobs());
            options.add("--numInsertionWorkersPerCollection=" + target.jobs());
        }
        options.addAll(target.restoreArgs());

        List<String> cmd = new ArrayList<>();
        if (dump.info().format() == Format.TAR) {
            cmd.addAll(List.of("bash", "-c", TAR_SCRIPT, "mrc-restore", dump.info().root()));
        } else {
            cmd.add("mongorestore");
            options.add("--archive=" + BACKUP_PATH);
        }
        cmd.addAll(options);
        return cmd.toArray(String[]::new);
    }

    private record ExecResult(long exitCode, String stdout, String stderr) {
        String errorSummary() {
            String text = (stderr.isBlank() ? stdout : stderr).trim();
            return text.isEmpty() ? "no output" : text;
        }
    }

    private ExecResult exec(String containerId, String password, Duration timeout, String... cmd) {
        try {
            String execId =
                    docker.execCreateCmd(containerId)
                            .withUser("root")
                            .withAttachStdout(true)
                            .withAttachStderr(true)
                            .withEnv(List.of("MRC_PASSWORD=" + password))
                            .withCmd(cmd)
                            .exec()
                            .getId();
            Tail out = new Tail(8_000);
            Tail err = new Tail(8_000);
            var callback =
                    new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            (frame.getStreamType() == StreamType.STDERR ? err : out)
                                    .append(frame.getPayload());
                        }
                    };
            docker.execStartCmd(execId).exec(callback);
            if (!callback.awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                callback.close();
                throw new RestoreException("Command timed out after " + timeout + ": " + cmd[0]);
            }
            InspectExecResponse inspect = docker.inspectExecCmd(execId).exec();
            for (int i = 0; i < 50 && Boolean.TRUE.equals(inspect.isRunning()); i++) {
                Thread.sleep(100);
                inspect = docker.inspectExecCmd(execId).exec();
            }
            Long code = inspect.getExitCodeLong();
            return new ExecResult(code == null ? -1 : code, out.toString(), err.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RestoreException("Interrupted");
        } catch (IOException e) {
            throw new RestoreException("Docker exec failed: " + e.getMessage());
        }
    }

    private String logTail(String containerId) {
        try {
            Tail tail = new Tail(2_000);
            docker.logContainerCmd(containerId)
                    .withStdOut(true)
                    .withStdErr(true)
                    .withTail(20)
                    .exec(
                            new ResultCallback.Adapter<Frame>() {
                                @Override
                                public void onNext(Frame f) {
                                    tail.append(f.getPayload());
                                }
                            })
                    .awaitCompletion(10, TimeUnit.SECONDS);
            return tail.toString().trim();
        } catch (Exception e) {
            return "(logs unavailable)";
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** Fails early and readably when {@link ExecTunnel} cannot work in this image. */
    private void requireTunnelTools(String containerId, String password, String image) {
        boolean usable;
        try {
            usable =
                    exec(
                                            containerId,
                                            password,
                                            Duration.ofSeconds(30),
                                            "bash",
                                            "-c",
                                            "command -v dd && id -u mongodb")
                                    .exitCode()
                            == 0;
        } catch (RuntimeException e) {
            log.debug("Could not look for bash and dd: {}", e.getMessage());
            usable = false;
        }
        // a container that has already stopped is reported by whoever waits for it
        if (!usable
                && Boolean.TRUE.equals(
                        docker.inspectContainerCmd(containerId).exec().getState().getRunning())) {
            throw new RestoreException(
                    "The image "
                            + image
                            + " lacks bash, dd or the mongodb user, which are needed to reach a"
                            + " database without a network; use another image or set"
                            + " docker.network: bridge");
        }
    }

    private static String randomPassword() {
        byte[] bytes = new byte[18];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String sanitize(String name) {
        return name.replaceAll("[^A-Za-z0-9_.-]", "-");
    }

    private static String describe(Exception e) {
        return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
    }

    /** Keeps only the last N characters of a stream. */
    private static final class Tail {
        private final int max;
        private final StringBuilder sb = new StringBuilder();

        Tail(int max) {
            this.max = max;
        }

        synchronized void append(byte[] bytes) {
            sb.append(new String(bytes, StandardCharsets.UTF_8));
            if (sb.length() > max) {
                sb.delete(0, sb.length() - max);
            }
        }

        @Override
        public synchronized String toString() {
            return sb.toString();
        }
    }
}
