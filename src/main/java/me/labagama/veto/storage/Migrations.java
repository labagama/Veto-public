package me.labagama.veto.storage;

import me.labagama.veto.config.ConfigLoader.Preset;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

final class Migrations {
    private static final int CURRENT_VERSION = 3;

    private Migrations() {}

    static void apply(Connection connection) throws SQLException {
        apply(connection, List.of());
    }

    static void apply(Connection connection, List<Preset> legacy) throws SQLException {
        SQLiteRepository.transact(connection, db -> {
            execute(db, """
                    CREATE TABLE IF NOT EXISTS schema_version (
                        singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                        version INTEGER NOT NULL
                    )
                    """);
            int version;
            try (var query = db.prepareStatement("SELECT version FROM schema_version WHERE singleton = 1");
                 var rows = query.executeQuery()) {
                version = rows.next() ? rows.getInt("version") : 0;
            }
            if (version > CURRENT_VERSION) {
                throw new SQLException("Unsupported Veto database schema version " + version);
            }
            if (version == 0) {
                migrateToVersionOne(db);
            }
            if (version < 2) {
                execute(db, """
                        CREATE TABLE presets (
                            name TEXT PRIMARY KEY NOT NULL COLLATE NOCASE,
                            action TEXT NOT NULL,
                            reason TEXT NOT NULL,
                            duration TEXT,
                            silent INTEGER NOT NULL CHECK (silent IN (0, 1)),
                            revision TEXT NOT NULL
                        )
                        """);
            }
            if (version < 3) {
                execute(db, "ALTER TABLE presets ADD COLUMN color TEXT NOT NULL DEFAULT 'white'");
                execute(db, "ALTER TABLE presets ADD COLUMN label TEXT");
                try (var insert = db.prepareStatement("""
                        INSERT INTO presets(name, action, reason, duration, silent, revision, color, label)
                        VALUES (?, ?, ?, ?, 0, ?, ?, ?) ON CONFLICT(name) DO NOTHING
                        """)) {
                    for (var preset : legacy) {
                        var label = MiniMessage.miniMessage().deserialize(preset.label()).compact();
                        insert.setString(1, preset.id());
                        insert.setString(2, preset.action().name());
                        insert.setString(3, preset.reason());
                        insert.setString(4, preset.duration());
                        insert.setString(5, UUID.randomUUID().toString());
                        insert.setString(6, label.color() == null ? "white" : label.color().asHexString());
                        insert.setString(7, PlainTextComponentSerializer.plainText().serialize(label));
                        insert.executeUpdate();
                    }
                }
                execute(db, """
                        INSERT INTO presets(name, action, reason, duration, silent, revision, color, label)
                        VALUES ('spam', 'TEMPMUTE', 'Spam', '10m', 0, 'initial-spam', 'yellow', 'Spam')
                        ON CONFLICT(name) DO NOTHING
                        """);
                try (var update = db.prepareStatement("""
                        INSERT INTO schema_version (singleton, version) VALUES (1, ?)
                        ON CONFLICT(singleton) DO UPDATE SET version = excluded.version
                        """)) {
                    update.setInt(1, CURRENT_VERSION);
                    update.executeUpdate();
                }
            }
            return null;
        });
    }

    private static void migrateToVersionOne(Connection db) throws SQLException {
        execute(db, """
                CREATE TABLE players (
                    uuid TEXT PRIMARY KEY NOT NULL,
                    last_name TEXT NOT NULL COLLATE NOCASE,
                    last_seen_at INTEGER NOT NULL
                )
                """);
        execute(db, """
                CREATE TABLE punishments (
                    id INTEGER PRIMARY KEY,
                    type TEXT NOT NULL,
                    target_uuid TEXT,
                    target_name TEXT,
                    target_ip TEXT,
                    actor TEXT NOT NULL,
                    reason TEXT NOT NULL,
                    silent INTEGER NOT NULL CHECK (silent IN (0, 1)),
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER,
                    revoked_at INTEGER,
                    revoked_by TEXT,
                    acknowledged_at INTEGER,
                    CHECK (target_uuid IS NOT NULL OR (type = 'IP_BAN' AND target_ip IS NOT NULL))
                )
                """);
        execute(db, "CREATE INDEX players_name ON players (last_name)");
        execute(db, """
                CREATE INDEX punishments_active_uuid ON punishments (target_uuid, type, expires_at)
                WHERE revoked_at IS NULL
                """);
        execute(db, """
                CREATE INDEX punishments_active_ip ON punishments (target_ip, type, expires_at)
                WHERE revoked_at IS NULL AND target_ip IS NOT NULL
                """);
        execute(db, "CREATE INDEX punishments_history ON punishments (target_uuid, created_at DESC, id DESC)");
        execute(db, """
                CREATE INDEX punishments_pending ON punishments (target_uuid, created_at, id)
                WHERE type = 'WARNING' AND acknowledged_at IS NULL AND revoked_at IS NULL
                """);
    }

    private static void execute(Connection db, String sql) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            statement.executeUpdate();
        }
    }
}
