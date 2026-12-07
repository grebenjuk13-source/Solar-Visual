package ua.minesmp.mi6;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Optional;

/**
 * Durable SQLite snapshot store for Mi6's configuration-backed domain state.
 * The Bukkit YAML object remains the in-memory model; each committed snapshot
 * is stored transactionally in SQLite. This is intentionally a small adapter
 * so domain logic can be migrated to normalized repositories in later releases.
 */
public final class SqliteSnapshotStore implements Closeable {
    private final Path databasePath;
    private Connection connection;

    public SqliteSnapshotStore(Path databasePath) {
        this.databasePath = databasePath;
    }

    public void open() throws SQLException, IOException {
        Files.createDirectories(databasePath.toAbsolutePath().getParent());
        connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath.toAbsolutePath());
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA busy_timeout=5000");
            statement.execute("""
                CREATE TABLE IF NOT EXISTS mi6_state (
                    state_id INTEGER PRIMARY KEY CHECK (state_id = 1),
                    payload TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);
            statement.execute("""
                CREATE TABLE IF NOT EXISTS mi6_schema_version (
                    version INTEGER PRIMARY KEY,
                    applied_at TEXT NOT NULL
                )
                """);
            try (PreparedStatement version = connection.prepareStatement(
                    "INSERT OR IGNORE INTO mi6_schema_version(version, applied_at) VALUES (1, ?)")) {
                version.setString(1, Instant.now().toString());
                version.executeUpdate();
            }
        }
    }

    public Optional<String> load() throws SQLException {
        ensureOpen();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT payload FROM mi6_state WHERE state_id = 1");
             ResultSet result = statement.executeQuery()) {
            return result.next() ? Optional.ofNullable(result.getString(1)) : Optional.empty();
        }
    }

    public void save(String payload) throws SQLException {
        ensureOpen();
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO mi6_state(state_id, payload, updated_at)
                VALUES (1, ?, ?)
                ON CONFLICT(state_id) DO UPDATE SET
                    payload = excluded.payload,
                    updated_at = excluded.updated_at
                """)) {
            statement.setString(1, payload);
            statement.setString(2, Instant.now().toString());
            statement.executeUpdate();
            connection.commit();
        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    public void backup(Path destination) throws SQLException, IOException {
        ensureOpen();
        Files.createDirectories(destination.toAbsolutePath().getParent());
        String escaped = destination.toAbsolutePath().toString().replace("'", "''");
        try (Statement statement = connection.createStatement()) {
            statement.execute("VACUUM INTO '" + escaped + "'");
        }
    }

    private void ensureOpen() throws SQLException {
        if (connection == null || connection.isClosed()) {
            throw new SQLException("Mi6 SQLite store is not open");
        }
    }

    @Override
    public void close() throws IOException {
        if (connection == null) return;
        try {
            connection.close();
        } catch (SQLException exception) {
            throw new IOException("Could not close Mi6 SQLite database", exception);
        }
    }
}
