package de.kalypzo.agora.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NodeTokensTest {

    @TempDir Path dir;

    private NodeTokens tokens(String content) {
        Path file = dir.resolve("tokens");
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return NodeTokens.load(file);
    }

    @Test
    void patternMatchesPrefix() {
        var t = tokens("proxy-*=W\n");
        assertThat(t.authenticate("proxy-17", "W")).contains("proxy-17");
        assertThat(t.authenticate("proxy-", "W")).contains("proxy-");
        assertThat(t.authenticate("proxy", "W")).isEmpty();
        assertThat(t.authenticate("lobby-1", "W")).isEmpty();
        assertThat(t.authenticate("Proxy-1", "W")).isEmpty();
        assertThat(t.authenticate("proxy-1", "X")).isEmpty();
    }

    @Test
    void exactEntryWinsOverPattern() {
        var t = tokens("proxy-main=E\nproxy-*=W\n");
        assertThat(t.authenticate("proxy-main", "W")).isEmpty();
        assertThat(t.authenticate("proxy-main", "E")).contains("proxy-main");
        assertThat(t.authenticate("proxy-2", "W")).contains("proxy-2");
    }

    @Test
    void longestPatternWins() {
        var t = tokens("proxy-*=A\nproxy-eu-*=B\n");
        assertThat(t.authenticate("proxy-eu-1", "A")).isEmpty();
        assertThat(t.authenticate("proxy-eu-1", "B")).contains("proxy-eu-1");
        assertThat(t.authenticate("proxy-us-1", "A")).contains("proxy-us-1");
    }

    @Test
    void bareStarMatchesAnyNonEmptyId() {
        var t = tokens("*=S\n");
        assertThat(t.authenticate("anything", "S")).contains("anything");
        assertThat(t.authenticate("", "S")).isEmpty();
    }

    @Test
    void starNotAtEndIsInvalid() {
        for (String node : List.of("pro*xy", "*-lobby", "proxy-**")) {
            assertThatThrownBy(() -> tokens(node + "=SECRET\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("line 1")
                    .hasMessageNotContaining("SECRET");
        }
    }

    @Test
    void duplicatePatternIsInvalid() {
        assertThatThrownBy(() -> tokens("proxy-*=A\nproxy-*=B\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate");
    }

    @Test
    void toStringHidesPatternTokens() {
        assertThat(tokens("proxy-*=SECRET\n").toString()).contains("proxy-*").doesNotContain("SECRET");
    }
}
