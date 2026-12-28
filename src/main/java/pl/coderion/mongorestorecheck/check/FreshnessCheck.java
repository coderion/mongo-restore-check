package pl.coderion.mongorestorecheck.check;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import com.mongodb.MongoNamespace;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.types.ObjectId;

/**
 * The newest value of a field must not be older than {@code max-age}. The field holds dates, or
 * ObjectIds (such as {@code _id}), whose creation time is used.
 */
public final class FreshnessCheck implements Check {

    private final String collection;
    private final MongoNamespace namespace;
    private final String field;
    private final Duration maxAge;

    public FreshnessCheck(String collection, String field, Duration maxAge) {
        this.collection = collection;
        this.namespace = Namespaces.parse(collection);
        this.field = field;
        this.maxAge = maxAge;
    }

    @Override
    public String name() {
        return "freshness: " + collection + "." + field;
    }

    @Override
    public CheckOutcome run(CheckContext ctx) {
        Instant newest = newest(ctx, BsonType.DATE_TIME);
        if (newest == null) {
            newest = newest(ctx, BsonType.OBJECT_ID);
        }
        if (newest == null) {
            return CheckOutcome.fail(
                    "no documents with a date or ObjectId in " + collection + "." + field);
        }
        Duration age = Duration.ofSeconds(Duration.between(newest, Instant.now()).toSeconds());
        if (age.compareTo(maxAge) > 0) {
            return CheckOutcome.fail(
                    "newest value " + newest + " is " + age + " old, allowed " + maxAge);
        }
        return CheckOutcome.pass("newest value " + newest + " (" + age + " old)");
    }

    private Instant newest(CheckContext ctx, BsonType type) {
        Document found =
                ctx.collection(namespace)
                        .find(Filters.type(field, type))
                        .sort(Sorts.descending(field))
                        .limit(1)
                        .maxTime(ctx.maxTimeMillis(), TimeUnit.MILLISECONDS)
                        .first();
        if (found == null) {
            return null;
        }
        Object value = found;
        for (String part : field.split("\\.")) {
            value = value instanceof Document d ? d.get(part) : null;
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        if (value instanceof ObjectId id) {
            return id.getDate().toInstant();
        }
        // a path through an array, for example
        throw new IllegalStateException("the field " + field + " has to be a plain field");
    }
}
