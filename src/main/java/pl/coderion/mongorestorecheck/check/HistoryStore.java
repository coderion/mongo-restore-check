package pl.coderion.mongorestorecheck.check;

import java.time.Instant;
import java.util.Map;

/** Persists what the last successful run saw, so that later runs can detect shrinking data. */
public interface HistoryStore {

    /** Document counts per collection from the last successful run of the given target. */
    Map<String, Long> previousDocumentCounts(String target);

    /** Time of the last successful run, or {@code null}. */
    Instant lastSuccess();

    /** Stores the document counts and success time of a fully successful run. */
    void recordSuccess(Instant at, Map<String, Map<String, Long>> documentCountsByTarget);
}
