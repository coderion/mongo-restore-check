package pl.coderion.mongorestorecheck.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;

import pl.coderion.mongorestorecheck.TestConfig;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.ConnectMode;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.Mode;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.SourceType;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigBindingTest {

    private static final String YAML =
            """
            mongo-restore-check:
              mode: scheduled
              schedule: "0 0 3 * * SUN"
              report-dir: ./reports
              source:
                type: http
                url: https://backup.example.com/db-latest.archive.gz
                auth:
                  header: Authorization
                  value-from-env: BACKUP_TOKEN
                checksum-url: https://backup.example.com/db-latest.archive.gz.sha256
                max-age: 26h
                max-size: 5GB
              targets:
                - name: production
                  image: mongo:8.0
                  server-args: [--wiredTigerCacheSizeGB, "1"]
                - name: upgrade-candidate
                  image: mongo:7.0
              checks:
                - collection: shop.patients
                  min-documents: 1000
                - collection: shop.visits
                  filter: '{"cancelled": false}'
                  expect: "> 0"
              notify:
                google-chat-webhook-env: GCHAT_WEBHOOK
              metrics:
                collection-documents: [shop.patients, audit.log]
            """;

    private static RestoreCheckProperties bindYaml(String yaml) throws Exception {
        var sources =
                new YamlPropertySourceLoader().load("test", new ByteArrayResource(yaml.getBytes()));
        var env = new StandardEnvironment();
        sources.forEach(env.getPropertySources()::addLast);
        return new Binder(ConfigurationPropertySources.get(env))
                .bind("mongo-restore-check", RestoreCheckProperties.class)
                .get();
    }

    @Test
    void bindsAllowEmpty() throws Exception {
        assertThat(bindYaml(YAML + "  allow-empty: true\n").allowEmpty()).isTrue();
    }

    @Test
    void bindsTheDocumentedExample() throws Exception {
        RestoreCheckProperties p = bindYaml(YAML);

        assertThat(p.mode()).isEqualTo(Mode.SCHEDULED);
        assertThat(p.allowEmpty()).isFalse();
        assertThat(p.source().type()).isEqualTo(SourceType.HTTP);
        assertThat(p.source().maxAge()).isEqualTo(Duration.ofHours(26));
        assertThat(p.source().maxSize().toGigabytes()).isEqualTo(5);
        assertThat(p.source().auth().valueFromEnv()).isEqualTo("BACKUP_TOKEN");
        assertThat(p.source().allowInsecureHttp()).isFalse();
        assertThat(p.targets())
                .extracting("name")
                .containsExactly("production", "upgrade-candidate");
        assertThat(p.targets().get(0).serverArgs()).containsExactly("--wiredTigerCacheSizeGB", "1");
        assertThat(p.targets().get(0).startupTimeout()).isEqualTo(Duration.ofMinutes(2));
        assertThat(p.checks().get(0).minDocuments()).isEqualTo(1000);
        assertThat(p.checks().get(1).expect()).isEqualTo("> 0");
        assertThat(p.notifications().googleChatWebhookEnv()).isEqualTo("GCHAT_WEBHOOK");
        assertThat(p.metrics().collectionDocuments()).containsExactly("shop.patients", "audit.log");
        assertThat(p.docker().connectMode()).isEqualTo(ConnectMode.AUTO);
        assertThat(ConfigValidator.findProblems(p)).isEmpty();
    }

    @Test
    void exposesNoCollectionMetricsUnlessConfigured() throws Exception {
        RestoreCheckProperties p =
                bindYaml(
                        """
                        mongo-restore-check:
                          source: {type: s3, bucket: b}
                          targets: [{image: "mongo:8.0"}]
                        """);
        assertThat(p.metrics().collectionDocuments()).isEmpty();
    }

    @Test
    void defaultsTargetNameToImage() throws Exception {
        RestoreCheckProperties p =
                bindYaml(
                        """
                        mongo-restore-check:
                          source: {type: s3, bucket: b}
                          targets: [{image: "mongo:8.0"}]
                        """);
        assertThat(p.targets().get(0).name()).isEqualTo("mongo:8.0");
        assertThat(p.mode()).isEqualTo(Mode.RUN_ONCE);
    }

    @Test
    void reportsEveryProblemAtOnce(@TempDir Path dir) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mongo-restore-check.mode", "scheduled");
        m.put("mongo-restore-check.source.type", "local");
        m.put("mongo-restore-check.source.path", dir.resolve("missing").toString());
        m.put("mongo-restore-check.targets[0].name", "a");
        m.put("mongo-restore-check.targets[1].name", "a");
        m.put("mongo-restore-check.checks[0].collection", "shop.orders");
        m.put("mongo-restore-check.checks[0].filter", "{}");
        m.put("mongo-restore-check.checks[1].min-documents", "5");
        m.put("mongo-restore-check.schedule", "nonsense");

        var problems = ConfigValidator.findProblems(TestConfig.bind(m));

        assertThat(problems)
                .anyMatch(s -> s.contains("not an existing directory"))
                .anyMatch(s -> s.contains("'image' is required"))
                .anyMatch(s -> s.contains("duplicate target name"))
                .anyMatch(s -> s.contains("'expect' is required"))
                .anyMatch(s -> s.contains("'collection' is required"))
                .anyMatch(s -> s.contains("cron"));
    }

    @Test
    void rejectsChecksThatCouldNotRun(@TempDir Path dir) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mongo-restore-check.source.path", dir.toString());
        m.put("mongo-restore-check.targets[0].image", "mongo:8.0");
        m.put("mongo-restore-check.checks[0].collection", "nodot");
        m.put("mongo-restore-check.checks[1].collection", "shop.orders");
        m.put("mongo-restore-check.checks[1].filter", "{broken");
        m.put("mongo-restore-check.checks[1].expect", "> 0");
        m.put("mongo-restore-check.checks[2].collection", "shop.orders");
        m.put("mongo-restore-check.checks[2].pipeline", "[{\"$out\": \"copy\"}]");
        m.put("mongo-restore-check.checks[2].expect", "> 0");
        m.put("mongo-restore-check.checks[3].indexes[0]", "shop.orders");

        var problems = ConfigValidator.findProblems(TestConfig.bind(m));

        assertThat(problems)
                .hasSize(4)
                .anyMatch(s -> s.contains("expected database.collection"))
                .anyMatch(s -> s.contains("must not write"))
                .anyMatch(s -> s.contains("database.collection:index_name"));
    }

    @Test
    void acceptsMinimalLocalConfig(@TempDir Path dir) {
        Map<String, Object> m =
                Map.of(
                        "mongo-restore-check.source.type", "local",
                        "mongo-restore-check.source.path", dir.toString(),
                        "mongo-restore-check.targets[0].image", "mongo:8.0");
        assertThat(Files.isDirectory(dir)).isTrue();
        assertThat(ConfigValidator.findProblems(TestConfig.bind(m))).isEmpty();
    }
}
