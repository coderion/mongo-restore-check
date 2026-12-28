package pl.coderion.mongorestorecheck.check;

import org.bson.Document;

/** Connects and pings the server. Always the first check. */
public final class ConnectivityCheck implements Check {

    @Override
    public String name() {
        return "connectivity";
    }

    @Override
    public CheckOutcome run(CheckContext ctx) {
        ctx.client().getDatabase("admin").runCommand(new Document("ping", 1));
        return CheckOutcome.pass("connected");
    }
}
