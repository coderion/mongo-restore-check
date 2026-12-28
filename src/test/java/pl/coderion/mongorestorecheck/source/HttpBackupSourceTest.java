package pl.coderion.mongorestorecheck.source;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.coderion.mongorestorecheck.TestConfig;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@WireMockTest
class HttpBackupSourceTest {

    private static final String TOKEN = "s3cr3t-token-value";
    private static final byte[] DATA =
            "PGDMP-fake-backup-content".repeat(20).getBytes(StandardCharsets.UTF_8);
    private static final Function<String, String> ENV =
            name -> "BACKUP_TOKEN".equals(name) ? "Bearer " + TOKEN : null;

    @TempDir Path work;

    private HttpBackupSource source(String url, Map<String, Object> extra) {
        return source(url, extra, ENV, Clock.systemUTC());
    }

    private HttpBackupSource source(
            String url, Map<String, Object> extra, Function<String, String> env, Clock clock) {
        Map<String, Object> p = new HashMap<>();
        p.put("mongo-restore-check.source.type", "http");
        p.put("mongo-restore-check.source.url", url);
        p.put("mongo-restore-check.source.allow-insecure-http", "true");
        p.put("mongo-restore-check.source.auth.value-from-env", "BACKUP_TOKEN");
        p.put("mongo-restore-check.source.max-retries", "0");
        p.putAll(extra);
        return new HttpBackupSource(TestConfig.bind(p).source(), work, clock, env);
    }

    private static String url(WireMockRuntimeInfo wm, String path) {
        return "http://localhost:" + wm.getHttpPort() + path;
    }

    private void assertWorkDirEmpty() throws Exception {
        try (var s = Files.list(work)) {
            assertThat(s).isEmpty();
        }
    }

    @Test
    void downloadsWithAuthHeaderAndReadsLastModified(WireMockRuntimeInfo wm) throws Exception {
        wm.getWireMock()
                .register(
                        get("/db.archive")
                                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                                .willReturn(
                                        aResponse()
                                                .withStatus(200)
                                                .withBody(DATA)
                                                .withHeader(
                                                        "Last-Modified",
                                                        "Wed, 21 Oct 2026 07:28:00 GMT")));

        Path file;
        try (BackupHandle h = source(url(wm, "/db.archive"), Map.of()).fetch()) {
            file = h.file();
            assertThat(Files.readAllBytes(file)).isEqualTo(DATA);
            assertThat(h.metadata().name()).isEqualTo("db.archive");
            assertThat(h.metadata().sizeBytes()).isEqualTo(DATA.length);
            assertThat(h.metadata().lastModified())
                    .isEqualTo(Instant.parse("2026-10-21T07:28:00Z"));
            if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
                assertThat(Files.getPosixFilePermissions(file)).hasSize(2); // rw-------
            }
        }
        assertThat(file).doesNotExist();
        assertWorkDirEmpty();
    }

    @Test
    void authenticationFailuresAreReportedWithoutLeakingSecrets(WireMockRuntimeInfo wm)
            throws Exception {
        wm.getWireMock()
                .register(get(urlPathEqualTo("/u")).willReturn(aResponse().withStatus(401)));
        wm.getWireMock()
                .register(get(urlPathEqualTo("/f")).willReturn(aResponse().withStatus(403)));

        assertThatThrownBy(() -> source(url(wm, "/u"), Map.of()).fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("HTTP 401")
                .hasMessageNotContaining(TOKEN);
        assertThatThrownBy(() ->
                        source(url(wm, "/f?X-Amz-Signature=abc123supersecret"), Map.of()).fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("HTTP 403")
                .hasMessageNotContaining("abc123supersecret")
                .hasMessageNotContaining(TOKEN);
        assertWorkDirEmpty();
    }

    @Test
    void notFound(WireMockRuntimeInfo wm) throws Exception {
        wm.getWireMock().register(get("/missing.archive").willReturn(aResponse().withStatus(404)));
        assertThatThrownBy(() -> source(url(wm, "/missing.archive"), Map.of()).fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("404");
        assertWorkDirEmpty();
    }

    @Test
    void timeoutWaitingForTheServer(WireMockRuntimeInfo wm) throws Exception {
        wm.getWireMock()
                .register(
                        get("/slow.archive")
                                .willReturn(
                                        aResponse()
                                                .withStatus(200)
                                                .withBody(DATA)
                                                .withFixedDelay(3000)));
        assertThatThrownBy(() ->
                        source(
                                        url(wm, "/slow.archive"),
                                        Map.of(
                                                "mongo-restore-check.source.response-timeout",
                                                "500ms"))
                                .fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("Timeout");
        assertWorkDirEmpty();
    }

    @Test
    void sizeLimitIsEnforcedFromContentLength(WireMockRuntimeInfo wm) throws Exception {
        wm.getWireMock()
                .register(
                        get("/big.archive")
                                .willReturn(aResponse().withStatus(200).withBody(new byte[4096])));
        assertThatThrownBy(() ->
                        source(
                                        url(wm, "/big.archive"),
                                        Map.of("mongo-restore-check.source.max-size", "1KB"))
                                .fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("max-size");
        assertWorkDirEmpty();
    }

    @Test
    void sizeLimitIsEnforcedWhileStreaming() throws Exception {
        // no Content-Length (chunked): only the streaming counter can stop this
        try (RawServer server = new RawServer(RawServer.Mode.CHUNKED_ENDLESS)) {
            assertThatThrownBy(() ->
                            source(
                                            "http://localhost:" + server.port() + "/x.archive",
                                            Map.of("mongo-restore-check.source.max-size", "10KB"))
                                    .fetch())
                    .isInstanceOf(BackupSourceException.class)
                    .hasMessageContaining("max-size");
        }
        assertWorkDirEmpty();
    }

    @Test
    void httpsIsRequiredByDefault(WireMockRuntimeInfo wm) throws Exception {
        assertThatThrownBy(() ->
                        source(
                                        url(wm, "/db.archive"),
                                        Map.of(
                                                "mongo-restore-check.source.allow-insecure-http",
                                                "false"))
                                .fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("HTTPS is required");
        assertThat(wm.getWireMock().find(getRequestedFor(urlEqualTo("/db.archive"))))
                .isEmpty(); // nothing was sent
        assertWorkDirEmpty();
    }

    @Test
    void missingTokenVariableIsReportedByName(WireMockRuntimeInfo wm) {
        assertThatThrownBy(() ->
                        source(url(wm, "/db.archive"), Map.of(), name -> null, Clock.systemUTC())
                                .fetch())
                .isInstanceOf(BackupSourceException.class)
                .hasMessageContaining("BACKUP_TOKEN");
    }

    @Test
    void datePlaceholderFallsBackToYesterdayAndDatesTheBackupFromItsName(WireMockRuntimeInfo wm)
            throws Exception {
        wm.getWireMock()
                .register(get("/db-2026-03-10.archive").willReturn(aResponse().withStatus(404)));
        wm.getWireMock()
                .register(
                        get("/db-2026-03-09.archive")
                                .willReturn(aResponse().withStatus(200).withBody(DATA)));
        Clock clock = Clock.fixed(Instant.parse("2026-03-10T02:00:00Z"), ZoneOffset.UTC);

        try (BackupHandle h = source(url(wm, "/db-{date}.archive"), Map.of(), ENV, clock).fetch()) {
            assertThat(h.metadata().name()).isEqualTo("db-2026-03-09.archive");
            assertThat(h.metadata().lastModified())
                    .isEqualTo(Instant.parse("2026-03-09T00:00:00Z"));
        }
    }

    @Test
    void readsExpectedChecksumFromUrlAndSendsAuthOnlyToTheSameHost(WireMockRuntimeInfo wm)
            throws Exception {
        String hex = ChecksumVerifierSha(DATA);
        wm.getWireMock()
                .register(
                        get("/db.archive").willReturn(aResponse().withStatus(200).withBody(DATA)));
        wm.getWireMock()
                .register(
                        get("/db.archive.sha256")
                                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                                .willReturn(
                                        aResponse()
                                                .withStatus(200)
                                                .withBody(hex + "  db.archive\n")));

        try (BackupHandle h =
                source(
                                url(wm, "/db.archive"),
                                Map.of(
                                        "mongo-restore-check.source.checksum-url",
                                        url(wm, "/db.archive.sha256")))
                        .fetch()) {
            assertThat(h.metadata().expectedSha256()).isEqualTo(hex);
        }
        try (BackupHandle h =
                source(
                                url(wm, "/db.archive"),
                                Map.of("mongo-restore-check.source.checksum-suffix", ".sha256"))
                        .fetch()) {
            assertThat(h.metadata().expectedSha256()).isEqualTo(hex);
        }
    }

    @Test
    void redirectsKeepHttpsRulesAndDropAuthOnOtherOrigins(WireMockRuntimeInfo wm) throws Exception {
        // the "other origin" is the same WireMock server addressed through 127.0.0.1 instead of
        // localhost
        wm.getWireMock()
                .register(
                        get("/start.archive")
                                .willReturn(
                                        aResponse()
                                                .withStatus(302)
                                                .withHeader(
                                                        "Location",
                                                        "http://127.0.0.1:"
                                                                + wm.getHttpPort()
                                                                + "/final.archive")));
        wm.getWireMock()
                .register(
                        get("/final.archive")
                                .withHeader("Authorization", absent())
                                .willReturn(aResponse().withStatus(200).withBody(DATA)));

        try (BackupHandle h = source(url(wm, "/start.archive"), Map.of()).fetch()) {
            assertThat(h.metadata().sizeBytes()).isEqualTo(DATA.length);
        }
        wm.getWireMock()
                .register(
                        get("/https-only.archive")
                                .willReturn(
                                        aResponse()
                                                .withStatus(302)
                                                .withHeader("Location", "ftp://example.com/x")));
        assertThatThrownBy(() ->
                        source(
                                        url(wm, "/https-only.archive"),
                                        Map.of(
                                                "mongo-restore-check.source.allow-insecure-http",
                                                "false",
                                                "mongo-restore-check.source.url",
                                                url(wm, "/https-only.archive")))
                                .fetch())
                .isInstanceOf(BackupSourceException.class);
    }

    @Test
    void resumesInterruptedDownloadWithRange() throws Exception {
        try (RawServer server = new RawServer(RawServer.Mode.RESUMABLE)) {
            try (BackupHandle h =
                    source(
                                    "http://localhost:" + server.port() + "/r.archive",
                                    Map.of("mongo-restore-check.source.max-retries", "2"))
                            .fetch()) {
                assertThat(Files.readAllBytes(h.file())).isEqualTo(RawServer.PAYLOAD);
            }
            assertThat(server.rangeHeaders()).hasSize(2);
            assertThat(server.rangeHeaders().get(0)).isNull();
            assertThat(server.rangeHeaders().get(1)).isEqualTo("bytes=400-");
        }
        assertWorkDirEmpty();
    }

    @Test
    void restartsFromScratchWhenTheServerIgnoresRange() throws Exception {
        try (RawServer server = new RawServer(RawServer.Mode.NO_RANGE_SUPPORT)) {
            try (BackupHandle h =
                    source(
                                    "http://localhost:" + server.port() + "/r.archive",
                                    Map.of("mongo-restore-check.source.max-retries", "2"))
                            .fetch()) {
                assertThat(Files.readAllBytes(h.file())).isEqualTo(RawServer.PAYLOAD);
            }
        }
    }

    @Test
    void failsAfterRetriesAreExhausted() throws Exception {
        try (RawServer server = new RawServer(RawServer.Mode.ALWAYS_TRUNCATED)) {
            assertThatThrownBy(() ->
                            source(
                                            "http://localhost:" + server.port() + "/r.archive",
                                            Map.of("mongo-restore-check.source.max-retries", "1"))
                                    .fetch())
                    .isInstanceOf(BackupSourceException.class)
                    .hasMessageContaining("failed after 2 attempt");
        }
        assertWorkDirEmpty();
    }

    private static String ChecksumVerifierSha(byte[] data) throws Exception {
        var md = java.security.MessageDigest.getInstance("SHA-256");
        return java.util.HexFormat.of().formatHex(md.digest(data));
    }

    /**
     * Minimal HTTP/1.1 server that can cut a response short, which WireMock cannot do
     * deterministically.
     */
    static final class RawServer implements AutoCloseable {
        enum Mode {
            RESUMABLE,
            NO_RANGE_SUPPORT,
            ALWAYS_TRUNCATED,
            CHUNKED_ENDLESS
        }

        static final byte[] PAYLOAD = new byte[1000];

        static {
            for (int i = 0; i < PAYLOAD.length; i++) {
                PAYLOAD[i] = (byte) ('a' + i % 26);
            }
        }

        private final ServerSocket socket;
        private final Mode mode;
        private final List<String> ranges = new CopyOnWriteArrayList<>();
        private volatile boolean closed;

        RawServer(Mode mode) throws Exception {
            this.mode = mode;
            this.socket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
            Thread t = new Thread(this::loop, "raw-server");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        List<String> rangeHeaders() {
            return new ArrayList<>(ranges);
        }

        private void loop() {
            while (!closed) {
                try (Socket s = socket.accept()) {
                    handle(s);
                } catch (Exception e) {
                    // connection cut on purpose, or server closed
                }
            }
        }

        private void handle(Socket s) throws Exception {
            var in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream()));
            String range = null;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("range:")) {
                    range = line.substring(6).trim();
                }
            }
            ranges.add(range);
            var out = s.getOutputStream();
            if (mode == Mode.CHUNKED_ENDLESS) {
                out.write(
                        ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n")
                                .getBytes());
                byte[] chunk = new byte[8192];
                for (int i = 0; i < 100; i++) {
                    out.write((Integer.toHexString(chunk.length) + "\r\n").getBytes());
                    out.write(chunk);
                    out.write("\r\n".getBytes());
                    out.flush();
                }
                return;
            }
            boolean first = ranges.size() == 1;
            if (mode == Mode.ALWAYS_TRUNCATED || (first && mode != Mode.CHUNKED_ENDLESS)) {
                out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\nAccept-Ranges: bytes\r\nETag: \"v1\"\r\n"
                                        + "Connection: close\r\n\r\n")
                                .getBytes());
                out.write(PAYLOAD, 0, 400);
                out.flush();
                return; // closing the socket early = truncated body
            }
            if (mode == Mode.RESUMABLE && range != null) {
                out.write(
                        ("HTTP/1.1 206 Partial Content\r\nContent-Length: 600\r\n"
                                        + "Content-Range: bytes 400-999/1000\r\nConnection: close\r\n\r\n")
                                .getBytes());
                out.write(PAYLOAD, 400, 600);
            } else {
                out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\nConnection: close\r\n\r\n")
                                .getBytes());
                out.write(PAYLOAD);
            }
            out.flush();
        }

        @Override
        public void close() throws Exception {
            closed = true;
            socket.close();
        }
    }
}
