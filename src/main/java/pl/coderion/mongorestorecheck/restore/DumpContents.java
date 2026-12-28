package pl.coderion.mongorestorecheck.restore;

import java.util.Map;

/**
 * The result of reading a whole backup before restoring it.
 *
 * @param info format and versions
 * @param documentCounts number of documents per namespace ({@code database.collection}) as stored
 *     in the backup; views, time series and system collections are not listed
 * @param oplog the dump contains an oplog ({@code mongodump --oplog}) that has to be replayed
 */
public record DumpContents(DumpInfo info, Map<String, Long> documentCounts, boolean oplog) {

    public DumpContents {
        documentCounts = Map.copyOf(documentCounts);
    }

    public static DumpContents unknown() {
        return new DumpContents(DumpInfo.unknown(), Map.of(), false);
    }
}
