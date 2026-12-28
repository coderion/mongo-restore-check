package pl.coderion.mongorestorecheck.app;

import java.time.Clock;

import com.github.dockerjava.api.DockerClient;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import pl.coderion.mongorestorecheck.check.BuiltInCheckProvider;
import pl.coderion.mongorestorecheck.check.CheckProvider;
import pl.coderion.mongorestorecheck.check.CheckRunner;
import pl.coderion.mongorestorecheck.check.FileHistoryStore;
import pl.coderion.mongorestorecheck.check.HistoryStore;
import pl.coderion.mongorestorecheck.config.RestoreCheckProperties;
import pl.coderion.mongorestorecheck.metrics.RestoreCheckMetrics;
import pl.coderion.mongorestorecheck.notify.EmailNotifier;
import pl.coderion.mongorestorecheck.notify.GoogleChatNotifier;
import pl.coderion.mongorestorecheck.notify.NotificationDispatcher;
import pl.coderion.mongorestorecheck.notify.Notifier;
import pl.coderion.mongorestorecheck.notify.SlackNotifier;
import pl.coderion.mongorestorecheck.notify.WebhookNotifier;
import pl.coderion.mongorestorecheck.report.ReportStore;
import pl.coderion.mongorestorecheck.report.ReportWriter;
import pl.coderion.mongorestorecheck.restore.DatabaseRestorer;
import pl.coderion.mongorestorecheck.restore.DockerClientFactory;
import pl.coderion.mongorestorecheck.restore.DockerDatabaseRestorer;
import pl.coderion.mongorestorecheck.source.BackupSourceFactory;

@Configuration(proxyBeanMethods = false)
public class AppConfiguration {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean(destroyMethod = "close")
    DockerClient dockerClient(RestoreCheckProperties props) {
        return DockerClientFactory.create(props);
    }

    @Bean
    DatabaseRestorer databaseRestorer(DockerClient docker, RestoreCheckProperties props) {
        return new DockerDatabaseRestorer(docker, props);
    }

    @Bean
    BackupSourceFactory backupSourceFactory(RestoreCheckProperties props) {
        return new BackupSourceFactory(props);
    }

    @Bean
    CheckProvider builtInCheckProvider() {
        return new BuiltInCheckProvider();
    }

    @Bean
    CheckRunner checkRunner(ObjectProvider<CheckProvider> providers) {
        return new CheckRunner(providers.orderedStream().toList());
    }

    @Bean
    HistoryStore historyStore(RestoreCheckProperties props) {
        return new FileHistoryStore(props.reportDir().resolve("history.json"));
    }

    @Bean
    ReportWriter reportWriter(RestoreCheckProperties props) {
        return new ReportWriter(props.reportDir(), props.keepReports());
    }

    @Bean
    ReportStore reportStore(RestoreCheckProperties props) {
        return new ReportStore(props.reportDir());
    }

    @Bean
    RestoreCheckMetrics restoreCheckMetrics(
            MeterRegistry registry, HistoryStore history, RestoreCheckProperties props) {
        RestoreCheckMetrics metrics =
                new RestoreCheckMetrics(registry, props.metrics().collectionDocuments());
        metrics.seedLastSuccess(history.lastSuccess());
        return metrics;
    }

    @Bean
    @ConditionalOnProperty(prefix = "mongo-restore-check.notify", name = "google-chat-webhook-env")
    Notifier googleChatNotifier(RestoreCheckProperties props) {
        return new GoogleChatNotifier(props.notifications().googleChatWebhookEnv());
    }

    @Bean
    @ConditionalOnProperty(prefix = "mongo-restore-check.notify", name = "slack-webhook-env")
    Notifier slackNotifier(RestoreCheckProperties props) {
        return new SlackNotifier(props.notifications().slackWebhookEnv());
    }

    @Bean
    @ConditionalOnProperty(prefix = "mongo-restore-check.notify.webhook", name = "url-env")
    Notifier webhookNotifier(RestoreCheckProperties props) {
        var webhook = props.notifications().webhook();
        return new WebhookNotifier(
                webhook.urlEnv(), webhook.authorizationEnv(), webhook.allowInsecureHttp());
    }

    @Bean
    @ConditionalOnProperty(prefix = "mongo-restore-check.notify.email", name = "host")
    Notifier emailNotifier(RestoreCheckProperties props) {
        return new EmailNotifier(props.notifications().email());
    }

    @Bean
    NotificationDispatcher notificationDispatcher(
            ObjectProvider<Notifier> notifiers, RestoreCheckProperties props) {
        return new NotificationDispatcher(
                notifiers.orderedStream().toList(), props.notifications().onSuccess());
    }

    @Bean
    RestoreCheckService restoreCheckService(
            RestoreCheckProperties props,
            BackupSourceFactory sourceFactory,
            DatabaseRestorer restorer,
            CheckRunner checkRunner,
            HistoryStore history,
            ReportWriter reportWriter,
            RestoreCheckMetrics metrics,
            NotificationDispatcher notifications,
            Clock clock) {
        return new RestoreCheckService(
                props,
                sourceFactory,
                restorer,
                checkRunner,
                history,
                reportWriter,
                metrics,
                notifications,
                clock);
    }
}
