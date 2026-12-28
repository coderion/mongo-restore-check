package pl.coderion.mongorestorecheck.check;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.mongodb.MongoNamespace;
import org.bson.Document;

/**
 * Compares the restored database with the backup itself: every collection stored in the backup has
 * to exist and hold the same number of documents. Always runs, no configuration needed.
 */
public final class BackupContentsCheck implements Check {

    private static final int LISTED = 10;

    @Override
    public String name() {
        return "matches-backup";
    }

    @Override
    public CheckOutcome run(CheckContext ctx) {
        if (ctx.filteredRestore()) {
            return CheckOutcome.pass(
                    "not compared: restore-args filter or rename parts of the backup");
        }
        // replaying the oplog changes the counts after the dump of each collection
        boolean oplog = ctx.dump().oplog();
        Map<String, Long> expected = new TreeMap<>(ctx.dump().documentCounts());
        List<String> differences = new ArrayList<>();
        long total = 0;
        for (Map.Entry<String, Long> entry : expected.entrySet()) {
            MongoNamespace namespace = Namespaces.parse(entry.getKey());
            if (!ctx.exists(namespace)) {
                // collections that the oplog drops or renames are not expected
                differences.add(entry.getKey() + " is missing");
                continue;
            }
            if (!oplog) {
                long restored = ctx.count(namespace, new Document());
                total += restored;
                if (restored != entry.getValue()) {
                    differences.add(
                            entry.getKey()
                                    + " has "
                                    + restored
                                    + " documents, the backup holds "
                                    + entry.getValue());
                }
            }
        }
        if (!differences.isEmpty()) {
            String more =
                    differences.size() > LISTED
                            ? " and " + (differences.size() - LISTED) + " more"
                            : "";
            return CheckOutcome.fail(
                    String.join("; ", differences.subList(0, Math.min(LISTED, differences.size())))
                            + more);
        }
        return CheckOutcome.pass(
                oplog
                        ? expected.size()
                                + " collections exist; with the oplog replayed, document counts"
                                + " are not compared"
                        : expected.size()
                                + " collections and "
                                + total
                                + " documents match the backup");
    }
}
