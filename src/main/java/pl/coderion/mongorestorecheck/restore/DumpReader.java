package pl.coderion.mongorestorecheck.restore;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.RawBsonDocument;

import pl.coderion.mongorestorecheck.restore.DumpInfo.Format;

/**
 * Reads a {@code mongodump} backup from beginning to end, as a stream. This finds backups that were
 * cut off (also at a point where {@code mongorestore} would not notice it) and counts the
 * documents, so that the restored database can be compared with what the backup holds.
 */
public final class DumpReader {

    /** First four bytes of an archive, little-endian. */
    private static final int ARCHIVE_MAGIC = 0x8199e26d;

    private static final int TERMINATOR = -1;
    // documents are at most 16MB; oplog entries and headers may add a little
    private static final int MAX_DOCUMENT = 17 * 1024 * 1024;
    private static final int TAR_BLOCK = 512;

    private DumpReader() {}

    public static DumpContents read(Path file) throws IOException, DamagedBackupException {
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(file), 64 * 1024)) {
            PushbackInputStream in = new PushbackInputStream(raw, 2);
            byte[] head = in.readNBytes(2);
            in.unread(head);
            boolean gzip = head.length == 2 && head[0] == 0x1f && head[1] == (byte) 0x8b;
            InputStream data =
                    gzip
                            ? new BufferedInputStream(new GZIPInputStream(in, 64 * 1024), 64 * 1024)
                            : new BufferedInputStream(in, 64 * 1024);
            data.mark(TAR_BLOCK);
            byte[] start = data.readNBytes(TAR_BLOCK);
            data.reset();
            if (start.length >= 4 && littleEndian(start) == ARCHIVE_MAGIC) {
                data.skipNBytes(4);
                return readArchive(data, gzip);
            }
            if (start.length == TAR_BLOCK && isTarHeader(start)) {
                return readTar(data);
            }
            throw new DamagedBackupException(
                    "not a mongodump backup: expected the output of mongodump --archive, or a tar of"
                            + " the dump directory");
        } catch (ZipException e) {
            throw new DamagedBackupException("the gzip data is damaged: " + e.getMessage());
        } catch (EOFException e) {
            throw new DamagedBackupException("the file ends too early, so it was cut off");
        }
    }

    // ---- archive ------------------------------------------------------------------------------

    private static DumpContents readArchive(InputStream in, boolean gzip)
            throws IOException, DamagedBackupException {
        BsonDocument header = document(in, readLength(in));
        Map<String, Long> counts = new LinkedHashMap<>();
        Set<String> notCounted = new LinkedHashSet<>();
        Set<String> open = new LinkedHashSet<>();
        for (int length = readLength(in); length != TERMINATOR; length = readLength(in)) {
            BsonDocument meta = document(in, length);
            String namespace = string(meta, "db") + "." + string(meta, "collection");
            String type = string(meta, "type");
            // the data of a time series is stored under the name of its bucket collection
            open.add(
                    type.equals("timeseries")
                            ? string(meta, "db") + ".system.buckets." + string(meta, "collection")
                            : namespace);
            if (type.equals("view")
                    || type.equals("timeseries")
                    || isSystem(string(meta, "db"), string(meta, "collection"))) {
                notCounted.add(namespace);
            } else {
                counts.put(namespace, 0L);
            }
        }
        boolean oplog = false;
        Set<String> removed = new LinkedHashSet<>();
        while (true) {
            int length = readLengthOrEnd(in);
            if (length == 0) {
                break;
            }
            BsonDocument segment = document(in, length);
            String db = string(segment, "db");
            String collection = string(segment, "collection");
            String namespace = db + "." + collection;
            if (db.isEmpty() && collection.equals("oplog")) {
                oplog = true;
            }
            long documents = 0;
            for (int size = readLength(in); size != TERMINATOR; size = readLength(in)) {
                if (db.isEmpty() && collection.equals("oplog")) {
                    removedByOplog(document(in, size), removed);
                } else {
                    skipDocument(in, size);
                }
                documents++;
            }
            BsonValue eof = segment.get("EOF");
            if (eof != null && eof.isBoolean() && eof.asBoolean().getValue()) {
                open.remove(namespace);
            } else {
                open.add(namespace);
                long found = documents;
                counts.computeIfPresent(namespace, (ns, n) -> n + found);
            }
        }
        if (!open.isEmpty()) {
            throw new DamagedBackupException(
                    "the archive ends before the data of "
                            + String.join(", ", open)
                            + " is complete, so it was cut off");
        }
        counts.keySet().removeAll(notCounted);
        removeAll(counts, removed);
        return new DumpContents(
                new DumpInfo(
                        Format.ARCHIVE,
                        gzip,
                        "",
                        optional(header, "server_version"),
                        optional(header, "tool_version")),
                counts,
                oplog);
    }

    // ---- tar of a dump directory --------------------------------------------------------------

    private static DumpContents readTar(InputStream in) throws IOException, DamagedBackupException {
        Map<String, Long> counts = new LinkedHashMap<>();
        Set<String> roots = new LinkedHashSet<>();
        List<String> gzipped = new ArrayList<>();
        List<String> plain = new ArrayList<>();
        String serverVersion = null;
        String toolVersion = null;
        boolean oplog = false;
        String longName = null;
        long longSize = -1;
        // decided at the end, when the dump directory is known
        Map<String, Oplog> oplogs = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>(); // shortened file name -> collection
        Map<String, String[]> files = new LinkedHashMap<>(); // counted key -> database, file
        while (true) {
            byte[] header = in.readNBytes(TAR_BLOCK);
            if (header.length < TAR_BLOCK) {
                throw new DamagedBackupException(
                        "the tar archive ends before its end marker, so it was cut off");
            }
            if (isZero(header)) {
                break;
            }
            long size = isTarHeader(header) ? tarMemberSize(header) : -1;
            if (size < 0) {
                throw new DamagedBackupException("the tar archive is damaged");
            }
            long padding = (TAR_BLOCK - size % TAR_BLOCK) % TAR_BLOCK;
            char type = (char) header[156];
            if (type == 'S') {
                throw new DamagedBackupException(
                        "sparse tar members are not supported; pack the dump without --sparse");
            }
            if (type == 'L' || type == 'x') { // GNU and pax long names
                String text = new String(in.readNBytes(metadataSize(size)), StandardCharsets.UTF_8);
                in.skipNBytes(padding);
                String name = type == 'L' ? text.replace("\0", "") : paxPath(text);
                if (name != null) {
                    longName = name;
                }
                if (type == 'x') {
                    longSize = paxSize(text);
                }
                continue;
            }
            String name = longName != null ? longName : tarName(header);
            longName = null;
            if (longSize >= 0) { // members of 8 GB and more in POSIX archives
                size = longSize;
                padding = (TAR_BLOCK - size % TAR_BLOCK) % TAR_BLOCK;
                longSize = -1;
            }
            while (name.startsWith("./")) {
                name = name.substring(2);
            }
            String file = name.substring(name.lastIndexOf('/') + 1);
            boolean regular = type == '0' || type == 0;
            if (!regular || file.startsWith("._")) { // "._" files are written by macOS tar
                in.skipNBytes(size + padding);
                continue;
            }
            boolean gz = file.endsWith(".gz");
            String base = gz ? file.substring(0, file.length() - 3) : file;
            if (base.equals("prelude.json")) {
                String json = readText(in, size, gz);
                in.skipNBytes(padding);
                BsonDocument prelude = parseJson(json);
                serverVersion = optional(prelude, "ServerVersion");
                toolVersion = optional(prelude, "ToolVersion");
                continue;
            }
            if (base.endsWith(".metadata.json")) {
                BsonDocument metadata = parseJson(readText(in, size, gz));
                in.skipNBytes(padding);
                String full = optional(metadata, "collectionName");
                if (full != null) {
                    names.put(name.substring(0, name.lastIndexOf(".metadata.json")), full);
                }
                continue;
            }
            if (!base.endsWith(".bson")) {
                in.skipNBytes(size + padding);
                continue;
            }
            String[] parts = name.split("/");
            Member member = new Member(in, size);
            if (base.equals("oplog.bson") && parts.length <= 2) {
                // mongodump --gzip compresses the oplog without adding ".gz" to its name
                BufferedInputStream data = new BufferedInputStream(member);
                data.mark(2);
                boolean compressed = data.read() == 0x1f && data.read() == 0x8b;
                data.reset();
                Set<String> removed = new LinkedHashSet<>();
                long documents =
                        readDocuments(compressed ? new GZIPInputStream(data) : data, name, removed);
                member.skipRest();
                in.skipNBytes(padding);
                String directory = parts.length == 1 ? "" : parts[0];
                oplogs.put(directory, new Oplog(documents, removed));
                continue;
            }
            if (parts.length < 2) {
                throw new DamagedBackupException(
                        name
                                + " is not inside a database directory; pack the directory written by"
                                + " mongodump --out");
            }
            (gz ? gzipped : plain).add(name);
            roots.add(String.join("/", Arrays.copyOf(parts, parts.length - 2)));
            long documents = countDocuments(gz ? new GZIPInputStream(member) : member, name);
            member.skipRest();
            in.skipNBytes(padding);
            String key = name.substring(0, name.lastIndexOf(".bson"));
            files.put(key, new String[] {parts[parts.length - 2], base});
            counts.put(key, documents);
        }
        // everything after the end marker is padding, but a truncated gzip stream shows here
        in.transferTo(java.io.OutputStream.nullOutputStream());
        String root = roots.size() == 1 ? roots.iterator().next() : "";
        Set<String> removed = new LinkedHashSet<>();
        for (var entry : oplogs.entrySet()) {
            String directory = entry.getKey();
            if (directory.equals(root) || (roots.isEmpty() && directory.isEmpty())) {
                oplog = true;
                removed.addAll(entry.getValue().removed());
            } else { // a collection that happens to be called "oplog"
                String key = directory + "/oplog";
                (gzipped.isEmpty() ? plain : gzipped).add(key);
                roots.add("");
                files.put(key, new String[] {directory, "oplog.bson"});
                counts.put(key, entry.getValue().documents());
            }
        }
        Map<String, Long> namespaces = new LinkedHashMap<>();
        for (var entry : files.entrySet()) {
            String db = entry.getValue()[0];
            String base = entry.getValue()[1];
            // long names are shortened in the file name; the metadata has the real one
            String collection = names.get(entry.getKey());
            if (collection == null) {
                collection =
                        URLDecoder.decode(
                                base.substring(0, base.length() - 5).replace("+", "%2B"),
                                StandardCharsets.UTF_8);
            }
            if (!isSystem(db, collection)) {
                namespaces.put(db + "." + collection, counts.get(entry.getKey()));
            }
        }
        removeAll(namespaces, removed);
        if (gzipped.isEmpty() && plain.isEmpty()) {
            throw new DamagedBackupException("the tar archive contains no .bson files");
        }
        if (!gzipped.isEmpty() && !plain.isEmpty()) {
            throw new DamagedBackupException(
                    "the tar archive mixes .bson and .bson.gz files; it should hold one dump");
        }
        if (roots.size() > 1) {
            throw new DamagedBackupException(
                    "the tar archive holds more than one dump directory: " + roots);
        }
        return new DumpContents(
                new DumpInfo(
                        Format.TAR,
                        !gzipped.isEmpty(),
                        roots.isEmpty() ? "" : roots.iterator().next(),
                        serverVersion,
                        toolVersion),
                namespaces,
                oplog);
    }

    private record Oplog(long documents, Set<String> removed) {}

    /** Reads the oplog of a directory dump, collecting what it drops or renames. */
    private static long readDocuments(InputStream in, String name, Set<String> removed)
            throws IOException, DamagedBackupException {
        long documents = 0;
        try {
            for (int size = readLengthOrEnd(in); size != 0; size = readLengthOrEnd(in)) {
                removedByOplog(document(in, size), removed);
                documents++;
            }
        } catch (EOFException e) {
            throw new DamagedBackupException(name + " ends inside a document");
        }
        return documents;
    }

    /**
     * Adds the namespaces that an oplog entry drops or renames away; a database that is dropped is
     * added as {@code name.}.
     */
    private static void removedByOplog(BsonDocument entry, Set<String> removed) {
        if (!"c".equals(optional(entry, "op")) || !(entry.get("o") instanceof BsonDocument o)) {
            return;
        }
        String ns = string(entry, "ns");
        String db = ns.contains(".") ? ns.substring(0, ns.indexOf('.')) : ns;
        String dropped = optional(o, "drop");
        if (dropped != null) {
            removed.add(db + "." + dropped);
        }
        String renamed = optional(o, "renameCollection");
        if (renamed != null) {
            removed.add(renamed);
        }
        if (o.containsKey("dropDatabase")) {
            removed.add(db + ".");
        }
    }

    private static void removeAll(Map<String, Long> counts, Set<String> removed) {
        counts.keySet()
                .removeIf(ns ->
                        removed.contains(ns)
                                || removed.contains(ns.substring(0, ns.indexOf('.') + 1)));
    }

    private static long paxSize(String records) {
        for (String line : records.split("\n")) {
            int at = line.indexOf(" size=");
            if (at >= 0) {
                return Long.parseLong(line.substring(at + 6).trim());
            }
        }
        return -1;
    }

    private static long countDocuments(InputStream in, String name)
            throws IOException, DamagedBackupException {
        long documents = 0;
        try {
            for (int size = readLengthOrEnd(in); size != 0; size = readLengthOrEnd(in)) {
                skipDocument(in, size);
                documents++;
            }
        } catch (EOFException e) {
            throw new DamagedBackupException(name + " ends inside a document");
        }
        return documents;
    }

    /** The data of one tar member; fails if the archive ends before the member does. */
    private static final class Member extends InputStream {
        private final InputStream in;
        private long left;

        Member(InputStream in, long size) {
            this.in = in;
            this.left = size;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (left == 0) {
                return -1;
            }
            int read = in.read(buffer, offset, (int) Math.min(length, left));
            if (read < 0) {
                throw new EOFException();
            }
            left -= read;
            return read;
        }

        void skipRest() throws IOException {
            in.skipNBytes(left);
            left = 0;
        }
    }

    private static String readText(InputStream in, long size, boolean gzip)
            throws IOException, DamagedBackupException {
        byte[] bytes = in.readNBytes(metadataSize(size));
        InputStream data = new java.io.ByteArrayInputStream(bytes);
        if (gzip) {
            data = new GZIPInputStream(data);
        }
        return new String(data.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static int metadataSize(long size) throws DamagedBackupException {
        if (size > MAX_DOCUMENT) {
            throw new DamagedBackupException("the tar archive is damaged");
        }
        return (int) size;
    }

    private static String paxPath(String records) {
        for (String line : records.split("\n")) {
            int at = line.indexOf(" path=");
            if (at >= 0) {
                return line.substring(at + 6);
            }
        }
        return null;
    }

    private static String tarName(byte[] header) {
        String name = cString(header, 0, 100);
        String prefix = cString(header, 345, 155);
        // only POSIX ustar has a prefix field; GNU tar stores other data there
        return header[262] == 0 && !prefix.isEmpty() ? prefix + "/" + name : name;
    }

    private static String cString(byte[] bytes, int offset, int max) {
        int end = offset;
        while (end < offset + max && bytes[end] != 0) {
            end++;
        }
        return new String(bytes, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static boolean isTarHeader(byte[] header) {
        return new String(header, 257, 5, StandardCharsets.US_ASCII).equals("ustar");
    }

    private static long tarMemberSize(byte[] header) {
        if ((header[124] & 0x80) != 0) { // binary, for members of 8 GB and more
            long size = 0;
            for (int i = 128; i < 136; i++) {
                size = (size << 8) | (header[i] & 0xff);
            }
            return size;
        }
        try {
            return Long.parseLong(cString(header, 124, 12).trim(), 8);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    // ---- BSON ---------------------------------------------------------------------------------

    private static boolean isSystem(String db, String collection) {
        // the oplog of "mongodump --oplog" has no database
        return db.isEmpty()
                || db.equals("admin")
                || db.equals("config")
                || db.equals("local")
                || collection.startsWith("system.");
    }

    private static int littleEndian(byte[] bytes) {
        return ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static int readLength(InputStream in) throws IOException, DamagedBackupException {
        byte[] bytes = in.readNBytes(4);
        if (bytes.length < 4) {
            throw new EOFException();
        }
        return checked(littleEndian(bytes));
    }

    /** Like {@link #readLength}, but returns 0 when the stream ends here. */
    private static int readLengthOrEnd(InputStream in) throws IOException, DamagedBackupException {
        byte[] bytes = in.readNBytes(4);
        if (bytes.length == 0) {
            return 0;
        }
        if (bytes.length < 4) {
            throw new EOFException();
        }
        int length = checked(littleEndian(bytes));
        if (length == TERMINATOR) {
            throw new DamagedBackupException("unexpected end of a block, the data is damaged");
        }
        return length;
    }

    private static int checked(int length) throws DamagedBackupException {
        if (length != TERMINATOR && (length < 5 || length > MAX_DOCUMENT)) {
            throw new DamagedBackupException("invalid BSON length, the data is damaged");
        }
        return length;
    }

    /** Skips a document whose length was just read, checking its closing zero byte. */
    private static void skipDocument(InputStream in, int length)
            throws IOException, DamagedBackupException {
        in.skipNBytes(length - 5L);
        int last = in.read();
        if (last < 0) {
            throw new EOFException();
        }
        if (last != 0) {
            throw new DamagedBackupException("a BSON document is damaged");
        }
    }

    private static BsonDocument document(InputStream in, int length)
            throws IOException, DamagedBackupException {
        if (length == TERMINATOR) {
            throw new DamagedBackupException("a header is missing, the data is damaged");
        }
        byte[] bytes = new byte[length];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(length);
        if (in.readNBytes(bytes, 4, length - 4) < length - 4) {
            throw new EOFException();
        }
        try {
            // decoded at once, so that damaged contents fail here
            return BsonDocument.parse(new RawBsonDocument(bytes).toJson());
        } catch (RuntimeException e) {
            throw new DamagedBackupException("a BSON header is damaged");
        }
    }

    private static BsonDocument parseJson(String json) throws DamagedBackupException {
        try {
            return BsonDocument.parse(json);
        } catch (RuntimeException e) {
            throw new DamagedBackupException("prelude.json is damaged");
        }
    }

    private static String string(BsonDocument document, String key) {
        String value = optional(document, key);
        return value == null ? "" : value;
    }

    private static String optional(BsonDocument document, String key) {
        BsonValue value = document.get(key);
        return value != null && value.isString() ? value.asString().getValue() : null;
    }
}
