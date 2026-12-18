package me.labagama.veto.dialog;

import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

// Each submission belongs to one connection and is consumed on the server thread.
final class DialogSubmission<T> {
    private final T owner;
    private final Instant expires;
    private boolean used;

    DialogSubmission(T owner, Instant expires) {
        this.owner = owner;
        this.expires = expires;
    }

    boolean consume(T actor, Instant now) {
        if (actor != owner || used || !now.isBefore(expires)) {
            return false;
        }
        used = true;
        return true;
    }

    static ActionButton button(Plugin plugin, Component label, int width, Duration lifetime, List<String> keys,
                               BiConsumer<Player, Map<String, String>> action) {
        return ActionButton.builder(label).width(width).tooltip(label)
                .action(DialogAction.customClick((view, audience) -> {
                    if (audience instanceof Player player) {
                        var fields = new HashMap<String, String>();
                        for (String key : keys) {
                            String value = view.getText(key);
                            if (value != null) fields.put(key, value);
                        }
                        var copy = Map.copyOf(fields);
                        player.getScheduler().run(plugin, task -> action.accept(player, copy), null);
                    }
                }, ClickCallback.Options.builder().uses(1).lifetime(lifetime).build()))
                .build();
    }
}
