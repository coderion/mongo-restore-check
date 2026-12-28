package pl.coderion.mongorestorecheck.web;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import com.github.dockerjava.api.DockerClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import pl.coderion.mongorestorecheck.MongoRestoreCheckApplication;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The web UI is off unless {@code mongo-restore-check.web.enabled=true}: its paths do not exist.
 */
@SpringBootTest(
        classes = MongoRestoreCheckApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "mongo-restore-check.mode=scheduled",
            "mongo-restore-check.schedule=0 0 0 1 1 *",
            "mongo-restore-check.source.type=local",
            "mongo-restore-check.targets[0].name=pg16",
            "mongo-restore-check.targets[0].image=mongo:8.0",
            "mongo-restore-check.checks[0].validate=true"
        })
class WebUiDisabledTest {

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

    private int status(String path) throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(90))
                        .GET()
                        .build();
        return HttpClient.newHttpClient()
                .send(request, HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }

    @Test
    void theUiAndTheApiDoNotExistByDefault() throws Exception {
        assertThat(status("/ui")).isEqualTo(404);
        assertThat(status("/api/runs")).isEqualTo(404);
        assertThat(status("/")).isEqualTo(404);
        assertThat(status("/actuator/health")).isEqualTo(200);
    }

    private static Path createWorkDir() {
        try {
            return Files.createTempDirectory("mrc-webui-off-test");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
