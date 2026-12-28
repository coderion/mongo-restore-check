package pl.coderion.mongorestorecheck.restore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.bson.BsonDocument;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DumpReaderTest {

    private static final byte[] MAGIC = {0x6d, (byte) 0xe2, (byte) 0x99, (byte) 0x81};
    private static final byte[] END = {-1, -1, -1, -1};

    @TempDir Path dir;

    private static byte[] bson(String json) {
        var buffer =
                new RawBsonDocument(BsonDocument.parse(json), new BsonDocumentCodec())
                        .getByteBuffer();
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    private static byte[] join(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static byte[] archive() {
        String orders = "{db: 'shop', collection: 'orders', EOF: false}";
        return join(
                MAGIC,
                bson("{server_version: '8.0.4', tool_version: '100.10.0'}"),
                bson("{db: 'shop', collection: 'orders', type: 'collection'}"),
                bson("{db: 'shop', collection: 'recent', type: 'view'}"),
                END,
                bson(orders),
                bson("{_id: 1}"),
                bson("{_id: 2}"),
                END,
                bson("{db: 'shop', collection: 'recent', EOF: true}"),
                END,
                bson("{db: 'shop', collection: 'orders', EOF: true}"),
                END);
    }

    private Path write(String name, byte[] bytes) throws IOException {
        return Files.write(dir.resolve(name), bytes);
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gz = new GZIPOutputStream(out)) {
            gz.write(bytes);
        }
        return out.toByteArray();
    }

    private static byte[] tar(Map<String, byte[]> files) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(out)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (var file : files.entrySet()) {
                var entry = new TarArchiveEntry(file.getKey());
                entry.setSize(file.getValue().length);
                tar.putArchiveEntry(entry);
                tar.write(file.getValue());
                tar.closeArchiveEntry();
            }
        }
        return out.toByteArray();
    }

    @Test
    void countsTheDocumentsOfAnArchive() throws Exception {
        DumpContents dump = DumpReader.read(write("a", archive()));

        assertThat(dump.documentCounts()).containsExactly(Map.entry("shop.orders", 2L));
        assertThat(dump.info().format()).isEqualTo(DumpInfo.Format.ARCHIVE);
        assertThat(dump.info().gzip()).isFalse();
        assertThat(dump.info().serverMajor()).isEqualTo(8);
        assertThat(dump.info().toolVersion()).isEqualTo("100.10.0");
        assertThat(dump.oplog()).isFalse();
    }

    @Test
    void doesNotCountTheOplogAsACollection() throws Exception {
        byte[] bytes =
                join(
                        MAGIC,
                        bson("{server_version: '8.0.4'}"),
                        bson("{db: '', collection: 'oplog'}"),
                        END,
                        bson("{db: '', collection: 'oplog', EOF: false}"),
                        bson("{op: 'i'}"),
                        END,
                        bson("{db: '', collection: 'oplog', EOF: true}"),
                        END);

        DumpContents dump = DumpReader.read(write("o", bytes));

        assertThat(dump.oplog()).isTrue();
        assertThat(dump.documentCounts()).isEmpty();
    }

    @Test
    void readsAGzipArchive() throws Exception {
        DumpContents dump = DumpReader.read(write("a.gz", gzip(archive())));

        assertThat(dump.info().gzip()).isTrue();
        assertThat(dump.documentCounts()).containsEntry("shop.orders", 2L);
    }

    @Test
    void findsAnArchiveCutOffAtAnyPoint() throws Exception {
        byte[] whole = archive();
        for (int length = MAGIC.length; length < whole.length; length++) {
            Path cut = write("cut", Arrays.copyOf(whole, length));
            assertThatThrownBy(() -> DumpReader.read(cut))
                    .as("cut at " + length)
                    .isInstanceOf(DamagedBackupException.class);
        }
    }

    @Test
    void findsACutOffGzip() throws Exception {
        byte[] whole = gzip(archive());
        Path cut = write("cut.gz", Arrays.copyOf(whole, whole.length - 12));

        assertThatThrownBy(() -> DumpReader.read(cut)).isInstanceOf(DamagedBackupException.class);
    }

    @Test
    void rejectsFilesThatAreNotDumps() throws Exception {
        Path text = write("notes.txt", "hello".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> DumpReader.read(text))
                .isInstanceOf(DamagedBackupException.class)
                .hasMessageContaining("not a mongodump backup");
    }

    @Test
    void countsTheDocumentsOfATarredDumpDirectory() throws Exception {
        byte[] bytes =
                tar(
                        Map.of(
                                "dump/shop/orders.bson",
                                join(bson("{_id: 1}"), bson("{_id: 2}"), bson("{_id: 3}")),
                                "dump/shop/odd%24name.bson",
                                new byte[0],
                                "dump/shop/orders.metadata.json",
                                "{}".getBytes(StandardCharsets.UTF_8),
                                "dump/prelude.json",
                                "{\"ServerVersion\": \"7.0.1\", \"ToolVersion\": \"100.9.0\"}"
                                        .getBytes(StandardCharsets.UTF_8),
                                "dump/oplog.bson",
                                bson("{op: 'i'}")));

        DumpContents dump = DumpReader.read(write("d.tar.gz", gzip(bytes)));

        assertThat(dump.info().format()).isEqualTo(DumpInfo.Format.TAR);
        assertThat(dump.info().root()).isEqualTo("dump");
        assertThat(dump.info().gzip()).isFalse();
        assertThat(dump.info().serverVersion()).isEqualTo("7.0.1");
        assertThat(dump.documentCounts())
                .containsOnly(Map.entry("shop.orders", 3L), Map.entry("shop.odd$name", 0L));
        assertThat(dump.oplog()).isTrue();
    }

    @Test
    void readsAGzippedOplogThatKeepsItsName() throws Exception {
        byte[] bytes =
                tar(
                        Map.of(
                                "shop/orders.bson.gz", gzip(bson("{_id: 1}")),
                                "shop/old.bson.gz", gzip(bson("{_id: 1}")),
                                "oplog.bson",
                                        gzip(
                                                bson(
                                                        "{op: 'c', ns: 'shop.$cmd', o: {drop:"
                                                                + " 'old'}}"))));

        DumpContents dump = DumpReader.read(write("d.tar", bytes));

        assertThat(dump.info().gzip()).isTrue();
        assertThat(dump.oplog()).isTrue();
        assertThat(dump.documentCounts()).containsOnly(Map.entry("shop.orders", 1L));
    }

    @Test
    void takesACollectionNamedOplogForACollection() throws Exception {
        byte[] bytes =
                tar(
                        Map.of(
                                "shop/oplog.bson", bson("{_id: 1}"),
                                "shop/orders.bson", bson("{_id: 1}")));

        DumpContents dump = DumpReader.read(write("d.tar", bytes));

        assertThat(dump.oplog()).isFalse();
        assertThat(dump.documentCounts()).containsKeys("shop.oplog", "shop.orders");
    }

    @Test
    void takesAShortenedNameFromTheMetadata() throws Exception {
        byte[] bytes =
                tar(
                        Map.of(
                                "shop/long%24abc.bson",
                                bson("{_id: 1}"),
                                "shop/long%24abc.metadata.json",
                                "{\"collectionName\": \"long_name\"}"
                                        .getBytes(StandardCharsets.UTF_8)));

        DumpContents dump = DumpReader.read(write("d.tar", bytes));

        assertThat(dump.documentCounts()).containsOnly(Map.entry("shop.long_name", 1L));
    }

    @Test
    void keepsDocumentValuesOutOfRestoreErrors() {
        String error =
                "E11000 duplicate key error index: email dup key: { email: \"a@example.com\" }\nnext";

        assertThat(DockerDatabaseRestorer.redact(error, "secret"))
                .isEqualTo("E11000 duplicate key error index: email dup key: {...}\nnext");
    }

    @Test
    void findsATruncatedCollectionInsideATar() throws Exception {
        byte[] document = bson("{_id: 1}");
        byte[] bytes =
                tar(Map.of("shop/orders.bson", Arrays.copyOf(document, document.length - 3)));
        Path file = write("d.tar", bytes);

        assertThatThrownBy(() -> DumpReader.read(file))
                .isInstanceOf(DamagedBackupException.class)
                .hasMessageContaining("shop/orders.bson");
    }

    @Test
    void findsACutOffTar() throws Exception {
        byte[] bytes = tar(Map.of("shop/orders.bson", bson("{_id: 1}")));
        Path file = write("d.tar", Arrays.copyOf(bytes, 1024));

        assertThatThrownBy(() -> DumpReader.read(file)).isInstanceOf(DamagedBackupException.class);
    }
}
