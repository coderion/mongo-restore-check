package pl.coderion.mongorestorecheck.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.mongodb.client.MongoClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import pl.coderion.mongorestorecheck.check.Check;
import pl.coderion.mongorestorecheck.check.CheckContext;
import pl.coderion.mongorestorecheck.check.CheckResult;
import pl.coderion.mongorestorecheck.check.CheckRunner;
import pl.coderion.mongorestorecheck.check.CheckStatus;
import pl.coderion.mongorestorecheck.check.HistoryStore;
import pl.coderion.mongorestorecheck.check.RestoredContents;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.Target;
import pl.coderion.mongorestorecheck.metrics.RestoreCheckMetrics;
import pl.coderion.mongorestorecheck.notify.NotificationDispatcher;
import pl.coderion.mongorestorecheck.report.ReportWriter;
import pl.coderion.mongorestorecheck.report.RunReport;
import pl.coderion.mongorestorecheck.report.RunReport.SourceReport;
import pl.coderion.mongorestorecheck.report.RunReport.TargetReport;
import pl.coderion.mongorestorecheck.report.RunStatus;
import pl.coderion.mongorestorecheck.restore.DamagedBackupException;
import pl.coderion.mongorestorecheck.restore.DatabaseRestorer;
import pl.coderion.mongorestorecheck.restore.DumpContents;
import pl.coderion.mongorestorecheck.restore.DumpInfo;
import pl.coderion.mongorestorecheck.restore.DumpReader;
import pl.coderion.mongorestorecheck.restore.RestoreException;
import pl.coderion.mongorestorecheck.restore.RestoredDatabase;
import pl.coderion.mongorestorecheck.source.BackupHandle;
import pl.coderion.mongorestorecheck.source.BackupMetadata;
import pl.coderion.mongorestorecheck.source.BackupSource;
import pl.coderion.mongorestorecheck.source.BackupSourceException;
import pl.coderion.mongorestorecheck.source.BackupSourceFactory;
import pl.coderion.mongorestorecheck.source.ChecksumVerifier;
import pl.coderion.mongorestorecheck.util.TempFiles;

/**
 * Orchestrates one verification: fetch the newest backup, verify checksum and age, restore it into
 * every target version, run the checks, then report, publish metrics and notify. Temporary files
 * and containers are removed in {@code finally} blocks, so they disappear even when something
 * fails.
 */
public class RestoreCheckService {

    private static final Logger log = LoggerFactory.getLogger(RestoreCheckService.class);

    private final RestoreCheckProperties props;
    private final BackupSourceFactory sourceFactory;
    private final DatabaseRestorer restorer;
    private final CheckRunner checkRunner;
    private final HistoryStore history;
    private final ReportWriter reportWriter;
    private final RestoreCheckMetrics metrics;
    private final NotificationDispatcher notifications;
    private final Clock clock;

    public RestoreCheckService(
            RestoreCheckProperties props,
            BackupSourceFactory sourceFactory,
            DatabaseRestorer restorer,
            CheckRunner checkRunner,
            HistoryStore history,
            ReportWriter reportWriter,
            RestoreCheckMetrics metrics,
            NotificationDispatcher notifications,
            Clock clock) {
        this.props = props;
        this.sourceFactory = sourceFactory;
        this.restorer = restorer;
        this.checkRunner = checkRunner;
        this.history = history;
        this.reportWriter = reportWriter;
        this.metrics = metrics;
        this.notifications = notifications;
        this.clock = clock;
    }

    /** Runs one full verification. Runs never overlap. */
    public synchronized RunReport run() {
        String runId = UUID.randomUUID().toString().substring(0, 8);
        Instant started = clock.instant();
        log.info("Starting restore check {}", runId);

        List<String> problems = new ArrayList<>();
        List<TargetReport> targets = new ArrayList<>();
        SourceReport sourceReport = null;
        RunStatus status;
        Map<String, Map<String, Long>> documentCounts = new HashMap<>();

        try {
            List<Check> checks;
            try {
                checks = checkRunner.build(props.checks());
                restorer.preflight();
            } catch (DatabaseRestorer.EnvironmentException | IllegalArgumentException e) {
                problems.add(e.getMessage());
                return finish(
                        runId, started, RunStatus.ERROR, problems, null, targets, documentCounts);
            }
            restorer.cleanupStale();
            TempFiles.purgeStale(sourceFactory.workDir(), props.docker().staleContainerAge());

            BackupSource source = sourceFactory.create();
            BackupHandle backup;
            try {
                backup = source.fetch();
            } catch (BackupSourceException e) {
                problems.add("Backup could not be obtained: " + e.getMessage());
                return finish(
                        runId, started, RunStatus.FAILED, problems, null, targets, documentCounts);
            }

            try (backup) {
                BackupMetadata md = backup.metadata();
                String sha = ChecksumVerifier.sha256(backup.file());
                Boolean verified = null;
                if (md.expectedSha256() != null) {
                    verified = sha.equalsIgnoreCase(md.expectedSha256());
                    if (!verified) {
                        problems.add(
                                "Checksum mismatch: SHA-256 of the backup is "
                                        + sha
                                        + ", expected "
                                        + md.expectedSha256());
                    }
                }
                Long ageSeconds =
                        md.lastModified() == null
                                ? null
                                : Duration.between(md.lastModified(), clock.instant()).toSeconds();
                var maxAge = props.source().maxAge();
                if (maxAge != null) {
                    if (ageSeconds == null) {
                        problems.add(
                                "Backup date could not be determined, so max-age cannot be verified");
                    } else if (ageSeconds > maxAge.toSeconds()) {
                        problems.add(
                                "Backup is too old: "
                                        + Duration.ofSeconds(ageSeconds)
                                        + " (max-age is "
                                        + maxAge
                                        + ")");
                    }
                }
                boolean restorable = !Boolean.FALSE.equals(verified);
                DumpContents dump = DumpContents.unknown();
                if (restorable) {
                    // reads the whole backup: finds cut off files and counts the documents
                    try {
                        dump = DumpReader.read(backup.file());
                    } catch (DamagedBackupException e) {
                        restorable = false;
                        problems.add("Backup is damaged: " + e.getMessage());
                    }
                }
                DumpInfo info = dump.info();
                String format =
                        info.format() == DumpInfo.Format.UNKNOWN
                                ? info.format().name()
                                : info.format().name() + (info.gzip() ? " (gzip)" : "");
                sourceReport =
                        new SourceReport(
                                source.type(),
                                md.name(),
                                md.sizeBytes(),
                                md.lastModified(),
                                ageSeconds,
                                maxAge == null ? null : maxAge.toSeconds(),
                                sha,
                                md.expectedSha256(),
                                verified,
                                format,
                                info.serverVersion(),
                                info.toolVersion());

                if (Boolean.FALSE.equals(verified)) {
                    log.error("Checksum mismatch, the backup is not restored");
                } else if (restorable) {
                    for (Target target : props.targets()) {
                        targets.add(runTarget(target, backup, dump, checks, runId, documentCounts));
                    }
                }
            }
            boolean allOk =
                    problems.isEmpty()
                            && !targets.isEmpty()
                            && targets.stream().allMatch(TargetReport::ok);
            status = allOk ? RunStatus.OK : RunStatus.FAILED;
        } catch (Exception e) {
            log.error("Unexpected error", e);
            problems.add(
                    "Unexpected error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            status = RunStatus.ERROR;
        }
        return finish(runId, started, status, problems, sourceReport, targets, documentCounts);
    }

    private TargetReport runTarget(
            Target target,
            BackupHandle backup,
            DumpContents dump,
            List<Check> checks,
            String runId,
            Map<String, Map<String, Long>> documentCounts) {
        log.info("Restoring into target '{}' ({})", target.name(), target.image());
        try (RestoredDatabase db = restorer.restore(target, backup, dump, runId)) {
            log.info("Restored in {} ms; running {} checks", db.restoreMillis(), checks.size());
            List<CheckResult> results;
            RestoredContents contents;
            try (MongoClient client = db.connect()) {
                CheckContext ctx =
                        new CheckContext(
                                client,
                                target.name(),
                                history.previousDocumentCounts(target.name()),
                                props.docker().checkTimeout(),
                                dump,
                                filtered(target));
                results = new ArrayList<>(checkRunner.run(checks, ctx));
                documentCounts.put(target.name(), ctx.observedDocumentCounts());
                contents =
                        RestoredContents.inspect(
                                client, props.docker().checkTimeout(), props.allowEmpty());
            }
            results.add(contents.check());
            if (contents.check().status() == CheckStatus.FAILED) {
                log.error("Target '{}': {}", target.name(), contents.check().message());
            }
            List<String> warnings = new ArrayList<>(db.warnings());
            if (contents.warning() != null) {
                log.warn("Target '{}': {}", target.name(), contents.warning());
                warnings.add(contents.warning());
            }
            boolean ok = results.stream().allMatch(r -> r.status() == CheckStatus.PASSED);
            return new TargetReport(
                    target.name(),
                    target.image(),
                    ok,
                    db.serverVersion(),
                    db.startupMillis(),
                    db.restoreMillis(),
                    ok ? "restored and verified" : "restored, but checks failed",
                    warnings,
                    results,
                    contents.collections());
        } catch (RestoreException e) {
            log.error("Restore into '{}' failed: {}", target.name(), e.getMessage());
            return new TargetReport(
                    target.name(),
                    target.image(),
                    false,
                    e.serverVersion(),
                    null,
                    e.restoreMillis() > 0 ? e.restoreMillis() : null,
                    e.getMessage(),
                    e.warnings(),
                    List.of());
        } catch (Exception e) {
            log.error("Target '{}' failed", target.name(), e);
            return new TargetReport(
                    target.name(),
                    target.image(),
                    false,
                    null,
                    null,
                    null,
                    e.getClass().getSimpleName() + ": " + e.getMessage(),
                    List.of(),
                    List.of());
        }
    }

    private static boolean filtered(Target target) {
        return target.restoreArgs().stream()
                .anyMatch(
                        a -> a.matches("(--(ns.*|db|collection|excludeCollection.*)|-d|-c)(=.*)?"));
    }

    private RunReport finish(
            String runId,
            Instant started,
            RunStatus status,
            List<String> problems,
            SourceReport source,
            List<TargetReport> targets,
            Map<String, Map<String, Long>> documentCounts) {
        Instant finished = clock.instant();
        RunReport report =
                new RunReport(
                        runId,
                        started,
                        finished,
                        Duration.between(started, finished).toMillis(),
                        status,
                        List.copyOf(problems),
                        source,
                        List.copyOf(targets));
        if (status == RunStatus.OK) {
            history.recordSuccess(finished, documentCounts);
        }
        var file = reportWriter.write(report);
        metrics.record(report);
        notifications.dispatch(report);
        log.info(
                "Restore check {} finished with status {}{}",
                runId,
                status,
                file == null ? "" : " (report: " + file + ")");
        return report;
    }
}
