package pl.coderion.mongorestorecheck;

import java.util.Locale;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ConfigurableApplicationContext;

import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.Mode;

/**
 * Entry point. {@code --mongo-restore-check.mode=run-once} (default) performs one check and exits
 * with 0, 1 or 2; {@code scheduled} keeps running, executes the check on a cron schedule and serves
 * Prometheus metrics.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class MongoRestoreCheckApplication {

    public static void main(String[] args) {
        Mode mode = resolveMode(args);
        SpringApplication app = new SpringApplication(MongoRestoreCheckApplication.class);
        if (mode != Mode.SCHEDULED) {
            app.setWebApplicationType(WebApplicationType.NONE);
        }
        ConfigurableApplicationContext ctx;
        try {
            ctx = app.run(args);
        } catch (Throwable t) {
            // Spring Boot has already logged the cause; 2 = configuration or environment error
            System.exit(2);
            return;
        }
        if (mode == Mode.RUN_ONCE) {
            System.exit(SpringApplication.exit(ctx));
        }
    }

    static Mode resolveMode(String[] args) {
        String value = System.getenv("MONGO_RESTORE_CHECK_MODE");
        for (String arg : args) {
            if (arg.startsWith("--mongo-restore-check.mode=")) {
                value = arg.substring(arg.indexOf('=') + 1);
            }
        }
        if (value == null || value.isBlank()) {
            return Mode.RUN_ONCE;
        }
        return Mode.valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
    }
}
