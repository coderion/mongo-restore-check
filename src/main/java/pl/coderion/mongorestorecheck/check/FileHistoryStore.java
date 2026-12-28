package pl.coderion.mongorestorecheck.check;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link HistoryStore} backed by a small JSON file ({@code history.json} in the report directory).
 */
public class FileHistoryStore implements HistoryStore {

    private static final Logger log = LoggerFactory.getLogger(FileHistoryStore.class);
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    /** On-disk representation. */
    public record Data(Instant lastSuccess, Map<String, Map<String, Long>> documentCounts) {
        public Data {
            documentCounts = documentCounts == null ? Map.of() : documentCounts;
        }
    }

    private final Path file;

    public FileHistoryStore(Path file) {
        this.file = file;
    }

    private Data load() {
        if (!Files.isRegularFile(file)) {
            return new Data(null, Map.of());
        }
        try {
            return MAPPER.readValue(file.toFile(), Data.class);
        } catch (RuntimeException e) {
            log.warn("History file {} is unreadable and will be ignored: {}", file, e.getMessage());
            return new Data(null, Map.of());
        }
    }

    @Override
    public Map<String, Long> previousDocumentCounts(String target) {
        return load().documentCounts().getOrDefault(target, Map.of());
    }

    @Override
    public Instant lastSuccess() {
        return load().lastSuccess();
    }

    @Override
    public synchronized void recordSuccess(
            Instant at, Map<String, Map<String, Long>> documentCountsByTarget) {
        Map<String, Map<String, Long>> merged = new HashMap<>(load().documentCounts());
        merged.putAll(documentCountsByTarget);
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), new Data(at, merged));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not update history file {}: {}", file, e.getMessage());
        }
    }
}
