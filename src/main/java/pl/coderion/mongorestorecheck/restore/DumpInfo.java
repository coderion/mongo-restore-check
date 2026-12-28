package pl.coderion.mongorestorecheck.restore;

/**
 * What can be learned about a {@code mongodump} backup without restoring it.
 *
 * @param format layout of the backup
 * @param gzip whether {@code mongorestore} needs {@code --gzip} (a compressed archive, or a
 *     directory dump with {@code .bson.gz} files)
 * @param root for {@link Format#TAR}: the directory inside the archive that holds the database
 *     directories ({@code ""} for the top level)
 * @param serverVersion version of the server the dump was taken from, {@code null} if unknown
 * @param toolVersion version of the mongodump that wrote the dump, {@code null} if unknown
 */
public record DumpInfo(
        Format format, boolean gzip, String root, String serverVersion, String toolVersion) {

    public enum Format {
        /** {@code mongodump --archive}, optionally gzip-compressed. */
        ARCHIVE,
        /** The output directory of {@code mongodump}, packed with tar (optionally gzip). */
        TAR,
        UNKNOWN
    }

    public static DumpInfo unknown() {
        return new DumpInfo(Format.UNKNOWN, false, "", null, null);
    }

    /** Major version of the source server, {@code null} if unknown. */
    public Integer serverMajor() {
        return majorOf(serverVersion);
    }

    static Integer majorOf(String version) {
        if (version == null) {
            return null;
        }
        int end = 0;
        while (end < version.length() && Character.isDigit(version.charAt(end))) {
            end++;
        }
        return end == 0 || end > 4 ? null : Integer.valueOf(version.substring(0, end));
    }
}
