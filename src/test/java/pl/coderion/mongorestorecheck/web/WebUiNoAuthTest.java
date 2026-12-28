package pl.coderion.mongorestorecheck.web;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import com.github.dockerjava.api.DockerClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import pl.coderion.mongorestorecheck.MongoRestoreCheckApplication;
import pl.coderion.mongorestorecheck.report.ReportWriter;
import pl.coderion.mongorestorecheck.report.RunStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static pl.coderion.mongorestorecheck.report.ReportFixtures.report;

/** With the web UI on and {@code web.auth.enabled} left at its default, no login is asked for. */
@SpringBootTest(
        classes = MongoRestoreCheckApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "mongo-restore-check.mode=scheduled",
            "mongo-restore-check.schedule=0 0 0 1 1 *",
            "mongo-restore-check.source.type=local",
            "mongo-restore-check.targets[0].name=pg16",
            "mongo-restore-check.targets[0].image=mongo:8.0",
            "mongo-restore-check.checks[0].validate=true",
            "mongo-restore-check.web.enabled=true"
        })
class WebUiNoAuthTest {

    private static final Path WORK_DIR = createWorkDir();

    @DynamicPropertySource
    static void directories(DynamicPropertyRegistry registry) {
        registry.add("mongo-restore-check.source.path", WORK_DIR::toString);
        registry.add(
                "mongo-restore-check.report-dir", () -> WORK_DIR.resolve("reports").toString());
    }

    @MockitoBean DockerClient dockerClient;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void writeReport() {
        new ReportWriter(WORK_DIR.resolve("reports"))
                .write(report("open0001", Instant.parse("2026-12-20T03:00:00Z"), RunStatus.OK));
    }

    private HttpResponse<String> get(String path) throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(90))
                        .GET()
                        .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void thePagesAreServedWithoutCredentials() throws Exception {
        var ui = get("/ui");
        assertThat(ui.statusCode()).isEqualTo(200);
        assertThat(ui.headers().firstValue("WWW-Authenticate")).isEmpty();
        assertThat(ui.body()).contains("open0001");
        assertThat(get("/api/runs").statusCode()).isEqualTo(200);
    }

    private static Path createWorkDir() {
        try {
            return Files.createTempDirectory("mrc-webui-open-test");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
