package pl.coderion.mongorestorecheck.app;

import java.util.List;

import com.github.dockerjava.api.DockerClient;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import pl.coderion.mongorestorecheck.MongoRestoreCheckApplication;
import pl.coderion.mongorestorecheck.notify.Notifier;

import static org.assertj.core.api.Assertions.assertThat;

/** Which channels the real application context creates from the configuration. */
class NotifierWiringTest {

    private static final String SOURCE = "mongo-restore-check.source.path=.";

    @Nested
    @SpringBootTest(
            classes = MongoRestoreCheckApplication.class,
            properties = {
                "mongo-restore-check.mode=none",
                "mongo-restore-check.source.type=local",
                SOURCE,
                "mongo-restore-check.targets[0].image=mongo:8.0",
                "mongo-restore-check.notify.google-chat-webhook-env=GCHAT",
                "mongo-restore-check.notify.slack-webhook-env=SLACK",
                "mongo-restore-check.notify.webhook.url-env=HOOK",
                "mongo-restore-check.notify.email.host=smtp.example.com",
                "mongo-restore-check.notify.email.from=check@example.com",
                "mongo-restore-check.notify.email.to=ops@example.com"
            })
    class AllConfigured {

        @MockitoBean DockerClient dockerClient;

        @Autowired List<Notifier> notifiers;

        @Test
        void everyChannelIsActive() {
            assertThat(notifiers)
                    .extracting(Notifier::name)
                    .containsExactlyInAnyOrder("google-chat", "slack", "webhook", "email");
        }
    }

    @Nested
    @SpringBootTest(
            classes = MongoRestoreCheckApplication.class,
            properties = {
                "mongo-restore-check.mode=none",
                "mongo-restore-check.source.type=local",
                SOURCE,
                "mongo-restore-check.targets[0].image=mongo:8.0"
            })
    class NothingConfigured {

        @MockitoBean DockerClient dockerClient;

        @Autowired(required = false)
        List<Notifier> notifiers = List.of();

        @Test
        void noChannelIsActive() {
            assertThat(notifiers).isEmpty();
        }
    }
}
