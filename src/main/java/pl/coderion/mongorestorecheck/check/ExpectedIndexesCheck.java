package pl.coderion.mongorestorecheck.check;

import java.util.ArrayList;
import java.util.List;

import org.bson.Document;

/** Expected indexes exist, written as {@code database.collection:index_name}. */
public final class ExpectedIndexesCheck implements Check {

    private final List<String> indexes;

    public ExpectedIndexesCheck(List<String> indexes) {
        this.indexes = indexes;
        indexes.forEach(ExpectedIndexesCheck::validate);
    }

    public static void validate(String index) {
        int colon = index.lastIndexOf(':');
        if (colon <= 0 || colon == index.length() - 1) {
            throw new IllegalArgumentException(
                    "Invalid index '" + index + "', expected database.collection:index_name");
        }
        Namespaces.parse(index.substring(0, colon));
    }

    @Override
    public String name() {
        return "expected-indexes";
    }

    @Override
    public CheckOutcome run(CheckContext ctx) {
        List<String> missing = new ArrayList<>();
        for (String index : indexes) {
            int colon = index.lastIndexOf(':');
            var namespace = Namespaces.parse(index.substring(0, colon));
            String name = index.substring(colon + 1);
            boolean found = false;
            if (ctx.exists(namespace)) {
                for (Document d : ctx.collection(namespace).listIndexes()) {
                    found |= name.equals(d.getString("name"));
                }
            }
            if (!found) {
                missing.add(index);
            }
        }
        return missing.isEmpty()
                ? CheckOutcome.pass(indexes.size() + " indexes present")
                : CheckOutcome.fail("missing indexes: " + String.join(", ", missing));
    }
}
