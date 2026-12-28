package pl.coderion.mongorestorecheck.check;

import java.util.Locale;

import com.mongodb.MongoNamespace;
import org.bson.Document;

/**
 * Document count of a collection within {@code min-documents}/{@code max-documents}, and optionally
 * not dropping by more than {@code max-drop-percent} compared to the previous successful run.
 */
public final class CollectionDocumentsCheck implements Check {

    private final String collection;
    private final MongoNamespace namespace;
    private final Long minDocuments;
    private final Long maxDocuments;
    private final Double maxDropPercent;

    public CollectionDocumentsCheck(
            String collection, Long minDocuments, Long maxDocuments, Double maxDropPercent) {
        this.collection = collection;
        this.namespace = Namespaces.parse(collection); // fail early on invalid names
        this.minDocuments = minDocuments;
        this.maxDocuments = maxDocuments;
        this.maxDropPercent = maxDropPercent;
    }

    @Override
    public String name() {
        return "documents: " + collection;
    }

    @Override
    public CheckOutcome run(CheckContext ctx) {
        if (!ctx.exists(namespace)) {
            return CheckOutcome.fail("collection " + collection + " does not exist");
        }
        long documents = ctx.count(namespace, new Document());
        ctx.observeDocumentCount(collection, documents);

        if (minDocuments != null && documents < minDocuments) {
            return CheckOutcome.fail(documents + " documents, expected at least " + minDocuments);
        }
        if (maxDocuments != null && documents > maxDocuments) {
            return CheckOutcome.fail(documents + " documents, expected at most " + maxDocuments);
        }
        String trend = "";
        if (maxDropPercent != null) {
            Long previous = ctx.previousDocumentCounts().get(collection);
            if (previous == null) {
                trend = " (no previous run to compare with)";
            } else if (previous > 0) {
                double drop = (previous - documents) * 100.0 / previous;
                if (drop > maxDropPercent) {
                    return CheckOutcome.fail(
                            String.format(
                                    Locale.ROOT,
                                    "%d documents, down %.1f%% from %d in the previous run "
                                            + "(allowed: %.1f%%)",
                                    documents,
                                    drop,
                                    previous,
                                    maxDropPercent));
                }
                trend = String.format(Locale.ROOT, " (previous run: %d)", previous);
            }
        }
        return CheckOutcome.pass(documents + " documents" + trend);
    }
}
