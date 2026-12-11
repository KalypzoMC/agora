package de.kalypzo.agora.auth;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Node tokens from a file: one {@code node_id=token} per line, {@code #} starts a comment (E20). A node part ending in
 * {@code *} ({@code proxy-*=token}) is a prefix pattern for every node id starting with that prefix; an exact entry
 * wins over patterns, and among patterns the longest prefix wins.
 */
public final class NodeTokens {

    private static final byte[] DUMMY = new byte[32];

    private final Map<String, byte[]> tokens;
    /** Prefix (without the trailing {@code *}) to token. */
    private final Map<String, byte[]> patterns;

    private NodeTokens(Map<String, byte[]> tokens, Map<String, byte[]> patterns) {
        this.tokens = tokens;
        this.patterns = patterns;
    }

    public static NodeTokens load(Path file) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read tokens file " + file, e);
        }
        Map<String, byte[]> map = new HashMap<>();
        Map<String, byte[]> patterns = new HashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            String node = eq < 0 ? "" : line.substring(0, eq).strip();
            String token = eq < 0 ? "" : line.substring(eq + 1).strip();
            // Never put the line itself into the message: it contains a token.
            boolean pattern = node.endsWith("*");
            String key = pattern ? node.substring(0, node.length() - 1) : node;
            if (node.isEmpty() || token.isEmpty() || key.contains("*")) {
                throw new IllegalArgumentException("Invalid line " + (i + 1) + " in tokens file " + file);
            }
            if ((pattern ? patterns : map).put(key, token.getBytes(StandardCharsets.UTF_8)) != null) {
                throw new IllegalArgumentException("Duplicate " + (pattern ? "pattern" : "node") + " '" + node
                        + "' in tokens file " + file);
            }
        }
        return new NodeTokens(map, patterns);
    }

    /** Returns the node id if the token matches (constant-time comparison). */
    public Optional<String> authenticate(String nodeId, String token) {
        if (nodeId == null || nodeId.isEmpty() || token == null) return Optional.empty();
        byte[] expected = tokens.get(nodeId);
        if (expected == null) expected = longestPattern(nodeId);
        byte[] given = token.getBytes(StandardCharsets.UTF_8);
        boolean ok = MessageDigest.isEqual(expected != null ? expected : DUMMY, given) && expected != null;
        return ok ? Optional.of(nodeId) : Optional.empty();
    }

    private byte[] longestPattern(String nodeId) {
        String best = null;
        for (String prefix : patterns.keySet()) {
            if (nodeId.startsWith(prefix) && (best == null || prefix.length() > best.length())) best = prefix;
        }
        return best == null ? null : patterns.get(best);
    }

    @Override
    public String toString() {
        return "NodeTokens[nodes=" + tokens.keySet() + ", patterns="
                + patterns.keySet().stream().map(p -> p + "*").sorted().toList() + "]";
    }
}
