package pl.coderion.mongorestorecheck.restore;

import java.util.List;
import java.util.concurrent.TimeUnit;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;

/** A restored, running database. Closing it destroys the container and its volumes. */
public final class RestoredDatabase implements AutoCloseable {

    private final String connectionString;
    private final Runnable cleanup;
    private final long startupMillis;
    private final long restoreMillis;
    private final String serverVersion;
    private final List<String> warnings;

    /**
     * @param connectionString including the credentials, so it must never be logged
     */
    public RestoredDatabase(
            String connectionString,
            Runnable cleanup,
            long startupMillis,
            long restoreMillis,
            String serverVersion,
            List<String> warnings) {
        this.connectionString = connectionString;
        this.cleanup = cleanup;
        this.startupMillis = startupMillis;
        this.restoreMillis = restoreMillis;
        this.serverVersion = serverVersion;
        this.warnings = List.copyOf(warnings);
    }

    public MongoClient connect() {
        return MongoClients.create(
                MongoClientSettings.builder()
                        .applyConnectionString(new ConnectionString(connectionString))
                        .applicationName("mongo-restore-check")
                        .applyToClusterSettings(c -> c.serverSelectionTimeout(15, TimeUnit.SECONDS))
                        .applyToSocketSettings(s -> s.connectTimeout(15, TimeUnit.SECONDS))
                        .build());
    }

    public long startupMillis() {
        return startupMillis;
    }

    public long restoreMillis() {
        return restoreMillis;
    }

    public String serverVersion() {
        return serverVersion;
    }

    public List<String> warnings() {
        return warnings;
    }

    @Override
    public void close() {
        cleanup.run();
    }
}
