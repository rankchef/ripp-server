package mk.ripp.stores;

import mk.ripp.model.RipMetadata;
import mk.ripp.model.RipSummary;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class RipStore implements AutoCloseable {
    public static final int HASH_LENGTH = 32;

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS rips (
                id            TEXT PRIMARY KEY,
                file_name     TEXT    NOT NULL,
                chunk_size    INTEGER NOT NULL,
                file_size     INTEGER NOT NULL,
                chunk_hashes  BLOB    NOT NULL,
                rip_name      TEXT
            )
            """;

    private final Connection connection;

    public RipStore(Path dbFile) {
        try {
            Files.createDirectories(dbFile.getParent());
            connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA busy_timeout=5000");
                statement.execute(CREATE_TABLE);
                if (!hasRipName(statement)) {
                    try {
                        statement.executeUpdate("ALTER TABLE rips ADD COLUMN rip_name TEXT");
                    } catch (SQLException e) {
                        // Another tracker process may have migrated the database first.
                        if (!hasRipName(statement)) throw e;
                    }
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not open rip database " + dbFile, e);
        }
    }

    private static boolean hasRipName(Statement statement) throws SQLException {
        try (var rows = statement.executeQuery("PRAGMA table_info(rips)")) {
            while (rows.next()) {
                if ("rip_name".equals(rows.getString("name"))) return true;
            }
            return false;
        }
    }

    public synchronized RipMetadata publish(String fileName, long fileSize, int chunkSize, List<byte[]> chunkHashes,
                                            String ripName) {
        byte[] hashes = pack(chunkHashes);
        var rip = new RipMetadata(UUID.randomUUID(), fileName, fileSize, chunkSize, chunkHashes);
        String insert = """
                INSERT INTO rips (id, file_name, file_size, chunk_size, chunk_hashes, rip_name)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(insert)) {
            statement.setString(1, rip.id().toString());
            statement.setString(2, fileName);
            statement.setLong(3, fileSize);
            statement.setInt(4, chunkSize);
            statement.setBytes(5, hashes);
            statement.setString(6, ripName);
            statement.executeUpdate();
            return rip;
        } catch (SQLException e) {
            throw new IllegalStateException("Could not publish rip " + fileName, e);
        }
    }

    /** Discovery and signaling only need membership, never the entire hash list. */
    public synchronized boolean contains(UUID id) {
        try (var statement = connection.prepareStatement("SELECT 1 FROM rips WHERE id = ?")) {
            statement.setString(1, id.toString());
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not look up rip " + id, e);
        }
    }

    public synchronized Optional<RipMetadata> find(UUID id) {
        String sql = "SELECT file_name, file_size, chunk_size, chunk_hashes FROM rips WHERE id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id.toString());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new RipMetadata(
                        id,
                        rows.getString("file_name"),
                        rows.getLong("file_size"),
                        rows.getInt("chunk_size"),
                        unpack(rows.getBytes("chunk_hashes"))
                ));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read rip " + id, e);
        }
    }

    public synchronized List<RipSummary> latest(int limit) {
        return summaries(" ORDER BY rowid DESC LIMIT ?", limit);
    }

    public synchronized List<RipSummary> summaries(UUID id) {
        return id == null ? summaries("", null) : summaries(" WHERE id = ?", id.toString());
    }

    private List<RipSummary> summaries(String suffix, Object parameter) {
        String sql = """
                SELECT id, file_name, file_size, chunk_size, length(chunk_hashes) / ? AS total_chunks, rip_name FROM rips
                """ + suffix;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, HASH_LENGTH);
            if (parameter != null) statement.setObject(2, parameter);
            try (ResultSet rows = statement.executeQuery()) {
                List<RipSummary> rips = new ArrayList<>();
                while (rows.next()) {
                    rips.add(new RipSummary(
                            UUID.fromString(rows.getString("id")),
                            rows.getString("file_name"),
                            rows.getLong("file_size"),
                            rows.getInt("chunk_size"),
                            rows.getInt("total_chunks"),
                            rows.getString("rip_name")
                    ));
                }
                return rips;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not list rips", e);
        }
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not close rip database", e);
        }
    }

    private static byte[] pack(List<byte[]> hashes) {
        byte[] packed = new byte[hashes.size() * HASH_LENGTH];
        for (int i = 0; i < hashes.size(); i++) {
            byte[] hash = hashes.get(i);
            if (hash.length != HASH_LENGTH) {
                throw new IllegalArgumentException("Chunk hash " + i + " must be " + HASH_LENGTH + " bytes");
            }
            System.arraycopy(hash, 0, packed, i * HASH_LENGTH, HASH_LENGTH);
        }
        return packed;
    }

    private static List<byte[]> unpack(byte[] packed) {
        if (packed.length % HASH_LENGTH != 0) {
            throw new IllegalStateException("chunk_hashes length is not a multiple of " + HASH_LENGTH);
        }
        int count = packed.length / HASH_LENGTH;
        List<byte[]> hashes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] hash = new byte[HASH_LENGTH];
            System.arraycopy(packed, i * HASH_LENGTH, hash, 0, HASH_LENGTH);
            hashes.add(hash);
        }
        return hashes;
    }
}
