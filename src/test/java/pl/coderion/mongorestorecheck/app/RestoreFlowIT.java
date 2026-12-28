package pl.coderion.mongorestorecheck.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.github.dockerjava.api.DockerClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import pl.coderion.mongorestorecheck.TestConfig;
import pl.coderion.mongorestorecheck.check.BuiltInCheckProvider;
import pl.coderion.mongorestorecheck.check.CheckResult;
import pl.coderion.mongorestorecheck.check.CheckRunner;
import pl.coderion.mongorestorecheck.check.CheckStatus;
import pl.coderion.mongorestorecheck.check.FileHistoryStore;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties;
import pl.coderion.mongorestorecheck.metrics.RestoreCheckMetrics;
import pl.coderion.mongorestorecheck.notify.NotificationDispatcher;
import pl.coderion.mongorestorecheck.report.ReportWriter;
import pl.coderion.mongorestorecheck.report.RunReport;
import pl.coderion.mongorestorecheck.report.RunStatus;
import pl.coderion.mongorestorecheck.restore.DockerClientFactory;
import pl.coderion.mongorestorecheck.restore.DockerDatabaseRestorer;
import pl.coderion.mongorestorecheck.source.BackupSourceFactory;

import static org.assertj.core.api.Assertions.assertThat;

/** The whole flow against real MongoDB containers. Needs Docker. */
class RestoreFlowIT {

    private static final String IMAGE = "mongo:8.0";

    private static final String SEED =
            """
            const shop = db.getSiblingDB('shop');
            shop.orders.insertMany(Array.from({length: 200}, (_, i) =>
              ({_id: i, total: i + 1, createdAt: new Date()})));
            shop.orders.createIndex({total: 1}, {name: 'orders_total'});
            shop.createCollection('empty');
            shop.createView('big', 'orders', [{$match: {total: {$gt: 100}}}]);
            shop.createCollection('metrics', {timeseries: {timeField: 'at'}});
            shop.metrics.insertOne({at: new Date(), v: 1});
            shop.expiring.insertOne({expires: new Date(0)});
            shop.expiring.createIndex({expires: 1}, {expireAfterSeconds: 1});
            """;

    @TempDir static Path dumps;

    private static DockerClient docker;

    @BeforeAll
    static void createDumps() throws Exception {
        docker =
                DockerClientFactory.create(
                        TestConfig.bind(Map.of("mongo-restore-check.mode", "run-once")));
        try (var mongo =
                new GenericContainer<>(DockerImageName.parse(IMAGE))
                        .withCommand("mongod", "--setParameter", "ttlMonitorEnabled=false")
                        .withExposedPorts(27017)) {
            mongo.start();
            run(mongo, "mongosh", "--quiet", "--eval", SEED);
            run(mongo, "mongodump", "--archive=/tmp/plain.archive");
            run(mongo, "mongodump", "--gzip", "--archive=/tmp/gzip.archive.gz");
            run(mongo, "mongodump", "--out=/tmp/out");
            run(mongo, "tar", "-C", "/tmp", "-czf", "/tmp/directory.tar.gz", "out");
            run(mongo, "mongodump", "--gzip", "--out=/tmp/outgz");
            run(mongo, "tar", "-C", "/tmp/outgz", "-cf", "/tmp/gzipped-files.tar", ".");
            for (String name :
                    List.of(
                            "plain.archive",
                            "gzip.archive.gz",
                            "directory.tar.gz",
                            "gzipped-files.tar")) {
                mongo.copyFileFromContainer("/tmp/" + name, dumps.resolve(name).toString());
            }
        }
    }

    private static void run(GenericContainer<?> container, String... command) throws Exception {
        var result = container.execInContainer(command);
        for (int i = 0; i < 30 && command[0].equals("mongosh") && result.getExitCode() != 0; i++) {
            Thread.sleep(1000);
            result = container.execInContainer(command);
        }
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    @AfterAll
    static void closeDocker() throws IOException {
        if (docker != null) {
            docker.close();
        }
    }

    private RunReport check(Path work, String file, Map<String, Object> extra) throws Exception {
        Path backups = Files.createDirectories(work.resolve("backups"));
        Files.copy(dumps.resolve(file), backups.resolve(file));
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("mongo-restore-check.source.path", backups.toString());
        config.put("mongo-restore-check.report-dir", work.resolve("reports").toString());
        config.put("mongo-restore-check.targets[0].image", IMAGE);
        config.putAll(extra);
        RestoreCheckProperties props = TestConfig.bind(config);
        var service =
                new RestoreCheckService(
                        props,
                        new BackupSourceFactory(props),
                        new DockerDatabaseRestorer(docker, props),
                        new CheckRunner(List.of(new BuiltInCheckProvider())),
                        new FileHistoryStore(work.resolve("reports/history.json")),
                        new ReportWriter(props.reportDir(), 0),
                        new RestoreCheckMetrics(new SimpleMeterRegistry()),
                        new NotificationDispatcher(List.of(), false),
                        Clock.systemUTC());
        return service.run();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"plain.archive", "gzip.archive.gz", "directory.tar.gz", "gzipped-files.tar"})
    void restoresAndVerifiesEveryFormat(String file, @TempDir Path work) throws Exception {
        RunReport report =
                check(
                        work,
                        file,
                        Map.of(
                                "mongo-restore-check.checks[0].collection", "shop.orders",
                                "mongo-restore-check.checks[0].min-documents", "200",
                                "mongo-restore-check.checks[0].freshness-field", "createdAt",
                                "mongo-restore-check.checks[0].freshness-max-age", "1d",
                                "mongo-restore-check.checks[1].validate", "true",
                                "mongo-restore-check.checks[1].indexes[0]",
                                        "shop.orders:orders_total"));

        assertThat(report.problems()).isEmpty();
        assertThat(report.targets().get(0).checks())
                .extracting(CheckResult::status)
                .containsOnly(CheckStatus.PASSED);
        assertThat(report.status()).isEqualTo(RunStatus.OK);
        assertThat(report.targets().get(0).collections())
                .anyMatch(c -> c.name().equals("orders") && c.documents() == 200);
    }

    @Test
    void failsWhenACheckDoesNotHold(@TempDir Path work) throws Exception {
        RunReport report =
                check(
                        work,
                        "plain.archive",
                        Map.of(
                                "mongo-restore-check.checks[0].collection", "shop.orders",
                                "mongo-restore-check.checks[0].filter", "{\"total\": {\"$gt\": 0}}",
                                "mongo-restore-check.checks[0].expect", "= 0"));

        assertThat(report.status()).isEqualTo(RunStatus.FAILED);
        assertThat(report.targets().get(0).checks())
                .anyMatch(c -> c.status() == CheckStatus.FAILED && c.message().contains("200"));
    }

    @Test
    void failsOnATruncatedBackup(@TempDir Path work) throws Exception {
        byte[] whole = Files.readAllBytes(dumps.resolve("plain.archive"));
        Files.write(
                dumps.resolve("cut.archive"), java.util.Arrays.copyOf(whole, whole.length - 100));

        RunReport report = check(work, "cut.archive", Map.of());

        assertThat(report.status()).isEqualTo(RunStatus.FAILED);
        assertThat(report.problems()).anyMatch(p -> p.contains("cut off"));
        assertThat(report.targets()).isEmpty();
    }
}
