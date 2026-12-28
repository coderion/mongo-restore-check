package pl.coderion.mongorestorecheck.check;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.mongodb.MongoNamespace;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.Document;

/**
 * A custom query compared with an expectation such as {@code "> 0"}. With a {@code filter} the
 * result is the number of matching documents; with a {@code pipeline} it is the first field other
 * than {@code _id} of the first document that the aggregation returns.
 */
public final class QueryCheck implements Check {

    private final String name;
    private final MongoNamespace namespace;
    private final BsonDocument filter;
    private final List<BsonDocument> pipeline;
    private final String expect;

    public QueryCheck(
            String name, String collection, String filter, String pipeline, String expect) {
        this.name = name;
        this.namespace = Namespaces.parse(collection);
        this.filter = filter == null ? null : BsonDocument.parse(filter);
        this.pipeline = pipeline == null ? null : parsePipeline(pipeline);
        this.expect = expect;
        ExpectEvaluator.matches(expect, "0"); // validates the expression syntax early
    }

    /** The stages of a JSON array; stages that write are refused. */
    public static List<BsonDocument> parsePipeline(String json) {
        List<BsonDocument> stages = new ArrayList<>();
        for (BsonValue stage : BsonArray.parse(json)) {
            BsonDocument document = stage.asDocument();
            if (document.containsKey("$out") || document.containsKey("$merge")) {
                throw new IllegalArgumentException(
                        "A check must not write: $out and $merge are not allowed");
            }
            stages.add(document);
        }
        return stages;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public CheckOutcome run(CheckContext ctx) {
        // a mistyped name would otherwise count 0 documents and satisfy "= 0"
        if (!ctx.exists(namespace)) {
            return CheckOutcome.fail("collection " + namespace + " does not exist");
        }
        String actual;
        if (pipeline == null) {
            actual = String.valueOf(ctx.count(namespace, filter));
        } else {
            Document first =
                    ctx.collection(namespace)
                            .aggregate(pipeline)
                            .maxTime(ctx.maxTimeMillis(), TimeUnit.MILLISECONDS)
                            .first();
            // $count returns no document at all when there is nothing to count
            if (first == null && pipeline.getLast().containsKey("$count")) {
                first = new Document("count", 0);
            }
            if (first == null) {
                return CheckOutcome.fail("query returned no documents");
            }
            String key =
                    first.keySet().stream().filter(k -> !k.equals("_id")).findFirst().orElse("_id");
            actual = String.valueOf(first.get(key));
        }
        return ExpectEvaluator.matches(expect, actual)
                ? CheckOutcome.pass("result " + actual + " satisfies '" + expect + "'")
                : CheckOutcome.fail("result " + actual + " does not satisfy '" + expect + "'");
    }
}
