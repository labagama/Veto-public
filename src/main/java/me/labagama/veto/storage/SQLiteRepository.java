package me.labagama.veto.storage;

import me.labagama.veto.config.ConfigLoader.Preset;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

public final class SQLiteRepository {
    public static final String CONSOLE = "CONSOLE";
    private static final int MAX_MENU_PAGE_SIZE = 100;
    private static final String ACTIVE_UUID = """
            SELECT * FROM punishments WHERE target_uuid = ? AND type = ? AND revoked_at IS NULL
                AND (expires_at IS NULL OR expires_at > ?)
            ORDER BY created_at DESC, id DESC LIMIT 1
            """;
    private static final String ACTIVE_IP = """
            SELECT * FROM punishments WHERE target_ip = ? AND type = ? AND revoked_at IS NULL
                AND (expires_at IS NULL OR expires_at > ?)
            ORDER BY created_at DESC, id DESC LIMIT 1
            """;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "Veto-SQLite"));
    private final CompletableFuture<Void> ready = new CompletableFuture<>();

    // Only the worker accesses the connection. Submission and shutdown share the monitor.
    private Connection connection;
    private long directoryRevision;
    private CompletableFuture<Void> closing;

    private volatile int historyMaxPageSize = 100;

    public void setHistoryMaxPageSize(int size) {
        if (size < 1) throw new IllegalArgumentException("Page size must be positive");
        historyMaxPageSize = size;
    }

    public SQLiteRepository(Path file) {
        this(file, List.of());
    }

    public SQLiteRepository(Path file, List<Preset> legacy) {
        this("jdbc:sqlite:" + file.toAbsolutePath(), legacy);
    }

    SQLiteRepository(String url) {
        this(url, List.of());
    }

    private SQLiteRepository(String url, List<Preset> legacy) {
        worker.execute(() -> {
            try {
                Class.forName("org.sqlite.JDBC");
                Connection opened = DriverManager.getConnection(url);
                try {
                    Migrations.apply(opened, legacy);
                } catch (Exception failure) {
                    try {
                        opened.close();
                    } catch (SQLException closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                    throw failure;
                }
                connection = opened;
                ready.complete(null);
            } catch (Exception | LinkageError failure) {
                ready.completeExceptionally(failure);
            }
        });
    }

    public CompletableFuture<Void> ready() {
        return ready.copy();
    }

    public synchronized CompletableFuture<Void> drainAsync() {
        if (closing != null) return closing.copy();
        return CompletableFuture.runAsync(() -> {}, worker);
    }

    public synchronized CompletableFuture<Void> closeAsync() {
        if (closing == null) {
            closing = new CompletableFuture<>();
            worker.execute(() -> {
                try {
                    if (connection != null) {
                        connection.close();
                    }
                    closing.complete(null);
                } catch (SQLException ex) {
                    closing.completeExceptionally(ex);
                }
            });
            worker.shutdown();
        }
        return closing.copy();
    }

    public CompletableFuture<DatabaseStats> databaseStats(long now) {
        return submit(db -> {
            try (var statement = db.prepareStatement("""
                    SELECT (SELECT version FROM schema_version WHERE singleton = 1),
                           (SELECT COUNT(*) FROM players), COUNT(*),
                           COUNT(*) FILTER (WHERE type = 'BAN' AND revoked_at IS NULL
                               AND (expires_at IS NULL OR expires_at > ?1)),
                           COUNT(*) FILTER (WHERE type = 'IP_BAN' AND revoked_at IS NULL
                               AND (expires_at IS NULL OR expires_at > ?1)),
                           COUNT(*) FILTER (WHERE type = 'MUTE' AND revoked_at IS NULL
                               AND (expires_at IS NULL OR expires_at > ?1)),
                           COUNT(*) FILTER (WHERE type = 'WARNING' AND revoked_at IS NULL
                               AND acknowledged_at IS NULL AND (expires_at IS NULL OR expires_at > ?1))
                    FROM punishments
                    """)) {
                statement.setLong(1, now);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Database statistics unavailable");
                    return new DatabaseStats(rows.getInt(1), rows.getLong(2), rows.getLong(3),
                            rows.getLong(4), rows.getLong(5), rows.getLong(6), rows.getLong(7));
                }
            }
        });
    }

    public CompletableFuture<CleanupPreview> previewCleanup(DirectoryCleanup cleanup) {
        return submit(db -> {
            String nameColumn = cleanup.uuid() == null ? "NULL" : "MIN(last_name)";
            try (var statement = db.prepareStatement(
                    "SELECT COUNT(*), " + nameColumn + ", (SELECT COUNT(*) FROM punishments) FROM players"
                            + cleanup.where())) {
                cleanup.bind(statement);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Directory preview unavailable");
                    return new CleanupPreview(cleanup, directoryRevision, rows.getLong(1),
                            rows.getString(2), rows.getLong(3));
                }
            }
        });
    }

    public CompletableFuture<OptionalLong> confirmCleanup(CleanupPreview preview, BooleanSupplier valid) {
        return submit(db -> {
            var removed = transact(db, connection -> {
                if (preview.count() == 0 || directoryRevision != preview.revision() || !valid.getAsBoolean()) {
                    return OptionalLong.empty();
                }
                var cleanup = preview.cleanup();
                try (var statement = connection.prepareStatement("DELETE FROM players" + cleanup.where())) {
                    cleanup.bind(statement);
                    long count = statement.executeLargeUpdate();
                    if (count != preview.count()) {
                        throw new SQLException("Directory deletion count differed from its preview");
                    }
                    return OptionalLong.of(count);
                }
            });
            if (removed.isPresent()) directoryRevision++;
            return removed;
        });
    }

    public CompletableFuture<Integer> quickCheck() {
        return submit(db -> {
            try (var statement = db.prepareStatement("PRAGMA quick_check"); var rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("Database check returned no result");
                int issues = 0;
                do {
                    if (!"ok".equals(rows.getString(1))) issues++;
                } while (rows.next());
                return issues;
            }
        });
    }

    public CompletableFuture<Void> rememberPlayer(KnownPlayer player) {
        return submit(db -> {
            if (upsertPlayer(db, player)) directoryRevision++;
            return null;
        });
    }

    private static boolean upsertPlayer(Connection db, KnownPlayer player) throws SQLException {
        try (var statement = db.prepareStatement("""
                INSERT INTO players (uuid, last_name, last_seen_at) VALUES (?, ?, ?)
                ON CONFLICT(uuid) DO UPDATE SET
                    last_name = excluded.last_name, last_seen_at = excluded.last_seen_at
                WHERE excluded.last_seen_at >= players.last_seen_at
                    AND (excluded.last_seen_at != players.last_seen_at
                        OR excluded.last_name != players.last_name COLLATE BINARY)
                """)) {
            statement.setString(1, player.uuid().toString());
            statement.setString(2, player.name());
            statement.setLong(3, player.lastSeenAt());
            return statement.executeUpdate() > 0;
        }
    }

    public CompletableFuture<Optional<String>> findPlayerName(String uuid) {
        return submit(db -> {
            try (var statement = db.prepareStatement("SELECT last_name FROM players WHERE uuid = ?")) {
                statement.setString(1, uuid);
                try (var rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(rows.getString("last_name")) : Optional.empty();
                }
            }
        });
    }

    public CompletableFuture<List<String>> allPlayerNames(String prefix) {
        return submit(db -> {
            try (var statement = db.prepareStatement("""
                    SELECT last_name FROM players
                    WHERE substr(last_name, 1, length(?)) = ? COLLATE NOCASE
                    GROUP BY last_name ORDER BY MAX(last_seen_at) DESC, last_name LIMIT 100
                    """)) {
                statement.setString(1, prefix);
                statement.setString(2, prefix);
                try (var rows = statement.executeQuery()) {
                    var names = new ArrayList<String>();
                    while (rows.next()) names.add(rows.getString(1));
                    return List.copyOf(names);
                }
            }
        });
    }

    public CompletableFuture<List<String>> revocablePlayerNames(String prefix, Type type, long now) {
        if (type != Type.BAN && type != Type.MUTE && type != Type.WARNING) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Expected a UUID ban, mute or warning"));
        }
        if (prefix.isEmpty()) return CompletableFuture.completedFuture(List.of());
        return submit(db -> {
            try (var statement = db.prepareStatement("""
                    WITH restricted_names AS (
                        SELECT COALESCE(p.last_name, b.target_name) AS name, b.target_uuid AS uuid, p.uuid AS known_uuid
                        FROM punishments b LEFT JOIN players p ON p.uuid = b.target_uuid
                        WHERE b.type = ? AND b.revoked_at IS NULL
                            AND (b.expires_at IS NULL OR b.expires_at > ?)
                    )
                    SELECT b.name FROM restricted_names b
                    WHERE substr(b.name, 1, length(?)) = ? COLLATE NOCASE
                    GROUP BY b.name COLLATE NOCASE
                    HAVING COUNT(DISTINCT b.uuid) = 1 AND COUNT(b.known_uuid) > 0
                        AND NOT EXISTS (SELECT 1 FROM players p WHERE p.last_name = b.name AND p.uuid != b.uuid)
                    ORDER BY b.name COLLATE NOCASE LIMIT 100
                    """)) {
                statement.setString(1, type.name());
                statement.setLong(2, now);
                statement.setString(3, prefix);
                statement.setString(4, prefix);
                try (var rows = statement.executeQuery()) {
                    var names = new ArrayList<String>();
                    while (rows.next()) names.add(rows.getString(1));
                    return List.copyOf(names);
                }
            }
        });
    }

    public CompletableFuture<List<KnownPlayer>> findRevocationTargets(String name, Type type, long now) {
        if (type != Type.BAN && type != Type.MUTE && type != Type.WARNING) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Expected a UUID ban, mute or warning"));
        }
        return submit(db -> restrictionTargets(db, name, type, now));
    }

    // Directory cleanup preserves punishments. Issuing and lifting bans must agree on those identities.
    private static List<KnownPlayer> restrictionTargets(Connection db, String name, Type type, long now)
            throws SQLException {
        try (var statement = db.prepareStatement("""
                SELECT uuid, last_name, last_seen_at FROM players WHERE last_name = ?1
                UNION ALL
                SELECT b.target_uuid, MIN(b.target_name), MAX(b.created_at)
                FROM punishments b
                WHERE b.type = ?2 AND b.revoked_at IS NULL
                    AND (b.expires_at IS NULL OR b.expires_at > ?3)
                    AND b.target_name = ?1 COLLATE NOCASE
                    AND NOT EXISTS (SELECT 1 FROM players p WHERE p.uuid = b.target_uuid)
                GROUP BY b.target_uuid
                """)) {
            statement.setString(1, name);
            statement.setString(2, type.name());
            statement.setLong(3, now);
            return readKnownPlayers(statement);
        }
    }

    public CompletableFuture<List<KnownPlayer>> findPlayersByName(String name) {
        return submit(db -> findPlayersByName(db, name));
    }

    private static List<KnownPlayer> findPlayersByName(Connection db, String name) throws SQLException {
        try (var statement = db.prepareStatement("""
                SELECT uuid, last_name, last_seen_at FROM players
                WHERE last_name = ? ORDER BY last_seen_at DESC, uuid
                """)) {
            statement.setString(1, name);
            return readKnownPlayers(statement);
        }
    }

    // A provisional key occupies the UUID column until a login supplies the real UUID.
    private static UUID pendingBanUuid(String name) {
        return UUID.nameUUIDFromBytes(("Veto:PendingBan:" + name.toLowerCase(Locale.ROOT))
                .getBytes(StandardCharsets.UTF_8));
    }

    private static List<KnownPlayer> readKnownPlayers(PreparedStatement statement) throws SQLException {
        try (var rows = statement.executeQuery()) {
            var players = new ArrayList<KnownPlayer>();
            while (rows.next()) {
                players.add(new KnownPlayer(UUID.fromString(rows.getString(1)), rows.getString(2), rows.getLong(3)));
            }
            return List.copyOf(players);
        }
    }

    public CompletableFuture<Long> insert(PunishmentDraft draft) {
        return submit(db -> insert(db, draft));
    }

    public CompletableFuture<Optional<Punishment>> insertIfUnrestricted(PunishmentDraft draft) {
        return submit(db -> transact(db, connection -> insertIfUnrestricted(connection, draft)));
    }

    public CompletableFuture<Optional<Punishment>> insertBanByName(PunishmentDraft draft, UUID connectingUuid) {
        return submit(db -> transact(db, connection -> {
            String name = draft.targetName();
            var players = restrictionTargets(connection, name, Type.BAN, draft.createdAt());
            boolean conflictingLogin = connectingUuid != null && !players.isEmpty()
                    && !connectingUuid.equals(players.getFirst().uuid());
            if (players.size() > 1 || conflictingLogin) {
                throw new BanTargetException(name, true);
            }

            boolean newPlayer = players.isEmpty();
            KnownPlayer player = newPlayer
                    ? new KnownPlayer(connectingUuid == null ? pendingBanUuid(name) : connectingUuid, name, draft.createdAt())
                    : players.getFirst();
            var ban = new PunishmentDraft(Type.BAN, player.uuid(), player.name(), null, draft.actor(),
                    draft.reason(), draft.silent(), draft.createdAt(), draft.expiresAt());
            var inserted = insertIfUnrestricted(connection, ban);
            if (newPlayer && inserted.isPresent() && upsertPlayer(connection, player)) directoryRevision++;
            return inserted;
        }));
    }

    private static Optional<Punishment> insertIfUnrestricted(Connection db, PunishmentDraft draft)
            throws SQLException {
        Type type = draft.type();
        if ((type == Type.BAN || type == Type.IP_BAN || type == Type.MUTE)
                && findActive(db, draft.targetUuid(), draft.targetIp(), type, draft.createdAt()).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(new Punishment(insert(db, draft), draft, null, null, null));
    }

    private static long insert(Connection db, PunishmentDraft draft) throws SQLException {
        try (var statement = db.prepareStatement("""
                INSERT INTO punishments
                    (type, target_uuid, target_name, target_ip, actor, reason, silent, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """)) {
            statement.setString(1, draft.type().name());
            statement.setString(2, draft.targetUuid() == null ? null : draft.targetUuid().toString());
            statement.setString(3, draft.targetName());
            statement.setString(4, draft.targetIp());
            statement.setString(5, draft.actor());
            statement.setString(6, draft.reason());
            statement.setBoolean(7, draft.silent());
            statement.setLong(8, draft.createdAt());
            statement.setObject(9, draft.expiresAt());
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("No ID returned for the inserted punishment");
                }
                return rows.getLong("id");
            }
        }
    }

    public CompletableFuture<Optional<Punishment>> findById(long id) {
        return list("SELECT * FROM punishments WHERE id = ?", statement -> statement.setLong(1, id))
                .thenApply(rows -> rows.stream().findFirst());
    }

    public CompletableFuture<Optional<Punishment>> findActiveByUuid(UUID uuid, Type type, long now) {
        if (type != Type.BAN && type != Type.MUTE) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Expected a UUID ban or mute"));
        }
        return submit(db -> findActive(db, uuid, null, type, now));
    }

    public CompletableFuture<Optional<Punishment>> findActiveIpBan(String normalizedIp, long now) {
        return submit(db -> findActive(db, null, normalizedIp, Type.IP_BAN, now));
    }

    public CompletableFuture<LoginRestrictions> loginRestrictions(UUID uuid, String ip, long now) {
        return loginRestrictions(uuid, null, ip, now);
    }

    public CompletableFuture<LoginRestrictions> loginRestrictions(UUID uuid, String name, String ip, long now) {
        return submit(db -> transact(db, connection -> {
            var ban = findActive(connection, uuid, null, Type.BAN, now);
            // Keep a pending ban separate while a prior UUID ban is still active.
            if (name != null && ban.isEmpty() && bindPendingBan(connection, new KnownPlayer(uuid, name, now))) {
                ban = findActive(connection, uuid, null, Type.BAN, now);
            }
            return new LoginRestrictions(ban.orElse(null),
                    findActive(connection, null, ip, Type.IP_BAN, now).orElse(null),
                    findActive(connection, uuid, null, Type.MUTE, now).orElse(null));
        }));
    }

    private boolean bindPendingBan(Connection db, KnownPlayer player) throws SQLException {
        String pending = pendingBanUuid(player.name()).toString();
        try (var update = db.prepareStatement("""
                UPDATE punishments SET target_uuid = ? WHERE target_uuid = ? AND type = 'BAN'
                """)) {
            update.setString(1, player.uuid().toString());
            update.setString(2, pending);
            if (update.executeUpdate() == 0) return false;
        }
        try (var delete = db.prepareStatement("DELETE FROM players WHERE uuid = ?")) {
            delete.setString(1, pending);
            delete.executeUpdate();
        }
        upsertPlayer(db, player);
        directoryRevision++;
        return true;
    }

    public CompletableFuture<Optional<Punishment>> revokeActive(UUID uuid, String ip, Type type, long now, String actor) {
        return revokeActive(uuid, ip, type, now, actor, null);
    }

    public CompletableFuture<Optional<Punishment>> revokeActive(UUID uuid, String ip, Type type, long now,
                                                                  String actor, Long expectedId) {
        return submit(db -> transact(db, connection -> {
            var active = type == Type.WARNING && expectedId != null
                    ? findWarning(connection, uuid, expectedId, now)
                    : findActive(connection, uuid, ip, type, now);
            if (active.isEmpty() || expectedId != null && active.get().id() != expectedId) {
                return Optional.empty();
            }
            var punishment = active.orElseThrow();
            if (!revoke(connection, punishment.id(), now, actor)) {
                throw new SQLException("The active punishment could not be revoked");
            }
            return Optional.of(new Punishment(punishment.id(), punishment.details(), now, actor, punishment.acknowledgedAt()));
        }));
    }

    private static Optional<Punishment> findWarning(Connection db, UUID uuid, long id, long now) throws SQLException {
        try (var statement = db.prepareStatement("""
                SELECT * FROM punishments WHERE id = ? AND target_uuid = ?
                    AND type = 'WARNING' AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > ?)
                """)) {
            statement.setLong(1, id);
            statement.setString(2, uuid.toString());
            statement.setLong(3, now);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    private static Optional<Punishment> findActive(Connection db, UUID uuid, String ip, Type type, long now)
            throws SQLException {
        boolean byIp = type == Type.IP_BAN;
        String sql = byIp ? ACTIVE_IP : ACTIVE_UUID;
        try (var statement = db.prepareStatement(sql)) {
            statement.setString(1, byIp ? ip : uuid.toString());
            statement.setString(2, type.name());
            statement.setLong(3, now);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    public CompletableFuture<List<Punishment>> history(UUID uuid, int page, int pageSize) {
        if (page < 1 || pageSize < 1) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Page and page size must be positive"));
        }
        int size = Math.min(pageSize, historyMaxPageSize);
        return historyRows(uuid, size, (page - 1L) * size);
    }

    public enum Filter {
        ALL(null), BANS(Type.BAN), IPBANS(Type.IP_BAN), MUTES(Type.MUTE), WARNINGS(Type.WARNING);
        final Type type;
        Filter(Type type) { this.type = type; }
    }

    private static final String ACTIVE_FILTER = """
            p.revoked_at IS NULL AND (?1 IS NULL OR p.type = ?1)
            AND (p.expires_at IS NULL OR p.expires_at > ?2)
            AND (p.type IN ('BAN','IP_BAN','MUTE')
                OR (p.type = 'WARNING' AND p.acknowledged_at IS NULL))
            """;

    public record Summary(List<Punishment> restrictions, int warnings, int acknowledged) {}

    public CompletableFuture<Summary> summary(UUID uuid, long now) {
        return submit(db -> {
            var restrictions = new ArrayList<Punishment>();
            try (var query = db.prepareStatement("""
                    SELECT * FROM punishments WHERE target_uuid = ? AND revoked_at IS NULL
                    AND type IN ('BAN','IP_BAN','MUTE') AND (expires_at IS NULL OR expires_at > ?)
                    ORDER BY created_at DESC, id DESC
                    """)) {
                query.setString(1, uuid.toString());
                query.setLong(2, now);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) restrictions.add(read(rows));
                }
            }
            try (var query = db.prepareStatement("""
                    SELECT count(*), count(acknowledged_at) FROM punishments
                    WHERE target_uuid = ? AND type = 'WARNING' AND revoked_at IS NULL
                        AND (expires_at IS NULL OR expires_at > ?)
                    """)) {
                query.setString(1, uuid.toString());
                query.setLong(2, now);
                try (var rows = query.executeQuery()) {
                    rows.next();
                    return new Summary(List.copyOf(restrictions), rows.getInt(1), rows.getInt(2));
                }
            }
        });
    }

    public record DirectoryEntry(KnownPlayer player, boolean duplicate) {}

    public CompletableFuture<List<DirectoryEntry>> directory(String prefix, int page, int size) {
        if (page < 1 || size < 1 || size > MAX_MENU_PAGE_SIZE) throw new IllegalArgumentException();
        return submit(db -> {
            try (var query = db.prepareStatement("""
                    SELECT uuid, last_name, last_seen_at,
                        EXISTS(SELECT 1 FROM players b WHERE b.last_name = a.last_name COLLATE NOCASE
                            AND b.uuid != a.uuid)
                    FROM players a WHERE substr(last_name, 1, length(?1)) = ?1 COLLATE NOCASE
                    ORDER BY last_name COLLATE NOCASE, uuid LIMIT ?2 OFFSET ?3
                    """)) {
                query.setString(1, prefix);
                query.setInt(2, size + 1);
                query.setLong(3, (page - 1L) * size);
                var result = new ArrayList<DirectoryEntry>();
                try (var rows = query.executeQuery()) {
                    while (rows.next()) result.add(new DirectoryEntry(new KnownPlayer(
                            UUID.fromString(rows.getString(1)), rows.getString(2), rows.getLong(3)), rows.getBoolean(4)));
                }
                return List.copyOf(result);
            }
        });
    }

    public CompletableFuture<Integer> activePages(Filter filter, long now, int size) {
        return submit(db -> {
            try (var query = db.prepareStatement("SELECT count(*) FROM punishments p WHERE " + ACTIVE_FILTER)) {
                bindFilter(query, filter, now);
                try (var rows = query.executeQuery()) {
                    rows.next();
                    return Math.max(1, Math.ceilDiv(rows.getInt(1), size));
                }
            }
        });
    }

    private static void bindFilter(PreparedStatement query, Filter filter, long now) throws SQLException {
        query.setString(1, filter.type == null ? null : filter.type.name());
        query.setLong(2, now);
    }

    public CompletableFuture<HistoryPage> activePage(Filter filter, long now, int page, int size) {
        return browse(ACTIVE_FILTER, query -> bindFilter(query, filter, now), page, Math.min(size, MAX_MENU_PAGE_SIZE));
    }

    public CompletableFuture<List<Long>> warningIds(UUID uuid, String prefix) {
        return submit(db -> {
            try (var statement = db.prepareStatement("""
                    SELECT id FROM punishments WHERE target_uuid = ?1 AND type = 'WARNING' AND revoked_at IS NULL
                        AND (expires_at IS NULL OR expires_at > ?3)
                        AND (instr(printf('#%04d', id), ?2) = 1 OR instr(CAST(id AS TEXT), ?2) = 1)
                    ORDER BY created_at DESC, id DESC LIMIT 100
                    """)) {
                statement.setString(1, uuid.toString());
                statement.setString(2, prefix);
                statement.setLong(3, System.currentTimeMillis());
                try (var rows = statement.executeQuery()) {
                    var ids = new ArrayList<Long>();
                    while (rows.next()) ids.add(rows.getLong(1));
                    return List.copyOf(ids);
                }
            }
        });
    }

    public CompletableFuture<HistoryPage> warningPage(UUID uuid, int page, int size) {
        return browse("p.target_uuid = ?1 AND p.type = 'WARNING' AND p.revoked_at IS NULL "
                + "AND (p.expires_at IS NULL OR p.expires_at > ?2)", query -> {
            query.setString(1, uuid.toString());
            query.setLong(2, System.currentTimeMillis());
        }, page, Math.min(size, MAX_MENU_PAGE_SIZE));
    }

    public CompletableFuture<HistoryPage> historyPage(UUID uuid, int page, int pageSize) {
        return browse("p.target_uuid = ?1", query -> query.setString(1, uuid.toString()), page,
                Math.min(pageSize, historyMaxPageSize));
    }

    private CompletableFuture<HistoryPage> browse(String condition, Bind bind, int page, int size) {
        if (page < 1 || size < 1) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Page and page size must be positive"));
        }
        return submit(db -> {
            try (var statement = db.prepareStatement("""
                    SELECT p.*, issuer.last_name AS issuer_name, revoker.last_name AS revoker_name
                    FROM punishments p
                    LEFT JOIN players issuer ON issuer.uuid = p.actor
                    LEFT JOIN players revoker ON revoker.uuid = p.revoked_by
                    WHERE %s
                    ORDER BY p.created_at DESC, p.id DESC LIMIT ?3 OFFSET ?4
                    """.formatted(condition))) {
                bind.apply(statement);
                statement.setLong(3, size + 1L);
                statement.setLong(4, (page - 1L) * size);
                try (var rows = statement.executeQuery()) {
                    var entries = new ArrayList<Punishment>();
                    var actorNames = new HashMap<String, String>();
                    while (entries.size() < size && rows.next()) {
                        var entry = read(rows);
                        entries.add(entry);
                        String issuer = rows.getString("issuer_name");
                        if (issuer != null) {
                            actorNames.put(entry.details().actor(), issuer);
                        }
                        String revoker = rows.getString("revoker_name");
                        if (revoker != null) {
                            actorNames.put(entry.revokedBy(), revoker);
                        }
                    }
                    boolean hasNext = entries.size() == size && page < Integer.MAX_VALUE && rows.next();
                    return new HistoryPage(List.copyOf(entries), hasNext, Map.copyOf(actorNames));
                }
            }
        });
    }

    public CompletableFuture<Integer> historyPageCount(UUID uuid, int pageSize) {
        int size = Math.min(pageSize, historyMaxPageSize);
        if (size < 1) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Page size must be positive"));
        }
        return submit(db -> {
            try (var statement = db.prepareStatement("SELECT COUNT(*) FROM punishments WHERE target_uuid = ?")) {
                statement.setString(1, uuid.toString());
                try (var rows = statement.executeQuery()) {
                    long count = rows.next() ? rows.getLong(1) : 0;
                    return (int) Math.min(Integer.MAX_VALUE, count == 0 ? 1 : (count - 1) / size + 1);
                }
            }
        });
    }

    private CompletableFuture<List<Punishment>> historyRows(UUID uuid, int limit, long offset) {
        return list("""
                SELECT * FROM punishments WHERE target_uuid = ?
                ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
                """, statement -> {
            statement.setString(1, uuid.toString());
            statement.setInt(2, limit);
            statement.setLong(3, offset);
        });
    }

    public CompletableFuture<Optional<Punishment>> nextPendingWarning(UUID uuid) {
        return warnings(uuid, true, 1).thenApply(rows -> rows.stream().findFirst());
    }

    public CompletableFuture<List<Punishment>> pendingWarnings(UUID uuid) {
        return warnings(uuid, true, -1);
    }

    public CompletableFuture<List<Punishment>> activeWarnings(UUID uuid) {
        return warnings(uuid, false, -1);
    }

    private CompletableFuture<List<Punishment>> warnings(UUID uuid, boolean pendingOnly, int limit) {
        return list("""
                SELECT * FROM punishments WHERE target_uuid = ? AND type = 'WARNING'
                    AND (? = 0 OR acknowledged_at IS NULL) AND revoked_at IS NULL
                    AND (expires_at IS NULL OR expires_at > ?)
                ORDER BY created_at, id LIMIT ?
                """, statement -> {
            statement.setString(1, uuid.toString());
            statement.setBoolean(2, pendingOnly);
            statement.setLong(3, System.currentTimeMillis());
            statement.setInt(4, limit);
        });
    }

    public CompletableFuture<Boolean> revoke(long id, long at, String actor) {
        Objects.requireNonNull(actor, "actor");
        return submit(db -> revoke(db, id, at, actor));
    }

    private static boolean revoke(Connection db, long id, long at, String actor) throws SQLException {
        try (var statement = db.prepareStatement("""
                UPDATE punishments SET revoked_at = ?, revoked_by = ? WHERE id = ? AND revoked_at IS NULL
                """)) {
            statement.setLong(1, at);
            statement.setString(2, actor);
            statement.setLong(3, id);
            return statement.executeUpdate() == 1;
        }
    }

    public CompletableFuture<Boolean> acknowledgeWarning(UUID uuid, long id, long at) {
        return update("""
                UPDATE punishments SET acknowledged_at = ? WHERE id = ? AND target_uuid = ?
                    AND type = 'WARNING' AND acknowledged_at IS NULL AND revoked_at IS NULL
                    AND (expires_at IS NULL OR expires_at > ?1)
                """, statement -> {
            statement.setLong(1, at);
            statement.setLong(2, id);
            statement.setString(3, uuid.toString());
        });
    }

    private CompletableFuture<Boolean> update(String sql, Bind bind) {
        return submit(db -> {
            try (var statement = db.prepareStatement(sql)) {
                bind.apply(statement);
                return statement.executeUpdate() == 1;
            }
        });
    }

    private CompletableFuture<List<Punishment>> list(String sql, Bind bind) {
        return submit(db -> {
            try (var statement = db.prepareStatement(sql)) {
                bind.apply(statement);
                try (var rows = statement.executeQuery()) {
                    var results = new ArrayList<Punishment>();
                    while (rows.next()) {
                        results.add(read(rows));
                    }
                    return List.copyOf(results);
                }
            }
        });
    }

    private static Punishment read(ResultSet row) throws SQLException {
        String uuid = row.getString("target_uuid");
        var draft = new PunishmentDraft(Type.valueOf(row.getString("type")),
                uuid == null ? null : UUID.fromString(uuid), row.getString("target_name"),
                row.getString("target_ip"), row.getString("actor"), row.getString("reason"),
                row.getBoolean("silent"), row.getLong("created_at"), nullableLong(row, "expires_at"));
        return new Punishment(row.getLong("id"), draft, nullableLong(row, "revoked_at"),
                row.getString("revoked_by"), nullableLong(row, "acknowledged_at"));
    }

    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    synchronized <T> CompletableFuture<T> submit(SqlTask<T> task) {
        if (closing != null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Veto storage is closed"));
        }
        var result = new CompletableFuture<T>();
        worker.execute(() -> {
            try {
                // Initialization was queued before all repository operations.
                ready.join();
                result.complete(task.run(connection));
            } catch (Exception ex) {
                result.completeExceptionally(ex);
            }
        });
        return result;
    }

    static <T> T transact(Connection db, SqlTask<T> task) throws SQLException {
        db.setAutoCommit(false);
        try {
            T result = task.run(db);
            db.commit();
            return result;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                db.rollback();
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
                // Closing discards a transaction whose state can no longer be trusted.
                try {
                    db.close();
                } catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw failure;
        } finally {
            if (!db.isClosed()) {
                db.setAutoCommit(true);
            }
        }
    }

    @FunctionalInterface
    interface SqlTask<T> {
        T run(Connection db) throws SQLException;
    }

    @FunctionalInterface
    private interface Bind {
        void apply(PreparedStatement statement) throws SQLException;
    }

    public record DatabaseStats(int schemaVersion, long players, long punishments,
                                long bans, long ipBans, long mutes, long pendingWarnings) {}

    public record DirectoryCleanup(UUID uuid, Long cutoff) {
        public DirectoryCleanup {
            if (uuid != null && cutoff != null) {
                throw new IllegalArgumentException("A cleanup accepts one directory filter");
            }
        }

        private String where() {
            if (uuid != null) return " WHERE uuid = ?";
            if (cutoff != null) return " WHERE last_seen_at < ?";
            return "";
        }

        private void bind(PreparedStatement statement) throws SQLException {
            if (uuid != null) statement.setString(1, uuid.toString());
            if (cutoff != null) statement.setLong(1, cutoff);
        }
    }

    public record CleanupPreview(DirectoryCleanup cleanup, long revision, long count,
                                 String matchedName, long punishments) {}

    public enum Type { BAN, IP_BAN, MUTE, WARNING, KICK }

    public record LoginRestrictions(Punishment uuidBan, Punishment ipBan, Punishment mute) {}

    public record KnownPlayer(UUID uuid, String name, long lastSeenAt) {
        public boolean awaitingFirstLogin() {
            return uuid.equals(pendingBanUuid(name));
        }
    }

    public static final class BanTargetException extends RuntimeException {
        private final String playerName;
        private final boolean ambiguous;

        public BanTargetException(String playerName, boolean ambiguous) {
            this.playerName = playerName;
            this.ambiguous = ambiguous;
        }

        public String playerName() {
            return playerName;
        }

        public boolean ambiguous() {
            return ambiguous;
        }
    }

    public record HistoryPage(List<Punishment> entries, boolean hasNext, Map<String, String> actorNames) {
        public HistoryPage(List<Punishment> entries, boolean hasNext) {
            this(entries, hasNext, Map.of());
        }

        public String actorName(String actor) {
            return actorNames.getOrDefault(actor, actor);
        }
    }

    public record PunishmentDraft(Type type, UUID targetUuid, String targetName, String targetIp,
                                  String actor, String reason, boolean silent, long createdAt, Long expiresAt) {}

    public record Punishment(long id, PunishmentDraft details, Long revokedAt, String revokedBy, Long acknowledgedAt) {}
}
