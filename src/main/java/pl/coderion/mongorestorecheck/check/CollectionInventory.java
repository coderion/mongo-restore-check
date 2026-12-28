package pl.coderion.mongorestorecheck.check;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.mongodb.MongoException;
import com.mongodb.MongoNamespace;
import com.mongodb.client.MongoClient;
import com.mongodb.client.model.CountOptions;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import pl.coderion.mongorestorecheck.report.RunReport.CollectionCount;

/**
 * Lists the user collections of the restored server with their exact document counts, for the
 * report. A collection that cannot be counted does not fail the run: the problem is logged and its
 * count is empty.
 */
public final class CollectionInventory {

    private static final Logger log = LoggerFactory.getLogger(CollectionInventory.class);

    private static final Set<String> SYSTEM_DATABASES = Set.of("admin", "config", "local");

    private CollectionInventory() {}

    /** Collections and time series of all user databases, views excluded, ordered by name. */
    static List<MongoNamespace> namespaces(MongoClient client) {
        List<MongoNamespace> namespaces = new ArrayList<>();
        for (String database : client.listDatabaseNames()) {
            if (SYSTEM_DATABASES.contains(database)) {
                continue;
            }
            for (Document c : client.getDatabase(database).listCollections()) {
                String name = c.getString("name");
                if (!"view".equals(c.getString("type")) && !name.startsWith("system.")) {
                    namespaces.add(new MongoNamespace(database, name));
                }
            }
        }
        namespaces.sort(java.util.Comparator.comparing(MongoNamespace::getFullName));
        return namespaces;
    }

    public static List<CollectionCount> collect(MongoClient client, Duration queryTimeout) {
        List<CollectionCount> collections = new ArrayList<>();
        for (MongoNamespace n : namespaces(client)) {
            Long documents = null;
            try {
                documents =
                        client.getDatabase(n.getDatabaseName())
                                .getCollection(n.getCollectionName())
                                .countDocuments(
                                        new Document(),
                                        new CountOptions()
                                                .maxTime(
                                                        Math.max(1000, queryTimeout.toMillis()),
                                                        TimeUnit.MILLISECONDS));
            } catch (MongoException e) {
                log.warn("Could not count the documents of {}: {}", n, e.getMessage());
            }
            collections.add(
                    new CollectionCount(n.getDatabaseName(), n.getCollectionName(), documents));
        }
        return collections;
    }
}
