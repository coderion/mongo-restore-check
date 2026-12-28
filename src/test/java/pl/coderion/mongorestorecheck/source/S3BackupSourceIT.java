package pl.coderion.mongorestorecheck.source;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import pl.coderion.mongorestorecheck.TestConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class S3BackupSourceIT {

    static final MinIOContainer MINIO =
            new MinIOContainer(
                    org.testcontainers.utility.DockerImageName.parse(
                                    "cgr.dev/chainguard/minio:latest")
                            .asCompatibleSubstituteFor("minio/minio"));
    static final String BUCKET = "backups";
    static S3Client admin;

    @BeforeAll
    static void start() throws Exception {
        MINIO.start();
        // the source under test uses the default AWS credential chain; system properties are part
        // of it
        System.setProperty("aws.accessKeyId", MINIO.getUserName());
        System.setProperty("aws.secretAccessKey", MINIO.getPassword());
        admin =
                S3Client.builder()
                        .endpointOverride(java.net.URI.create(MINIO.getS3URL()))
                        .region(Region.US_EAST_1)
                        .forcePathStyle(true)
                        .credentialsProvider(
                                StaticCredentialsProvider.create(
                                        AwsBasicCredentials.create(
                                                MINIO.getUserName(), MINIO.getPassword())))
                        .build();
        admin.createBucket(b -> b.bucket(BUCKET));

        put("daily/db-b.archive", "older backup");
        Thread.sleep(1200); // S3 timestamps have one second resolution
        put("daily/db-a.archive", "newest backup");
        put(
                "daily/db-a.archive.sha256",
                "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824  db-a.archive\n");
        put("daily/readme.txt", "not a backup");
        Thread.sleep(1200);
        put("other/db-z.archive", "newer, but under another prefix");
    }

    @AfterAll
    static void stop() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
        admin.close();
        MINIO.stop();
    }

    private static void put(String key, String body) {
        admin.putObject(b -> b.bucket(BUCKET).key(key), RequestBody.fromString(body));
    }

    private S3BackupSource source(Path work, Map<String, Object> extra) {
        Map<String, Object> p = new HashMap<>();
        p.put("mongo-restore-check.source.type", "s3");
        p.put("mongo-restore-check.source.bucket", BUCKET);
        p.put("mongo-restore-check.source.prefix", "daily/");
        p.put("mongo-restore-check.source.pattern", "*.archive");
        p.put("mongo-restore-check.source.endpoint", MINIO.getS3URL());
        p.put("mongo-restore-check.source.path-style-access", "true");
        p.put("mongo-restore-check.source.region", "us-east-1");
        p.putAll(extra);
        return new S3BackupSource(TestConfig.bind(p).source(), work);
    }

    @Test
    void picksTheNewestMatchingObjectUnderThePrefix(@TempDir Path work) throws Exception {
        Path file;
        try (BackupHandle h = source(work, Map.of()).fetch()) {
            file = h.file();
            assertThat(h.metadata().name()).isEqualTo("db-a.archive");
            assertThat(Files.readString(file)).isEqualTo("newest backup");
            assertThat(h.metadata().sizeBytes()).isEqualTo("newest backup".length());
            assertThat(h.metadata().lastModified()).isNotNull();
            assertThat(h.metadata().expectedSha256()).isNull();
        }
        assertThat(file).doesNotExist();
        try (var s = Files.list(work)) {
            assertThat(s).isEmpty();
        }
    }

    @Test
    void readsSidecarChecksumObject(@TempDir Path work) {
        try (BackupHandle h =
                source(work, Map.of("mongo-restore-check.source.checksum-suffix", ".sha256"))
                        .fetch()) {
            assertThat(h.metadata().name()).isEqualTo("db-a.archive");
            assertThat(h.metadata().expectedSha256()).startsWith("2cf24dba");
        }
    }

    @Test
    void reportsMissingBackups(@TempDir Path work) {
        assertThatThrownBy(() ->
                        source(work, Map.of("mongo-restore-check.source.prefix", "nothing/"))
                                .fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("No object matching");
        assertThatThrownBy(() ->
                        source(work, Map.of("mongo-restore-check.source.bucket", "no-such-bucket"))
                                .fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("NoSuchBucket");
    }
}
