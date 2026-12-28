package pl.coderion.mongorestorecheck.check;

import java.time.Duration;
import java.util.List;

import com.mongodb.MongoException;
import com.mongodb.client.MongoClient;

import pl.coderion.mongorestorecheck.report.RunReport.CollectionCount;

/**
 * Tells whether a restore produced anything at all. The dump of an empty (usually: the wrong)
 * database restores without an error, so the exit code alone does not show it.
 *
 * @param collections the collections of the restored server, for the report
 * @param check the outcome, always present so that the report shows that it was verified
 * @param warning something suspicious that does not fail the run, or {@code null}
 */
public record RestoredContents(
        List<CollectionCount> collections, CheckResult check, String warning) {

    public static final String CHECK_NAME = "contents";

    /**
     * @param allowEmpty accept a server without collections or without documents
     */
    public static RestoredContents inspect(
            MongoClient client, Duration queryTimeout, boolean allowEmpty) {
        long start = System.nanoTime();
        try {
            return evaluate(CollectionInventory.collect(client, queryTimeout), allowEmpty, start);
        } catch (MongoException e) {
            // not the same as "no collections": allow-empty does not accept it
            String message = "the restored collections could not be listed: " + e.getMessage();
            return new RestoredContents(
                    List.of(), result(CheckStatus.FAILED, start, message), null);
        }
    }

    static RestoredContents evaluate(
            List<CollectionCount> collections, boolean allowEmpty, long start) {
        if (collections.isEmpty() && !allowEmpty) {
            String message =
                    "the backup was restored but contains no collections;"
                            + " was the right database dumped?"
                            + " (set allow-empty: true if this is expected)";
            return new RestoredContents(
                    collections, result(CheckStatus.FAILED, start, message), null);
        }
        // a count that could not be read is null: then it is not known whether it is empty
        boolean noDocuments =
                collections.stream().allMatch(c -> c.documents() != null && c.documents() == 0);
        String warning = noDocuments && !allowEmpty ? "All restored collections are empty." : null;
        return new RestoredContents(
                collections,
                result(CheckStatus.PASSED, start, "collections: " + collections.size()),
                warning);
    }

    private static CheckResult result(CheckStatus status, long start, String message) {
        return new CheckResult(
                CHECK_NAME, status, (System.nanoTime() - start) / 1_000_000, message);
    }
}
