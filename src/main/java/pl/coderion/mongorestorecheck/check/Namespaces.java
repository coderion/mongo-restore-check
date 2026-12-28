package pl.coderion.mongorestorecheck.check;

import com.mongodb.MongoNamespace;

/** Parses {@code database.collection} names taken from the configuration. */
public final class Namespaces {

    private Namespaces() {}

    /** The database name ends at the first dot; a collection name may contain more. */
    public static MongoNamespace parse(String name) {
        int dot = name.indexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            throw new IllegalArgumentException(
                    "Invalid collection '" + name + "', expected database.collection");
        }
        return new MongoNamespace(name.substring(0, dot), name.substring(dot + 1));
    }
}
