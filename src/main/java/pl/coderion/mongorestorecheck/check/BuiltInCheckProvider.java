package pl.coderion.mongorestorecheck.check;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import pl.coderion.mongorestorecheck.config.RestoreCheckProperties.CheckSpec;

/** Creates the checks that ship with the tool from a {@link CheckSpec}. */
public class BuiltInCheckProvider implements CheckProvider {

    @Override
    public Collection<Check> create(CheckSpec spec) {
        List<Check> checks = new ArrayList<>();
        boolean query = spec.filter() != null || spec.pipeline() != null;
        if (spec.collection() != null) {
            // an entry that only holds a query does not also count the collection
            if (!query
                    || spec.minDocuments() != null
                    || spec.maxDocuments() != null
                    || spec.maxDropPercent() != null) {
                checks.add(
                        new CollectionDocumentsCheck(
                                spec.collection(),
                                spec.minDocuments(),
                                spec.maxDocuments(),
                                spec.maxDropPercent()));
            }
            if (spec.freshnessField() != null) {
                checks.add(
                        new FreshnessCheck(
                                spec.collection(), spec.freshnessField(), spec.freshnessMaxAge()));
            }
        }
        if (query) {
            String name = spec.name() != null ? spec.name() : "query: " + spec.collection();
            checks.add(
                    new QueryCheck(
                            name,
                            spec.collection(),
                            spec.filter(),
                            spec.pipeline(),
                            spec.expect()));
        }
        if (Boolean.TRUE.equals(spec.validate())) {
            checks.add(new ValidateCheck());
        }
        if (!spec.indexes().isEmpty()) {
            checks.add(new ExpectedIndexesCheck(spec.indexes()));
        }
        return checks;
    }
}
