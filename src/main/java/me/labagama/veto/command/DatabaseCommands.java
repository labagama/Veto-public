package me.labagama.veto.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import me.labagama.veto.config.Messages;
import me.labagama.veto.storage.SQLiteRepository;
import me.labagama.veto.storage.SQLiteRepository.CleanupPreview;
import me.labagama.veto.storage.SQLiteRepository.DirectoryCleanup;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

public final class DatabaseCommands {
    private static final long CONFIRMATION_NANOS = Duration.ofSeconds(30).toNanos();

    private final SQLiteRepository repository;
    private Messages messages;
    private final ConsoleCommandSender console;
    private final Consumer<Runnable> scheduleFeedback;
    private final LongSupplier nanoTime;
    private final Logger logger;

    // The server thread owns pending previews. The SQLite worker also checks shutdown before deleting.
    private volatile boolean stopped;
    private PreviewRequest pending;

    public DatabaseCommands(JavaPlugin plugin, SQLiteRepository repository, Messages messages) {
        this(repository, messages, plugin.getServer().getConsoleSender(),
                task -> plugin.getServer().getScheduler().runTask(plugin, task), System::nanoTime, plugin.getLogger());
    }

    DatabaseCommands(SQLiteRepository repository, Messages messages, ConsoleCommandSender console,
                     Consumer<Runnable> scheduleFeedback, LongSupplier nanoTime, Logger logger) {
        this.repository = repository;
        this.messages = messages;
        this.console = console;
        this.scheduleFeedback = scheduleFeedback;
        this.nanoTime = nanoTime;
        this.logger = logger;
    }

    public void updateMessages(Messages messages) {
        this.messages = messages;
    }

    public void register(Commands registrar, LiteralCommandNode<CommandSourceStack> status,
                         LiteralCommandNode<CommandSourceStack> reload, LiteralCommandNode<CommandSourceStack> ui) {
        var root = root();
        root.addChild(status);
        root.addChild(reload);
        root.addChild(ui);
        registrar.register(root);
    }

    LiteralCommandNode<CommandSourceStack> root() {
        var root = Commands.literal("veto").build();
        var database = literal("database", context -> reply("help", Map.of()));
        database.addChild(literal("stats", this::stats));
        database.addChild(literal("check", this::check));
        for (Action action : Action.values()) {
            var cleanup = literal(action.label, action == Action.WIPE
                    ? context -> preview(action, new DirectoryCleanup(null, null)) : null);
            var confirm = literal("confirm", null);
            confirm.addChild(Commands.argument("code", StringArgumentType.word()).requires(this::localConsole)
                    .executes(guard(context -> confirm(action, StringArgumentType.getString(context, "code")))).build());
            cleanup.addChild(confirm);
            cleanup.addChild(literal("cancel", context -> cancel(action)));
            if (action == Action.FORGET) {
                cleanup.addChild(Commands.argument("uuid", StringArgumentType.word()).requires(this::localConsole)
                        .executes(guard(this::forget)).build());
            } else if (action == Action.PRUNE) {
                cleanup.addChild(Commands.argument("days", IntegerArgumentType.integer(1)).requires(this::localConsole)
                        .executes(guard(this::prune)).build());
            }
            database.addChild(cleanup);
        }
        root.addChild(database);
        return root;
    }

    public void shutdown() {
        stopped = true;
        pending = null;
    }

    private boolean localConsole(CommandSourceStack source) {
        return !stopped && source.getSender() == console && source.getExecutor() == null;
    }

    private LiteralCommandNode<CommandSourceStack> literal(String label, Command<CommandSourceStack> command) {
        return ModerationCommands.guardedLiteral(label, command == null ? null : guard(command),
                this::localConsole, false);
    }

    private Command<CommandSourceStack> guard(Command<CommandSourceStack> command) {
        return context -> localConsole(context.getSource()) ? command.run(context) : 0;
    }

    private int stats(CommandContext<CommandSourceStack> context) {
        complete("stats", repository.databaseStats(System.currentTimeMillis()), stats ->
                reply("stats", Map.of("version", Integer.toString(stats.schemaVersion()),
                        "players", Long.toString(stats.players()), "punishments", Long.toString(stats.punishments()),
                        "bans", Long.toString(stats.bans()), "ipbans", Long.toString(stats.ipBans()),
                        "mutes", Long.toString(stats.mutes()), "warnings", Long.toString(stats.pendingWarnings()))));
        return 1;
    }

    private int check(CommandContext<CommandSourceStack> context) {
        complete("check", repository.quickCheck(), issues ->
                reply(issues == 0 ? "healthy" : "issues", Map.of("count", Integer.toString(issues))));
        return 1;
    }

    private int forget(CommandContext<CommandSourceStack> context) {
        String input = StringArgumentType.getString(context, "uuid");
        try {
            UUID uuid = UUID.fromString(input);
            if (uuid.toString().equalsIgnoreCase(input)) {
                return preview(Action.FORGET, new DirectoryCleanup(uuid, null));
            }
        } catch (IllegalArgumentException ignored) {
            // Report malformed and noncanonical UUIDs with the same message.
        }
        reply("invalid-uuid", Map.of());
        return 0;
    }

    private int prune(CommandContext<CommandSourceStack> context) {
        int days = IntegerArgumentType.getInteger(context, "days");
        long cutoff = System.currentTimeMillis() - Duration.ofDays(days).toMillis();
        return preview(Action.PRUNE, new DirectoryCleanup(null, cutoff));
    }

    private int preview(Action action, DirectoryCleanup cleanup) {
        var request = new PreviewRequest(action);
        pending = request;
        complete(repository.previewCleanup(cleanup), (preview, failure) -> {
            if (pending != request) return;
            if (failure != null) {
                pending = null;
                fail(action.label + " preview");
            } else if (preview.count() == 0) {
                pending = null;
                reply("empty", Map.of());
            } else {
                publish(request, preview);
            }
        });
        return 1;
    }

    private void publish(PreviewRequest request, CleanupPreview preview) {
        var action = request.action;
        var confirmation = new Confirmation(preview, UUID.randomUUID().toString(), nanoTime.getAsLong());
        request.confirmation = confirmation;
        String count = Long.toString(preview.count());
        Map<String, String> scope = switch (action) {
            case WIPE -> Map.of("count", count);
            case FORGET -> Map.of("name", preview.matchedName(), "uuid", preview.cleanup().uuid().toString());
            case PRUNE -> Map.of("count", count, "cutoff", Instant.ofEpochMilli(preview.cleanup().cutoff()).toString());
        };
        console.sendMessage(messages.render("database." + action.label, scope)
                .append(messages.render("database.confirm", Map.of("action", action.label,
                        "code", confirmation.code(), "punishments", Long.toString(preview.punishments())))));
    }

    private int confirm(Action action, String code) {
        var request = pending;
        pending = null;
        var confirmation = request == null ? null : request.confirmation;
        if (confirmation == null || request.action != action || !valid(confirmation)
                || !confirmation.code().equals(code)) {
            logCleanup(action, "rejected", 0);
            reply("rejected", Map.of());
            return 0;
        }
        var operation = repository.confirmCleanup(confirmation.preview(), () -> valid(confirmation));
        complete(operation.whenComplete((removed, failure) -> {
            if (failure != null) {
                logger.warning("Veto database " + action.label + " failed (0 confirmed rows removed).");
            } else {
                logCleanup(action, removed.isPresent() ? "committed" : "stale", removed.orElse(0));
            }
        }), (removed, failure) -> {
            if (failure != null) {
                reply("unavailable", Map.of());
            } else if (removed.isPresent()) {
                reply("removed", Map.of("count", Long.toString(removed.getAsLong())));
            } else {
                reply("stale", Map.of());
            }
        });
        return 1;
    }

    private boolean valid(Confirmation confirmation) {
        return !stopped && nanoTime.getAsLong() - confirmation.issuedAt() < CONFIRMATION_NANOS;
    }

    private int cancel(Action action) {
        var values = Map.of("action", action.label);
        if (pending == null || pending.action != action) return reply("no-preview", values);
        var confirmation = pending.confirmation;
        pending = null;
        if (confirmation != null && !valid(confirmation)) return reply("no-preview", values);
        logCleanup(action, "cancelled", 0);
        return reply("cancelled", values);
    }

    private <T> void complete(String label, CompletableFuture<T> operation, Consumer<T> success) {
        complete(operation, (result, failure) -> {
            if (failure == null) success.accept(result);
            else fail(label);
        });
    }

    private <T> void complete(CompletableFuture<T> operation, BiConsumer<T, Throwable> feedback) {
        operation.whenComplete((result, failure) -> {
            if (stopped) return;
            try {
                scheduleFeedback.accept(() -> {
                    if (!stopped) feedback.accept(result, failure);
                });
            } catch (IllegalPluginAccessException ex) {
                if (!stopped) logger.warning("Could not schedule Veto database feedback.");
            }
        });
    }

    private void fail(String label) {
        logger.warning("Veto database " + label + " failed.");
        reply("unavailable", Map.of());
    }

    private void logCleanup(Action action, String outcome, long count) {
        logger.info("Veto database " + action.label + " " + outcome + " (" + count + " rows removed).");
    }

    private int reply(String key, Map<String, String> values) {
        console.sendMessage(messages.render("database." + key, values));
        return 1;
    }

    private enum Action {
        WIPE, FORGET, PRUNE;

        private final String label = name().toLowerCase(Locale.ROOT);
    }

    private static final class PreviewRequest {
        private final Action action;
        private Confirmation confirmation;

        private PreviewRequest(Action action) {
            this.action = action;
        }
    }

    private record Confirmation(CleanupPreview preview, String code, long issuedAt) {}
}
