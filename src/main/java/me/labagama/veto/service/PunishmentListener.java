package me.labagama.veto.service;

import io.papermc.paper.connection.PlayerConnection;
import io.papermc.paper.event.player.AsyncChatEvent;
import me.labagama.veto.config.ConfigLoader;
import me.labagama.veto.config.Messages;
import me.labagama.veto.config.PunishmentId;
import me.labagama.veto.dialog.WarningDialogs;
import me.labagama.veto.dialog.PunishDialog;
import me.labagama.veto.service.PunishmentService.SessionKey;
import me.labagama.veto.storage.SQLiteRepository;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Consumer;
import java.util.logging.Level;

import static org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.ALLOWED;
import static org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.KICK_BANNED;
import static org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.KICK_OTHER;

public final class PunishmentListener implements Listener {
    private static final Duration LOGIN_LIMIT = Duration.ofMinutes(10);

    private final JavaPlugin plugin;
    private final PunishmentService service;
    private MutePolicy mutePolicy;
    private volatile Messages messages;
    private volatile Duration loginTimeout;
    private final WarningDialogs warnings;
    private final PunishDialog dialog;

    public PunishmentListener(JavaPlugin plugin, SQLiteRepository repository, ConfigLoader.Loaded config,
                              Consumer<Punishment> notifyDiscord, PunishDialog dialog) {
        this.plugin = plugin;
        this.messages = config.messages();
        this.loginTimeout = Duration.ofSeconds(config.settings().loginTimeoutSeconds());
        this.mutePolicy = new MutePolicy(config.settings().blockedCommands(), plugin.getServer().getCommandAliases());
        this.service = new PunishmentService(repository, Clock.systemUTC(), this::afterApply, notifyDiscord);
        this.dialog = dialog;
        this.warnings = new WarningDialogs(plugin, messages, repository, dialog);
        plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            service.removeAbandonedLogins();
            notifyExpiredMutes();
        }, 20L, 20L);
    }

    public void updateConfiguration(ConfigLoader.Loaded config) {
        mutePolicy = new MutePolicy(config.settings().blockedCommands(), plugin.getServer().getCommandAliases());
        warnings.updateMessages(config.messages());
        messages = config.messages();
        loginTimeout = Duration.ofSeconds(config.settings().loginTimeoutSeconds());
    }

    private void notifyExpiredMutes() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (service.takeMuteExpiry(sessionKey(player))) {
                player.sendMessage(messages.render("notices.mute-expired", Map.of()));
            }
        }
    }

    public PunishmentService service() {
        return service;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != ALLOWED) {
            return;
        }
        var connection = event.getConnection();
        long started = System.nanoTime();
        var decision = service.checkLogin(loginKey(event), event.getName(), event.getAddress(),
                () -> isOpen(connection, System.nanoTime() - started), loginTimeout);
        if (decision.storageUnavailable()) {
            event.disallow(KICK_OTHER, messages.render("errors.storage-unavailable", Map.of()));
        } else if (decision.ban() != null) {
            event.disallow(KICK_BANNED, notice("notices.banned", decision.ban()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void clearDeniedLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != ALLOWED) {
            service.disconnect(loginKey(event));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        SessionKey key = sessionKey(player);
        if (!service.hasSnapshot(key)) {
            player.kick(messages.render("errors.storage-unavailable", Map.of()));
            return;
        }
        service.markJoined(key);
        Punishment ban = service.activeBan(key);
        if (ban != null) {
            player.kick(notice("notices.banned", ban));
            return;
        }
        service.rememberPlayer(player.getUniqueId(), player.getName()).exceptionally(failure -> {
            plugin.getLogger().log(Level.WARNING, "Could not remember player for moderation lookups", failure);
            return null;
        });
        warnings.onJoin(player);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        service.disconnect(sessionKey(event.getPlayer()));
    }

    static boolean isOpen(PlayerConnection connection, long ageNanos) {
        try {
            return connection.isConnected();
        } catch (NoSuchMethodError unavailable) {
            // shortcut: Paper 1.21.8 and 1.21.9 cannot report this, drop the limit when their support ends.
            return ageNanos < LOGIN_LIMIT.toNanos();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        Punishment mute = service.activeMute(sessionKey(player));
        if (mute != null) {
            event.setCancelled(true);
            onMainThread(() -> sendMuteNotice(player, mute));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        Punishment mute = service.activeMute(sessionKey(player));
        if (mute != null && mutePolicy.blocks(event.getMessage()) && !dialog.warningReply(player, event.getMessage())) {
            event.setCancelled(true);
            sendMuteNotice(player, mute);
        }
    }

    private void sendMuteNotice(Player player, Punishment mute) {
        if (player.isOnline() && service.activeMute(sessionKey(player)) == mute) {
            player.sendMessage(notice("notices.muted", mute));
        }
    }

    private void afterApply(Punishment punishment) {
        if (!plugin.isEnabled()) return;
        var details = punishment.details();
        switch (details.type()) {
            case BAN, IP_BAN -> onMainThread(() -> {
                for (Player player : plugin.getServer().getOnlinePlayers()) {
                    Punishment ban = service.activeBan(sessionKey(player));
                    if (ban != null) {
                        player.kick(notice("notices.banned", ban));
                    }
                }
            });
            case WARNING -> onMainThread(() -> {
                Player player = plugin.getServer().getPlayer(details.targetUuid());
                if (player != null && player.isConnected()) {
                    warnings.showPending(player);
                }
            });
            case KICK -> onMainThread(() -> {
                Player player = plugin.getServer().getPlayer(details.targetUuid());
                if (player != null) {
                    player.kick(notice("notices.kicked", punishment));
                }
            });
            default -> { }
        }
    }

    private void onMainThread(Runnable action) {
        try {
            plugin.getServer().getScheduler().runTask(plugin, action);
        } catch (IllegalPluginAccessException ex) {
            if (plugin.isEnabled()) {
                plugin.getLogger().log(Level.WARNING, "Could not schedule moderation action", ex);
            }
        }
    }

    private Component notice(String key, Punishment punishment) {
        return notice(messages, key, punishment, System.currentTimeMillis());
    }

    public static Component notice(Messages messages, String key, Punishment punishment, long now) {
        var details = punishment.details();
        Component base = messages.render(key, Map.of("reason", details.reason()));
        switch (details.type()) {
            case BAN, IP_BAN, KICK -> base = base.append(Component.newline())
                    .append(messages.render("notices.disconnect-id", Map.of("id", PunishmentId.format(punishment.id()))));
            default -> { }
        }
        String timing = switch (details.type()) {
            case BAN, IP_BAN -> "notices.ban-time";
            case MUTE -> "notices.mute-time";
            case WARNING -> details.expiresAt() == null ? null : "notices.temporary";
            default -> null;
        };
        if (timing == null) return base;

        Long expiry = details.expiresAt();
        if (expiry == null) {
            return base.append(Component.newline()).append(messages.render(timing + "-permanent", Map.of()));
        }
        var values = Map.of(
                "duration", formatTime(expiry - details.createdAt()),
                "remaining", formatTime(expiry - now));
        return base.append(Component.newline()).append(messages.render(timing, values));
    }

    public static String formatTime(long millis) {
        Duration time = Duration.ofSeconds(Math.ceilDiv(Math.max(0L, millis), 1000L));
        var parts = new StringJoiner(" ");
        if (time.toDays() > 0) parts.add(time.toDays() + "d");
        if (time.toHoursPart() > 0) parts.add(time.toHoursPart() + "h");
        if (time.toMinutesPart() > 0) parts.add(time.toMinutesPart() + "m");
        if (time.toSecondsPart() > 0 || time.isZero()) parts.add(time.toSecondsPart() + "s");
        return parts.toString();
    }

    private static SessionKey loginKey(AsyncPlayerPreLoginEvent event) {
        return new SessionKey(event.getUniqueId(), event.getConnection().getClientAddress());
    }

    private static SessionKey sessionKey(Player player) {
        return new SessionKey(player.getUniqueId(), player.getConnection().getClientAddress());
    }
}
