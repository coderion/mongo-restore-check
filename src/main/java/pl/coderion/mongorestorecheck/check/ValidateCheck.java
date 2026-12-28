package pl.coderion.mongorestorecheck.check;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.bson.Document;

/**
 * Runs the {@code validate} command on every restored collection, which verifies the stored data
 * and that the indexes are consistent with it.
 */
public final class ValidateCheck implements Check {

    @Override
    public String name() {
        return "validate";
    }

    @Override
    public CheckOutcome run(CheckContext ctx) {
        List<String> invalid = new ArrayList<>();
        int validated = 0;
        for (var namespace : CollectionInventory.namespaces(ctx.client())) {
            Document result =
                    ctx.client()
                            .getDatabase(namespace.getDatabaseName())
                            .withTimeout(ctx.maxTimeMillis(), TimeUnit.MILLISECONDS)
                            .runCommand(new Document("validate", namespace.getCollectionName()));
            validated++;
            if (!Boolean.TRUE.equals(result.getBoolean("valid"))) {
                invalid.add(namespace.getFullName() + ": " + result.get("errors"));
            }
        }
        return invalid.isEmpty()
                ? CheckOutcome.pass(validated + " collections are valid")
                : CheckOutcome.fail("invalid collections: " + String.join("; ", invalid));
    }
}
