package de.kalypzo.agora.data;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * The idempotency table for every write RPC (agora.md §5, R22). Keys are kept 24 h; the cleanup job (A-13) deletes
 * older ones.
 *
 * <p>A key is claimed at the <b>end</b> of the write transaction, together with its result, by one
 * {@code INSERT … ON CONFLICT DO NOTHING} (#13: one round trip instead of a claim first and a record later). If the key
 * is already there, the write rolls back and the stored result is replayed. A concurrent request with the same key
 * writes the same rows, so it waits on their row locks, and then on the unique index, until the first one commits (it
 * then replays) or rolls back (it then stores its own result). The result is stored as
 * {@code {"rpc": "<call>", "response": <JsonFormat>}}, so a key reused for a different call is recognised.
 */
final class Idempotency {

    private static final int QUERY_TIMEOUT_SECONDS = 5;
    private static final JsonFormat.Printer PRINTER = JsonFormat.printer().omittingInsignificantWhitespace();
    private static final JsonFormat.Parser PARSER = JsonFormat.parser();

    private Idempotency() {}

    /** The stored result of a key that was seen before. */
    record Stored(String rpc, String responseJson) {}

    static String requireKey(String key) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("idempotency key missing");
        return key;
    }

    /**
     * Claims the key with its result in the current transaction; {@code false} if the key was already there (the
     * caller rolls back and replays it).
     */
    static boolean store(Connection c, String key, String rpc, Message response) throws SQLException {
        String json;
        try {
            json = "{\"rpc\":\"" + rpc + "\",\"response\":" + PRINTER.print(response) + "}";
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("response not printable as JSON", e);
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO pantheon_idempotency (idempotency_key, result)"
                + " VALUES (?, ?::jsonb) ON CONFLICT DO NOTHING")) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            ps.setString(1, key);
            ps.setString(2, json);
            return ps.executeUpdate() == 1;
        }
    }

    /** The stored result of the key, or {@code null} if it was never stored (or the cleanup removed it). */
    static Stored lookup(Connection c, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT result->>'rpc', (result->'response')::text FROM pantheon_idempotency WHERE idempotency_key = ?")) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Stored(rs.getString(1), rs.getString(2)) : null;
            }
        }
    }

    /** The stored response; a key that was used for another call is an {@link IllegalArgumentException}. */
    @SuppressWarnings("unchecked")
    static <M extends Message> M replay(Stored stored, String key, String rpc, Message.Builder builder) {
        if (!rpc.equals(stored.rpc()) || stored.responseJson() == null) {
            throw new IllegalArgumentException("idempotency key " + key + " was used for a different call");
        }
        try {
            PARSER.merge(stored.responseJson(), builder);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("stored result of " + key + " is not readable", e);
        }
        return (M) builder.build();
    }
}
