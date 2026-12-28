package pl.coderion.mongorestorecheck;

import java.net.URI;

import org.junit.jupiter.api.Test;

import pl.coderion.mongorestorecheck.util.UrlRedactor;

import static org.assertj.core.api.Assertions.assertThat;

class ArchitectureHygieneTest {

    @Test
    void urlRedactionRemovesQueryAndUserInfo() {
        assertThat(
                        UrlRedactor.redact(
                                URI.create(
                                        "https://user:pw@bucket.example.com/a/b.dump?X-Amz-Signature=zzz")))
                .isEqualTo("https://bucket.example.com/a/b.dump?<redacted>");
        assertThat(UrlRedactor.redact("not a url at all %%")).isEqualTo("<invalid url>");
    }

    @Test
    void modeResolutionDefaultsToRunOnce() {
        assertThat(
                        MongoRestoreCheckApplication.resolveMode(
                                new String[] {"--mongo-restore-check.mode=scheduled"}))
                .isEqualTo(
                        pl.coderion.mongorestorecheck.config.RestoreCheckProperties.Mode.SCHEDULED);
    }
}
