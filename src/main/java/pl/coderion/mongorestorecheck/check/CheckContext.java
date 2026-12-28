package pl.coderion.mongorestorecheck.check;

import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import com.mongodb.MongoNamespace;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.CountOptions;
import org.bson.Document;
import org.bson.conversions.Bson;

import pl.coderion.mongorestorecheck.restore.DumpContents;

/**
 * Everything a {@link Check} may use: a client of the restored server, what the backup holds and
 * the document counts observed in the previous successful run.
 */
public final class CheckContext {

    private final MongoClient client;
    private final String targetName;
    private final Map<String, Long> previousDocumentCounts;
    private final Map<String, Long> observedDocumentCounts = new TreeMap<>();
    private final Duration queryTimeout;
    private final DumpContents dump;
    private final boolean filteredRestore;

    public CheckContext(
            MongoClient client,
            String targetName,
            Map<String, Long> previousDocumentCounts,
            Duration queryTimeout,
            DumpContents dump,
            boolean filteredRestore) {
        this.client = client;
        this.targetName = targetName;
        this.previousDocumentCounts = previousDocumentCounts;
        this.queryTimeout = queryTimeout;
        this.dump = dump;
        this.filteredRestore = filteredRestore;
    }

    public MongoClient client() {
        return client;
    }

    public String targetName() {
        return targetName;
    }

    public DumpContents dump() {
        return dump;
    }

    /** The restore arguments leave out or rename parts of the backup. */
    public boolean filteredRestore() {
        return filteredRestore;
    }

    /** Document counts from the previous successful run for this target (empty if none). */
    public Map<String, Long> previousDocumentCounts() {
        return previousDocumentCounts;
    }

    /** Checks record the counts they observe so they can be stored after a successful run. */
    public void observeDocumentCount(String collection, long documents) {
        observedDocumentCounts.put(collection, documents);
    }

    public Map<String, Long> observedDocumentCounts() {
        return observedDocumentCounts;
    }

    /** The maximum time of one query, in milliseconds. */
    public long maxTimeMillis() {
        return Math.max(1000, queryTimeout.toMillis());
    }

    public MongoCollection<Document> collection(MongoNamespace namespace) {
        return client.getDatabase(namespace.getDatabaseName())
                .getCollection(namespace.getCollectionName());
    }

    public boolean exists(MongoNamespace namespace) {
        for (String name : client.getDatabase(namespace.getDatabaseName()).listCollectionNames()) {
            if (name.equals(namespace.getCollectionName())) {
                return true;
            }
        }
        return false;
    }

    /** An exact count, with the configured timeout. */
    public long count(MongoNamespace namespace, Bson filter) {
        return collection(namespace)
                .countDocuments(
                        filter, new CountOptions().maxTime(maxTimeMillis(), TimeUnit.MILLISECONDS));
    }
}
