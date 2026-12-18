package me.labagama.veto.command;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import me.labagama.veto.command.ModerationCommands.Action;
import me.labagama.veto.config.ConfigLoader.Preset;
import me.labagama.veto.config.ConfigLoader.PresetAction;
import me.labagama.veto.config.Messages;
import me.labagama.veto.storage.PresetStore;
import me.labagama.veto.storage.SQLiteRepository;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class PresetCommands {
    static final String PREFIX = "veto.preset.";
    interface Feedback {
        <T> void complete(CommandSender sender, CompletableFuture<T> operation, Consumer<T> success);
    }

    private final Feedback commands;
    private final PresetStore store;
    private final Supplier<Messages> messages;
    private record Pending(Preset preset, long expires) {}
    private final Map<CommandSender, Pending> pending = new WeakHashMap<>();

    PresetCommands(Feedback commands, SQLiteRepository db, Supplier<Messages> messages) {
        this.commands = commands;
        this.store = new PresetStore(db);
        this.messages = messages;
    }

    static Preset validate(CommandSender sender, Preset old, String name, String color, Action action,
                           String reason, String duration, boolean silent) {
        if (!name.matches("[A-Za-z0-9_-]{1,32}") || reason.isBlank() || ModerationCommands.reasonTooLong(reason)
                || Preset.parseColor(color) == null
                || silent && (!action.supportsSilent() || !sender.hasPermission("veto.silent"))) {
            throw new IllegalArgumentException();
        }
        if (action.timed) Math.addExact(System.currentTimeMillis(), DurationParser.parse(duration).toMillis());
        String label = old != null && old.id().equals(name) ? old.label() : name;
        return new Preset(name, label, PresetAction.valueOf(action.name()), reason,
                action.timed ? duration : null, silent, UUID.randomUUID().toString(), color.strip());
    }

    static Component detail(Messages messages, Preset p) {
        return messages.render("ui.preset-detail", Map.of("name", p.id(), "kind", p.action().name(),
                "time", Objects.toString(p.duration(), ""), "reason", p.reason(),
                "visibility", Boolean.toString(p.silent())));
    }

    LiteralCommandNode<CommandSourceStack> node() {
        var operations = List.of("list", "create", "edit", "delete");
        var root = Commands.literal("preset").requires(source -> operations.stream()
                .anyMatch(op -> source.getSender().hasPermission(PREFIX + op)))
                .executes(ctx -> {
                    tell(ctx.getSource().getSender(), "preset-help");
                    return 1;
                });
        for (String op : operations) {
            var branch = Commands.literal(op).requires(source -> source.getSender().hasPermission(PREFIX + op));
            if (op.equals("list")) {
                root.then(branch.executes(ctx -> run(ctx, op, null, false)));
                continue;
            }
            var name = Commands.argument("name", StringArgumentType.word());
            if (!op.equals("create")) name.suggests((ctx, builder) -> {
                if (!ctx.getSource().getSender().hasPermission(PREFIX + op)) return builder.buildFuture();
                return store.list().thenApply(items -> {
                    for (var item : items) {
                        if (item.id().toLowerCase(Locale.ROOT).startsWith(builder.getRemainingLowerCase()))
                            builder.suggest(item.id());
                    }
                    return builder.build();
                });
            });
            if (op.equals("delete")) {
                name.executes(ctx -> run(ctx, op, null, false))
                        .then(Commands.literal("confirm").executes(ctx -> run(ctx, op, null, true)));
            } else {
                for (var type : PresetAction.values()) {
                    Action action = Action.valueOf(type.name());
                    var silent = Commands.argument("silent", BoolArgumentType.bool());
                    var reason = Commands.argument("reason", StringArgumentType.greedyString())
                            .executes(ctx -> run(ctx, op, action, false));
                    if (action.timed) {
                        silent.then(Commands.argument("duration", StringArgumentType.word())
                                .suggests((ctx, builder) -> builder.suggest("1h").suggest("1d").buildFuture())
                                .then(reason));
                    } else silent.then(reason);
                    name.then(Commands.literal(action.label).then(silent));
                }
            }
            root.then(branch.then(name));
        }
        return root.build();
    }

    private void tell(CommandSender sender, String key) {
        sender.sendMessage(messages.get().render("ui." + key, Map.of()));
    }

    private int run(CommandContext<CommandSourceStack> ctx, String op, Action action, boolean confirm) {
        var sender = ctx.getSource().getSender();
        String permission = PREFIX + op;
        if (!sender.hasPermission(permission)) return 0;
        commands.complete(sender, store.list(), items -> {
            if (!sender.hasPermission(permission) || sender instanceof Player p && !p.isConnected()) return;
            if (op.equals("list")) {
                if (items.isEmpty())
                    sender.sendMessage(messages.get().render("dialogs.no-presets", Map.of()));
                items.forEach(p -> sender.sendMessage(detail(messages.get(), p)));
                return;
            }
            String name = StringArgumentType.getString(ctx, "name");
            var old = items.stream().filter(p -> p.id().equalsIgnoreCase(name)).findFirst().orElse(null);
            if ((old == null) != op.equals("create")) {
                tell(sender, "preset-conflict");
                return;
            }
            if (op.equals("delete")) {
                if (!confirm) {
                    pending.put(sender, new Pending(old, System.currentTimeMillis() + 30_000));
                    sender.sendMessage(detail(messages.get(), old));
                    sender.sendMessage(messages.get().render("ui.preset-prompt", Map.of("name", name)));
                    return;
                }
                var request = pending.remove(sender);
                if (request == null || request.expires() < System.currentTimeMillis() || !old.equals(request.preset())) {
                    tell(sender, "preset-conflict");
                    return;
                }
                commands.complete(sender, store.delete(old), ok -> tell(sender, ok ? "preset-deleted" : "preset-conflict"));
                return;
            }
            try {
                var value = validate(sender, old, name, old == null ? "white" : old.color(), action,
                        StringArgumentType.getString(ctx, "reason"),
                        action.timed ? StringArgumentType.getString(ctx, "duration") : "", BoolArgumentType.getBool(ctx, "silent"));
                commands.complete(sender, store.save(value, old), ok -> tell(sender, ok ? "preset-saved" : "preset-conflict"));
            } catch (IllegalArgumentException | ArithmeticException invalid) {
                tell(sender, "preset-invalid");
            }
        });
        return 1;
    }
}
