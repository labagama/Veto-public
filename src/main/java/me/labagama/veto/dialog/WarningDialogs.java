package me.labagama.veto.dialog;

import me.labagama.veto.config.Messages;
import me.labagama.veto.service.PunishmentListener;
import me.labagama.veto.storage.SQLiteRepository;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.logging.Level;

public final class WarningDialogs {
    private final PunishDialog dialog;

    private final Plugin plugin;
    private Messages messages;
    private final SQLiteRepository repository;

    public WarningDialogs(Plugin plugin, Messages messages, SQLiteRepository repository, PunishDialog dialog) {
        this.dialog = dialog;
        this.plugin = plugin;
        this.messages = messages;
        this.repository = repository;
    }

    public void updateMessages(Messages messages) {
        this.messages = messages;
    }

    public void onJoin(Player player) {
        showPending(player);
    }

    public void showPending(Player player) {
        var loading = dialog.open(player, true);
        repository.nextPendingWarning(player.getUniqueId()).whenComplete((warning, failure) -> {
            if (failure != null) {
                plugin.getLogger().log(Level.WARNING, "Could not load pending warnings", failure);
            } else if (warning.isPresent()) {
                forPlayer(player, () -> {
                    if (loading.current()) showNext(player, warning.get());
                });
            }
        });
    }

    private void showNext(Player player, Punishment warning) {
        long now = System.currentTimeMillis();
        if (warning.details().expiresAt() != null && warning.details().expiresAt() <= now) {
            showPending(player);
            return;
        }
        var screen = dialog.open(player, true);
        screen.line(PunishmentListener.notice(messages, "notices.warned", warning, now));
        screen.button(messages.render("dialogs.acknowledge", Map.of()), true,
                () -> save(player, warning.id(), screen));
        screen.button(messages.render("dialogs.dismiss", Map.of()), true, screen::close);
        screen.show(messages.render("dialogs.warning-title", Map.of()), 2);
    }

    private void save(Player player, long id, PunishDialog.Screen screen) {
        var uuid = player.getUniqueId();
        repository.acknowledgeWarning(uuid, id, System.currentTimeMillis())
                .thenCompose(saved -> repository.nextPendingWarning(uuid))
                .whenComplete((next, failure) -> {
                    if (failure != null) {
                        plugin.getLogger().log(Level.WARNING, "Could not acknowledge warning " + id, failure);
                        forPlayer(player, () -> player.sendMessage(messages.render("errors.storage-unavailable", Map.of())));
                    } else if (next.isPresent()) {
                        forPlayer(player, () -> {
                            if (screen.current()) showNext(player, next.get());
                        });
                    }
                });
    }

    private void forPlayer(Player player, Runnable action) {
        dialog.schedule(player, () -> {
            if (player.isConnected()) action.run();
        });
    }
}
