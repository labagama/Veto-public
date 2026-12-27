package me.labagama.veto.service;

import me.labagama.veto.storage.SQLiteRepository;
import me.labagama.veto.storage.SQLiteRepository.BanTargetException;
import me.labagama.veto.storage.SQLiteRepository.KnownPlayer;
import me.labagama.veto.storage.SQLiteRepository.LoginRestrictions;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import me.labagama.veto.storage.SQLiteRepository.PunishmentDraft;
import me.labagama.veto.storage.SQLiteRepository.Type;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class PunishmentService {
    private final SQLiteRepository repository;
    private final Clock clock;
    private final Consumer<Punishment> onApplied;
    private final Consumer<Punishment> onCommitted;
    private final ConcurrentHashMap<SessionKey, Session> sessions = new ConcurrentHashMap<>();
    private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);

    public PunishmentService(SQLiteRepository repository, Clock clock, Consumer<Punishment> onApplied) {
        this(repository, clock, onApplied, ignored -> {});
    }

    public PunishmentService(SQLiteRepository repository, Clock clock, Consumer<Punishment> onApplied,
                             Consumer<Punishment> onCommitted) {
        this.repository = repository;
        this.clock = clock;
        this.onApplied = onApplied;
        this.onCommitted = onCommitted;
    }

    public CompletableFuture<Punishment> apply(Type type, UUID uuid, String name, InetAddress address,
                                                String actor, String reason, boolean silent, Duration duration) {
        String ip = restrictionTarget(type, uuid, address);
        return apply(type, uuid, name, ip, actor, reason, silent, duration, repository::insertIfUnrestricted);
    }

    public CompletableFuture<Punishment> applyBanByName(String name, String actor, String reason, boolean silent,
                                                         Duration duration) {
        return apply(Type.BAN, null, name, null, actor, reason, silent, duration,
                draft -> repository.insertBanByName(draft, connectingUuid(name)));
    }

    private CompletableFuture<Punishment> apply(Type type, UUID uuid, String name, String ip,
            String actor, String reason, boolean silent, Duration duration,
            Function<PunishmentDraft, CompletableFuture<Optional<Punishment>>> insert) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(reason, "reason");
        if (duration != null && (type == Type.KICK || duration.toMillis() <= 0)) {
            throw new IllegalArgumentException("Expected a positive duration for a timed punishment");
        }

        var operation = ordered(() -> {
            long now = clock.millis();
            Long expiry = duration == null ? null : Math.addExact(now, duration.toMillis());
            var draft = new PunishmentDraft(type, uuid, name, ip, actor, reason, silent, now, expiry);
            return insert.apply(draft).thenApply(result -> {
                Punishment punishment = result.orElseThrow(() -> new RuleViolation(Conflict.ALREADY_ACTIVE));
                publish(punishment);
                onApplied.accept(punishment);
                return punishment;
            });
        });
        operation.thenAccept(onCommitted);
        return operation;
    }

    public CompletableFuture<Punishment> revoke(Type type, UUID uuid, InetAddress address, String actor) {
        return revoke(type, uuid, address, actor, null);
    }

    public CompletableFuture<Punishment> revoke(Type type, UUID uuid, InetAddress address, String actor, Long expectedId) {
        if (!isRestriction(type) && type != Type.WARNING) {
            throw new IllegalArgumentException("Expected a ban, mute or warning");
        }
        String ip = restrictionTarget(type, uuid, address);
        Objects.requireNonNull(actor, "actor");
        var operation = ordered(() -> revokeActive(uuid, ip, type, actor, expectedId));
        operation.thenAccept(onCommitted);
        return operation;
    }

    public CompletableFuture<Punishment> revokeBanByName(String name, String actor) {
        var operation = ordered(() -> repository.findRevocationTargets(name, Type.BAN, clock.millis())
                .thenCompose(players -> {
                    if (players.size() != 1) throw new BanTargetException(name, !players.isEmpty());
                    return revokeActive(players.getFirst().uuid(), null, Type.BAN, actor, null);
                }));
        operation.thenAccept(onCommitted);
        return operation;
    }

    private CompletableFuture<Punishment> revokeActive(UUID uuid, String ip, Type type, String actor, Long expectedId) {
        return repository.revokeActive(uuid, ip, type, clock.millis(), actor, expectedId).thenApply(result -> {
            Punishment revoked = result.orElseThrow(() -> new RuleViolation(
                    type == Type.WARNING ? Conflict.MISSING_WARNING : Conflict.MISSING_RESTRICTION));
            publish(revoked);
            return revoked;
        });
    }

    private UUID connectingUuid(String name) {
        // A pre-login snapshot may exist before the player reaches the online directory.
        var candidates = sessions.entrySet().stream()
                .filter(entry -> entry.getValue().restrictions != null && name.equalsIgnoreCase(entry.getValue().name))
                .map(entry -> entry.getKey().uuid())
                .distinct().limit(2).toList();
        if (candidates.size() > 1) throw new BanTargetException(name, true);
        return candidates.isEmpty() ? null : candidates.getFirst();
    }

    LoginDecision checkLogin(SessionKey key, Duration timeout) {
        return checkLogin(key, null, timeout);
    }

    // Assumes a direct connection, where the socket address is also the player's address.
    LoginDecision checkLogin(SessionKey key, String name, Duration timeout) {
        return checkLogin(key, name, key.address().getAddress(), () -> true, timeout);
    }

    // Older Paper versions put the proxy's address in the key, so the player's address is separate.
    public LoginDecision checkLogin(SessionKey key, String name, InetAddress address, BooleanSupplier open,
                                    Duration timeout) {
        var session = new Session(normalizeAddress(address), name, open);
        sessions.put(key, session);
        var loaded = ordered(() -> {
            // The attempt may have already timed out while waiting for an earlier operation.
            if (sessions.get(key) != session) {
                return CompletableFuture.completedFuture(null);
            }
            return repository.loginRestrictions(key.uuid(), name, session.ip, clock.millis()).thenAccept(
                    restrictions -> session.restrictions = restrictions);
        });
        if (!awaitLogin(loaded, timeout)) {
            sessions.remove(key, session);
            return new LoginDecision(true, null);
        }
        Punishment ban = activeBan(key);
        if (ban != null) {
            sessions.remove(key, session);
        }
        return new LoginDecision(false, ban);
    }

    static boolean awaitLogin(CompletableFuture<Void> loaded, Duration timeout) {
        try {
            loaded.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException ex) {
            return false;
        }
    }

    public CompletableFuture<Void> rememberPlayer(UUID uuid, String name) {
        return repository.rememberPlayer(new KnownPlayer(uuid, name, clock.millis()));
    }

    public CompletableFuture<Void> closeAsync() {
        // Offline name lookups enqueue changes when their SQLite callbacks run. Let those
        // callbacks finish, then close storage behind every queued apply and revoke.
        return repository.drainAsync().thenCompose(ignored -> ordered(repository::closeAsync));
    }

    public void disconnect(SessionKey key) {
        sessions.remove(key);
    }

    public void markJoined(SessionKey key) {
        Session session = sessions.get(key);
        if (session != null) session.joined = true;
    }

    // Joined players keep their snapshot until they quit, so queued chat still sees their mute.
    public void removeAbandonedLogins() {
        sessions.values().removeIf(session -> !session.joined && !session.open.getAsBoolean());
    }

    public boolean hasSnapshot(SessionKey key) {
        return snapshot(key) != null;
    }

    public Punishment activeMute(SessionKey key) {
        LoginRestrictions restrictions = snapshot(key);
        return restrictions == null ? null : active(restrictions.mute(), clock.millis());
    }

    // Only the main-thread notification task consumes expiry notices.
    boolean takeMuteExpiry(SessionKey key) {
        Session session = sessions.get(key);
        LoginRestrictions restrictions = session == null ? null : session.restrictions;
        Punishment mute = restrictions == null ? null : restrictions.mute();
        if (mute == null || mute.revokedAt() != null || mute.details().expiresAt() == null
                || clock.millis() < mute.details().expiresAt() || session.notifiedMute == mute) {
            return false;
        }
        session.notifiedMute = mute;
        return true;
    }

    public Punishment activeBan(SessionKey key) {
        LoginRestrictions restrictions = snapshot(key);
        if (restrictions == null) return null;
        long now = clock.millis();
        Punishment ban = active(restrictions.uuidBan(), now);
        return ban != null ? ban : active(restrictions.ipBan(), now);
    }

    static boolean isActive(Punishment punishment, long now) {
        Long expiresAt = punishment.details().expiresAt();
        return isRestriction(punishment.details().type()) && punishment.revokedAt() == null
                && (expiresAt == null || now < expiresAt);
    }

    private static Punishment active(Punishment punishment, long now) {
        return punishment != null && isActive(punishment, now) ? punishment : null;
    }

    private LoginRestrictions snapshot(SessionKey key) {
        Session session = sessions.get(key);
        return session == null ? null : session.restrictions;
    }

    private void publish(Punishment punishment) {
        PunishmentDraft details = punishment.details();
        if (!isRestriction(details.type())) {
            return;
        }
        Punishment current = punishment.revokedAt() == null ? punishment : null;
        sessions.forEach((key, session) -> {
            boolean matches = details.type() == Type.IP_BAN ? session.ip.equals(details.targetIp())
                    : key.uuid().equals(details.targetUuid());
            LoginRestrictions previous = session.restrictions;
            if (matches && previous != null) {
                session.restrictions = switch (details.type()) {
                    case BAN -> new LoginRestrictions(current, previous.ipBan(), previous.mute());
                    case IP_BAN -> new LoginRestrictions(previous.uuidBan(), current, previous.mute());
                    case MUTE -> new LoginRestrictions(previous.uuidBan(), previous.ipBan(), current);
                    default -> throw new IllegalStateException("Expected a restriction");
                };
            }
        });
    }

    // Snapshot loads and publications follow the same order as the corresponding writes.
    private synchronized <T> CompletableFuture<T> ordered(Supplier<CompletableFuture<T>> operation) {
        var result = tail.thenCompose(ignored -> operation.get());
        tail = result.handle((value, failure) -> null);
        return result.copy();
    }

    private static String restrictionTarget(Type type, UUID uuid, InetAddress address) {
        if (type == Type.IP_BAN) {
            return normalizeAddress(Objects.requireNonNull(address, "address"));
        }
        Objects.requireNonNull(uuid, "uuid");
        return null;
    }

    public static String normalizeAddress(InetAddress address) {
        try {
            // Rebuilding from bytes removes IPv6 scope IDs and normalizes mapped IPv4 addresses.
            return InetAddress.getByAddress(address.getAddress()).getHostAddress();
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("Invalid address", ex);
        }
    }

    private static boolean isRestriction(Type type) {
        return type == Type.BAN || type == Type.IP_BAN || type == Type.MUTE;
    }

    private static final class Session {
        private final String ip;
        private final String name;
        private final BooleanSupplier open;
        private volatile LoginRestrictions restrictions;
        private volatile boolean joined;
        private Punishment notifiedMute;

        private Session(String ip, String name, BooleanSupplier open) {
            this.ip = ip;
            this.name = name;
            this.open = open;
        }
    }

    public record SessionKey(UUID uuid, InetSocketAddress address) {}

    public record LoginDecision(boolean storageUnavailable, Punishment ban) {}

    public enum Conflict { ALREADY_ACTIVE, MISSING_RESTRICTION, MISSING_WARNING }

    public static final class RuleViolation extends IllegalStateException {
        private final Conflict conflict;

        private RuleViolation(Conflict conflict) {
            super(conflict.name());
            this.conflict = conflict;
        }

        public Conflict conflict() {
            return conflict;
        }
    }
}
