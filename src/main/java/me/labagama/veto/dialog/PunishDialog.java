package me.labagama.veto.dialog;

import com.viaversion.viaversion.api.Via;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import me.labagama.veto.config.ConfigLoader.Loaded;
import me.labagama.veto.config.Messages;
import me.labagama.veto.config.ConfigLoader.Preset;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

public final class PunishDialog implements Listener {
    private final Plugin plugin;
    private final BiConsumer<Player, Runnable> scheduler;
    private Loaded config;
    private final Map<Player, Screen> staff = new IdentityHashMap<>();
    private final Map<Player, Screen> warnings = new IdentityHashMap<>();

    public PunishDialog(Plugin plugin, Loaded config) {
        this(plugin, config, (player, task) -> {
            if (plugin.isEnabled()) player.getScheduler().run(plugin, ignored -> task.run(), null);
        });
    }

    public PunishDialog(Plugin plugin, Loaded config, BiConsumer<Player, Runnable> scheduler) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        updateConfiguration(config);
    }

    public void updateConfiguration(Loaded config) {
        clear();
        this.config = config;
    }

    public void clear() {
        staff.clear();
        warnings.clear();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        staff.remove(event.getPlayer());
        warnings.remove(event.getPlayer());
    }

    public void schedule(Player player, Runnable task) {
        scheduler.accept(player, task);
    }

    public static boolean authorized(Preset preset, Predicate<String> hasPermission) {
        return hasPermission.test("veto.punish")
                && hasPermission.test("veto." + preset.action().name().toLowerCase(Locale.ROOT));
    }

    static boolean supportsDialogs(int protocol) {
        return protocol >= 771;
    }

    static Component playerLabel(boolean enabled, UUID uuid, Component name) {
        if (!enabled) return name;
        try {
            return PlayerHead.label(uuid, name);
        } catch (RuntimeException | LinkageError unsupported) {
            return name;
        }
    }

    // Paper 1.21.8 lacks these classes, so only this holder may refer to them.
    private static final class PlayerHead {
        static Component label(UUID uuid, Component name) {
            return Component.object(net.kyori.adventure.text.object.ObjectContents.playerHead(uuid))
                    .append(Component.space()).append(name);
        }
    }

    private int protocol(Player player) {
        if (config.forceText()) return -1;
        if (plugin.getServer().getPluginManager().getPlugin("ViaVersion") == null) return 773;
        try {
            return Via.getAPI().getPlayerVersion(player.getUniqueId());
        } catch (RuntimeException | LinkageError unavailable) {
            return -1;
        }
    }

    public Screen open(Player player, boolean warning) {
        var channel = warning ? warnings : staff;
        var screen = new Screen(player, channel, warning ? Duration.ofHours(12) : Duration.ofMinutes(5));
        channel.put(player, screen);
        return screen;
    }

    public boolean warningReply(Player player, String command) {
        var screen = warnings.get(player);
        if (screen == null || !screen.current()) return false;
        String[] parts = command.split(" ", 3);
        return parts.length == 3 && (parts[0].equals("/veto") || parts[0].equals("/veto:veto"))
                && parts[1].equals("ui") && screen.replies.containsKey(parts[2]);
    }

    public int reply(Player player, String token, String value) {
        for (var channel : List.of(warnings, staff)) {
            var screen = channel.get(player);
            if (screen != null && screen.replies.containsKey(token)) {
                if (screen.accept(player)) {
                    screen.replies.get(token).accept(value);
                    return 1;
                }
                if (!screen.current()) channel.remove(player);
            }
        }
        player.sendMessage(config.messages().render("ui.expired", Map.of()));
        return 0;
    }

    public final class Screen {
        private final Player player;
        private final Map<Player, Screen> channel;
        private final Duration lifetime;
        private final Instant expires;
        private final DialogSubmission<Player> submission;
        private final Messages messages = config.messages();
        private final boolean dialogs;
        private final boolean heads;
        private final Map<String, Consumer<String>> replies = new HashMap<>();
        private final List<ActionButton> buttons = new ArrayList<>();
        private final List<Component> links = new ArrayList<>();
        private final List<DialogInput> inputs = new ArrayList<>();
        private final Map<String, String> values = new LinkedHashMap<>();
        private final List<DialogBody> body = new ArrayList<>();
        private final List<Component> lines = new ArrayList<>();

        private Screen(Player player, Map<Player, Screen> channel, Duration lifetime) {
            this.player = player;
            this.channel = channel;
            this.lifetime = lifetime;
            expires = Instant.now().plus(lifetime);
            submission = new DialogSubmission<>(player, expires);
            int version = protocol(player);
            dialogs = supportsDialogs(version);
            heads = version >= 773 && config.verifiedHeads();
        }

        public Component playerLabel(UUID uuid, Component name) {
            return PunishDialog.playerLabel(heads, uuid, name);
        }

        public boolean current() {
            return player.isConnected() && channel.get(player) == this && Instant.now().isBefore(expires);
        }

        private boolean accept(Player actor) {
            return current() && submission.consume(actor, Instant.now());
        }

        public void line(Component line) {
            if (dialogs) body.add(DialogBody.plainMessage(line));
            else lines.add(line);
        }

        public void field(String key, Component label, String value, Consumer<String> edit) {
            values.put(key, value);
            if (dialogs) {
                inputs.add(DialogInput.text(key, label).initial(value).maxLength(512).width(300).build());
            } else {
                line(label.append(Component.space()).append(Component.text(value)));
                link(label, true, edit);
            }
        }

        // Dialog body text always precedes actions, so put inline labels in the action grid.
        public void actionLabel(Component label) {
            if (dialogs) buttons.add(ActionButton.builder(label).width(180).build());
            else links.add(label);
        }

        public void button(Component label, boolean allowed, Runnable action) {
            submit(label, allowed, ignored -> action.run());
        }

        public void submit(Component label, boolean allowed, Consumer<Map<String, String>> action) {
            submit(label, allowed, 180, action);
        }

        public void submit(Component label, boolean allowed, int width, Consumer<Map<String, String>> action) {
            if (!allowed) {
                var grey = Component.text(PlainTextComponentSerializer.plainText().serialize(label), NamedTextColor.GRAY);
                var tooltip = messages.render("ui.denied", Map.of());
                if (dialogs) buttons.add(ActionButton.builder(grey).tooltip(tooltip).width(width).build());
                else links.add(grey.hoverEvent(tooltip));
            } else if (dialogs) {
                buttons.add(DialogSubmission.button(plugin, label, width, lifetime, List.copyOf(values.keySet()),
                        (actor, response) -> {
                            if (accept(actor)) {
                                try {
                                    action.accept(response);
                                } finally {
                                    // Keep the cursor released while a replacement screen loads.
                                    if (channel.get(actor) == this) actor.closeDialog();
                                }
                            }
                        }));
            } else {
                link(label, false, ignored -> action.accept(Map.copyOf(values)));
            }
        }

        private void link(Component label, boolean input, Consumer<String> action) {
            String token = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            replies.put(token, action);
            String command = "/veto ui " + token;
            var click = input ? ClickEvent.suggestCommand(command + " ") : ClickEvent.runCommand(command);
            links.add(Component.text("[").append(label).append(Component.text("]")).clickEvent(click)
                    .append(messages.render(input ? "ui.typed" : "ui.command", Map.of("command", command))));
        }

        public void show(Component title, int columns) {
            if (!current()) return;
            if (dialogs) {
                player.showDialog(Dialog.create(builder -> builder.empty()
                        .base(DialogBase.builder(title).pause(false).canCloseWithEscape(true)
                                .afterAction(DialogBase.DialogAfterAction.NONE).body(body).inputs(inputs).build())
                        .type(DialogType.multiAction(buttons, null, columns))));
            } else {
                player.sendMessage(title);
                lines.forEach(player::sendMessage);
                links.forEach(player::sendMessage);
            }
        }

        public void close() {
            if (channel.remove(player, this) && dialogs) player.closeDialog();
        }
    }
}
