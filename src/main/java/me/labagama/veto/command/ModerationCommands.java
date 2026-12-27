package me.labagama.veto.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import me.labagama.veto.command.CommandArguments.DurationArgument;
import me.labagama.veto.command.CommandArguments.Target;
import me.labagama.veto.command.CommandArguments.TargetArgument;
import me.labagama.veto.config.ConfigLoader;
import me.labagama.veto.config.Messages;
import me.labagama.veto.config.PunishmentId;
import me.labagama.veto.dialog.PunishDialog;
import me.labagama.veto.service.DiscordBot;
import me.labagama.veto.service.DiscordWebhook;
import me.labagama.veto.service.PunishmentListener;
import me.labagama.veto.service.PunishmentService;
import net.kyori.adventure.text.Component;
import me.labagama.veto.storage.PresetStore;
import me.labagama.veto.storage.SQLiteRepository;
import me.labagama.veto.storage.SQLiteRepository.Filter;
import me.labagama.veto.storage.SQLiteRepository.BanTargetException;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import me.labagama.veto.storage.SQLiteRepository.Type;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.stream.Stream;

public final class ModerationCommands {
    private static final int MAX_REASON = 256;
    static final String DEFAULT_REASON = "none given";

    private final JavaPlugin plugin;
    private final SQLiteRepository repository;
    private final PunishmentService service;
    private Messages messages;
    private HistoryView historyView;
    private final PunishDialog punishDialog;
    private volatile int pageSize;
    private boolean botEnabled;

    public ModerationCommands(JavaPlugin plugin, SQLiteRepository repository, PunishmentService service,
                              ConfigLoader.Loaded config, PunishDialog punishDialog) {
        this.plugin = plugin;
        this.repository = repository;
        this.service = service;
        this.punishDialog = punishDialog;
        updateConfiguration(config);
    }

    public void updateConfiguration(ConfigLoader.Loaded config) {
        messages = config.messages();
        historyView = new HistoryView(messages);
        pageSize = config.settings().historyPageSize();
        botEnabled = config.settings().botEnabled();
    }

    public void register(Commands registrar) {
        nodes().forEach(registrar::register);
        registrar.register(new PresetCommands(this::complete, repository, () -> messages).node());
    }

    public LiteralCommandNode<CommandSourceStack> reloadNode(Supplier<CompletableFuture<Void>> reload) {
        return guardedLiteral("reload", context -> {
            CommandSender sender = context.getSource().getSender();
            if (!canReload(sender)) {
                sender.sendMessage(messages.render("notices.reload-no-permission", Map.of()));
                return 0;
            }
            reload.get().whenComplete((ignored, failure) -> {
                if (failure == null) {
                    sender.sendMessage(messages.render("notices.reload-success", Map.of()));
                    return;
                }
                Throwable cause = unwrap(failure);
                if (!(cause instanceof IllegalPluginAccessException)) {
                    String error = cause instanceof IOException ? cause.getMessage() : "An unexpected error occurred.";
                    sender.sendMessage(messages.render("notices.reload-failed", Map.of("error", error)));
                }
            });
            return Command.SINGLE_SUCCESS;
        }, source -> canReload(source.getSender()), false);
    }

    private static boolean canReload(CommandSender sender) {
        return sender.hasPermission("veto.admin") || sender.hasPermission("veto.reload");
    }

    public LiteralCommandNode<CommandSourceStack> statusNode(Supplier<DiscordWebhook> currentWebhook,
                                                            Supplier<DiscordBot.Status> currentBot) {
        return guardedLiteral("status", context -> {
            CommandSender sender = context.getSource().getSender();
            if (!sender.hasPermission("veto.status")) {
                return 0;
            }
            sender.sendMessage(messages.render("status.title", Map.of()));
            DiscordWebhook webhook = currentWebhook.get();
            String url = webhook.getMaskedUrl();
            if (webhook.isEnabled()) {
                sender.sendMessage(messages.render("status.webhook-enabled", Map.of("url", url)));
                var identity = webhook.identity();
                if (identity != null && !identity.name().isBlank()) {
                    sender.sendMessage(messages.render("status.webhook-name", Map.of("name", identity.name())));
                }
                if (identity != null && !identity.channelId().isBlank()) {
                    sender.sendMessage(messages.render("status.channel-id", Map.of("id", identity.channelId())));
                }
            } else {
                sender.sendMessage(messages.render("status.webhook-disabled", Map.of()));
                if (!url.isEmpty()) {
                    sender.sendMessage(messages.render("status.webhook-url", Map.of("url", url)));
                } else {
                    sender.sendMessage(messages.render("status.no-webhook-configured", Map.of()));
                }
            }
            sendStatusTime(sender, "status.last-successful", webhook.lastSuccessfulSend());
            sendStatusTime(sender, "status.last-failure", webhook.lastFailureTime());
            var bot = currentBot.get();
            String key = switch (bot.state()) {
                case DISABLED -> webhook.isEnabled() && botEnabled ? "bot-suppressed" : "bot-disabled";
                case CONNECTING -> "bot-connecting";
                case CONNECTED -> "bot-enabled";
                case DISCONNECTED -> "bot-disconnected";
                case FAILED -> "bot-failed";
            };
            sender.sendMessage(messages.render("status." + key, Map.of("name", bot.username())));
            if (!bot.channelName().isBlank()) {
                sender.sendMessage(messages.render("status.bot-channel", Map.of("channel", bot.channelName())));
            }
            sendStatusTime(sender, "status.last-successful", bot.lastSuccessfulSend());
            sendStatusTime(sender, "status.last-failure", bot.lastFailureTime());
            return Command.SINGLE_SUCCESS;
        }, source -> source.getSender().hasPermission("veto.status"), false);
    }

    private void sendStatusTime(CommandSender sender, String key, long time) {
        sender.sendMessage(time == 0 ? messages.render(key + "-never", Map.of())
                : messages.render(key, Map.of("time", Instant.ofEpochMilli(time).toString())));
    }

    List<LiteralCommandNode<CommandSourceStack>> nodes() {
        var commands = new ArrayList<LiteralCommandNode<CommandSourceStack>>();
        for (Action action : Action.values()) {
            var root = protectedLiteral(action.label, permission(action.label));
            root.addChild(actionTarget(action, false).build());
            if (action.supportsSilent()) {
                var flag = protectedLiteral("-s", source -> source.getSender().hasPermission("veto.silent"), action == Action.UNBAN);
                flag.addChild(actionTarget(action, true).build());
                root.addChild(flag);
            }
            commands.add(root);
        }
        var history = protectedLiteral("history", "veto.history");
        history.addChild(knownTarget("veto.history").executes(context -> showHistory(context, 1))
                .then(Commands.argument("page", IntegerArgumentType.integer(1))
                        .suggests(this::suggestPages)
                        .executes(context -> showHistory(context, IntegerArgumentType.getInteger(context, "page"))))
                .build());
        commands.add(history);
        var warnings = guardedLiteral("warnings", this::showOwnWarnings, source ->
                source.getSender().hasPermission("veto.warnings")
                        || source.getSender() instanceof Player player && player.hasPermission("veto.warnings.self"), false);
        warnings.addChild(knownTarget("veto.warnings").executes(this::showWarnings).build());
        commands.add(warnings);
        for (String name : List.of("moderate", "moderation", "punish")) {
            var menu = guardedLiteral(name, !name.equals("punish") ? context -> {
                menu(context).home();
                return 1;
            } : null, source -> source.getSender() instanceof Player p && p.hasPermission("veto.punish"), false);
            menu.addChild(target(false).suggests((context, builder) ->
                    suggestMenuTargets(context, builder))
                    .executes(context -> {
                        menu(context).lookup(context.getArgument("target", Target.class).name());
                        return 1;
                    }).build());
            commands.add(menu);
        }
        Predicate<CommandSourceStack> read = source -> source.getSender().hasPermission("veto.punishments");
        var active = guardedLiteral("punishments", ctx -> active(ctx, Filter.ALL, 1), read, false);
        active.addChild(activePage(Filter.ALL));
        for (Filter filter : Filter.values()) {
            var literal = guardedLiteral(filter.name().toLowerCase(Locale.ROOT),
                    ctx -> active(ctx, filter, 1), read, false);
            literal.addChild(activePage(filter));
            active.addChild(literal);
        }
        commands.add(active);
        return commands;
    }

    private ModerationMenu menu(CommandContext<CommandSourceStack> context) {
        return new ModerationMenu((Player) context.getSource().getSender(), repository, punishDialog,
                messages, this::submitMenu);
    }

    public LiteralCommandNode<CommandSourceStack> uiNode() {
        var node = guardedLiteral("ui", null, source -> source.getSender() instanceof Player, false);
        node.addChild(Commands.argument("token", StringArgumentType.word())
                .executes(ctx -> reply(ctx, ""))
                .then(Commands.argument("value", StringArgumentType.greedyString())
                        .executes(ctx -> reply(ctx, StringArgumentType.getString(ctx, "value")))).build());
        return node;
    }

    private int reply(CommandContext<CommandSourceStack> context, String value) {
        return punishDialog.reply((Player) context.getSource().getSender(),
                StringArgumentType.getString(context, "token"), value);
    }

    private com.mojang.brigadier.tree.ArgumentCommandNode<CommandSourceStack, Integer> activePage(Filter filter) {
        return Commands.argument("page", IntegerArgumentType.integer(1))
                .suggests((ctx, builder) -> {
                    var sender = ctx.getSource().getSender();
                    if (!sender.hasPermission("veto.punishments")) return builder.buildFuture();
                    return repository.activePages(filter, System.currentTimeMillis(), ModerationMenu.SIZE)
                            .thenApplyAsync(count -> {
                                if (sender.hasPermission("veto.punishments")) {
                                    for (int i = 1; i <= Math.min(count, 100); i++) {
                                        if (String.valueOf(i).startsWith(builder.getRemaining())) builder.suggest(i);
                                    }
                                    if (count > 100 && String.valueOf(count).startsWith(builder.getRemaining())) builder.suggest(count);
                                }
                                return builder.build();
                            }, task -> plugin.getServer().getScheduler().runTask(plugin, task));
                }).executes(ctx -> active(ctx, filter, IntegerArgumentType.getInteger(ctx, "page"))).build();
    }

    private int active(CommandContext<CommandSourceStack> context, Filter filter, int page) {
        var sender = context.getSource().getSender();
        if (!sender.hasPermission("veto.punishments")) return 0;
        if (sender instanceof Player) {
            menu(context).active(filter, page);
        } else {
            long now = System.currentTimeMillis();
            complete(sender, repository.activePage(filter, now, page, ModerationMenu.SIZE), rows -> {
                if (!sender.hasPermission("veto.punishments")) return;
                sender.sendMessage(ModerationMenu.title(messages, filter, page));
                if (rows.entries().isEmpty()) sender.sendMessage(messages.render("ui.empty", Map.of()));
                for (var entry : rows.entries()) {
                    sender.sendMessage(ModerationMenu.row(messages, entry, now));
                    sender.sendMessage(ModerationMenu.details(messages, entry, rows));
                }
                if (rows.hasNext() || page > 1) sender.sendMessage(messages.render("ui.console",
                        Map.of("filter", filter.name().toLowerCase(Locale.ROOT),
                                "page", Integer.toString(rows.hasNext() ? page + 1 : 1))));
            });
        }
        return 1;
    }

    private static LiteralCommandNode<CommandSourceStack> protectedLiteral(String label, String permission) {
        return protectedLiteral(label, source -> source.getSender().hasPermission(permission));
    }

    private static LiteralCommandNode<CommandSourceStack> protectedLiteral(String label,
                                                                            Predicate<CommandSourceStack> requirement) {
        return protectedLiteral(label, requirement, false);
    }

    private static LiteralCommandNode<CommandSourceStack> protectedLiteral(String label,
            Predicate<CommandSourceStack> requirement, boolean requirePrefix) {
        return guardedLiteral(label, null, requirement, requirePrefix);
    }

    static LiteralCommandNode<CommandSourceStack> guardedLiteral(String label, Command<CommandSourceStack> command,
            Predicate<CommandSourceStack> requirement, boolean requirePrefix) {
        return new LiteralCommandNode<>(label, command, requirement, null, null, false) {
            @Override
            public CompletableFuture<Suggestions> listSuggestions(CommandContext<CommandSourceStack> context,
                                                                   SuggestionsBuilder builder) {
                // Brigadier calls child suggestion providers even when their parse requirements fail.
                if (requirePrefix && builder.getRemaining().isEmpty()) return builder.buildFuture();
                return canUse(context.getSource()) ? super.listSuggestions(context, builder) : builder.buildFuture();
            }
        };
    }

    private RequiredArgumentBuilder<CommandSourceStack, Target> actionTarget(Action action, boolean silent) {
        var target = target(action == Action.IPBAN || action == Action.UNBAN);
        if (action == Action.BAN || action == Action.TEMPBAN) {
            target.suggests(this::suggestBanTargets);
        }
        if (action.revokes()) {
            if (action == Action.UNWARN) {
                target.then(Commands.argument("id", new CommandArguments.WarningIdArgument())
                        .suggests(this::suggestWarningIds)
                        .executes(context -> execute(context, action, silent, null, null, context.getArgument("id", Long.class))));
            }
            return target.suggests((context, builder) -> suggestPlayerNames(builder,
                            prefix -> repository.revocablePlayerNames(prefix, action.type, System.currentTimeMillis())))
                    .executes(context -> execute(context, action, silent, null, null));
        }
        var reason = Commands.argument("reason", StringArgumentType.greedyString()).executes(context ->
                execute(context, action, silent, action.timed ? context.getArgument("duration", Duration.class) : null,
                        StringArgumentType.getString(context, "reason")));
        if (action.timed) {
            var duration = Commands.argument("duration", new DurationArgument())
                    .suggests((context, builder) -> new PresetStore(repository).list().thenCompose(items ->
                            suggest(builder, Stream.concat(Stream.of("30s", "5m", "1h", "1d", "1w"),
                                    items.stream().map(ConfigLoader.Preset::duration).filter(Objects::nonNull)).distinct())));
            if (action.type != Type.WARNING) {
                duration.executes(context -> execute(context, action, silent, context.getArgument("duration", Duration.class), null));
            }
            return target.then(duration.then(reason));
        }
        if (action.type != Type.WARNING) {
            target.executes(context -> execute(context, action, silent, null, null));
        }
        return target.then(reason);
    }

    private CompletableFuture<Suggestions> suggestMenuTargets(CommandContext<CommandSourceStack> context,
                                                               SuggestionsBuilder builder) {
        if (!(context.getSource().getSender() instanceof Player viewer) || !viewer.hasPermission("veto.punish")) {
            return builder.buildFuture();
        }
        return repository.allPlayerNames(builder.getRemaining()).handleAsync((names, failure) -> {
            if (!viewer.isConnected() || !viewer.hasPermission("veto.punish")) return builder.build();
            var choices = new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
            if (failure == null) choices.addAll(names);
            plugin.getServer().getOnlinePlayers().stream().filter(viewer::canSee).map(Player::getName)
                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(builder.getRemainingLowerCase()))
                    .forEach(choices::add);
            choices.forEach(builder::suggest);
            return builder.build();
        }, task -> plugin.getServer().getScheduler().runTask(plugin, task));
    }

    private CompletableFuture<Suggestions> suggestBanTargets(CommandContext<CommandSourceStack> context,
                                                              SuggestionsBuilder builder) {
        String prefix = builder.getRemainingLowerCase();
        var onlineNames = new HashSet<String>();
        CommandSender sender = context.getSource().getSender();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            String name = player.getName();
            String key = name.toLowerCase(Locale.ROOT);
            onlineNames.add(key);
            if (key.startsWith(prefix) && (!(sender instanceof Player viewer) || viewer.canSee(player))) {
                builder.suggest(name);
            }
        }
        return repository.allPlayerNames(prefix).handle((names, error) -> {
            if (error == null) {
                names.stream().filter(name -> !onlineNames.contains(name.toLowerCase(Locale.ROOT)))
                        .forEach(builder::suggest);
            }
            return builder.build();
        });
    }

    private RequiredArgumentBuilder<CommandSourceStack, Target> target(boolean allowsAddress) {
        return Commands.argument("target", new TargetArgument(allowsAddress))
                .suggests((context, builder) -> suggest(builder, plugin.getServer().getOnlinePlayers().stream()
                        .filter(player -> !(context.getSource().getSender() instanceof Player viewer) || viewer.canSee(player))
                        .map(Player::getName)));
    }

    private RequiredArgumentBuilder<CommandSourceStack, Target> knownTarget(String permission) {
        return Commands.argument("target", new TargetArgument(false))
                .requires(source -> source.getSender().hasPermission(permission))
                .suggests((context, builder) -> context.getSource().getSender().hasPermission(permission)
                        ? suggestPlayerNames(builder, repository::allPlayerNames) : builder.buildFuture());
    }

    private static CompletableFuture<Suggestions> suggestPlayerNames(SuggestionsBuilder builder,
            Function<String, CompletableFuture<List<String>>> lookup) {
        String prefix = builder.getRemaining();
        if (prefix.isEmpty() || prefix.startsWith("-")) return builder.buildFuture();
        return lookup.apply(prefix).handle((names, error) -> {
            if (error == null) names.forEach(builder::suggest);
            return builder.build();
        });
    }

    private CompletableFuture<Suggestions> suggestWarningIds(CommandContext<CommandSourceStack> context,
                                                              SuggestionsBuilder builder) {
        String prefix = builder.getRemaining();
        return resolve(context.getArgument("target", Target.class), Action.UNWARN, false)
                .thenCompose(target -> repository.warningIds(target.uuid(), prefix))
                .handle((ids, error) -> {
                    if (error == null) ids.forEach(id -> builder.suggest(PunishmentId.format(id)));
                    return builder.build();
                });
    }

    private CompletableFuture<Suggestions> suggestPages(CommandContext<CommandSourceStack> context,
                                                         SuggestionsBuilder builder) {
        return resolve(context.getArgument("target", Target.class), null, true)
                .thenCompose(target -> repository.historyPageCount(target.uuid(), pageSize))
                .handle((pages, error) -> {
                    if (error == null) {
                        for (int page = 1; page <= Math.min(pages, 10); page++) {
                            if (Integer.toString(page).startsWith(builder.getRemaining())) {
                                builder.suggest(page);
                            }
                        }
                        if (pages > 10 && Integer.toString(pages).startsWith(builder.getRemaining())) {
                            builder.suggest(pages);
                        }
                    }
                    return builder.build();
                });
    }

    private static CompletableFuture<Suggestions> suggest(SuggestionsBuilder builder, Stream<String> choices) {
        choices.filter(choice -> choice.toLowerCase(Locale.ROOT).startsWith(builder.getRemainingLowerCase()))
                .forEach(builder::suggest);
        return builder.buildFuture();
    }

    private int execute(CommandContext<CommandSourceStack> context, Action action, boolean silent,
                        Duration duration, String reason) {
        return execute(context, action, silent, duration, reason, null);
    }

    private int execute(CommandContext<CommandSourceStack> context, Action action, boolean silent,
                        Duration duration, String reason, Long expectedId) {
        CommandSender sender = context.getSource().getSender();
        if (!action.revokes() && action.type != Type.WARNING && (reason == null || reason.isBlank())) {
            reason = DEFAULT_REASON;
        }
        if (!validReason(sender, reason)) {
            return 0;
        }
        var target = resolve(context.getArgument("target", Target.class), action, false);
        complete(sender, change(sender, action, silent, duration, reason, target, expectedId),
                result -> announce(sender, silent, result));
        return 1;
    }

    private boolean validReason(CommandSender sender, String reason) {
        if (reason == null) return true;
        if (reason.isBlank()) {
            sender.sendMessage(messages.render("errors.empty-reason", Map.of()));
            return false;
        }
        if (reasonTooLong(reason)) {
            sender.sendMessage(messages.render("notices.reason-too-long", Map.of("max", Integer.toString(MAX_REASON))));
            return false;
        }
        return true;
    }

    static boolean reasonTooLong(String reason) {
        return reason.codePointCount(0, reason.length()) > MAX_REASON;
    }

    private CompletableFuture<Punishment> change(CommandSender sender, Action action, boolean silent, Duration duration, String reason,
                        CompletableFuture<ResolvedTarget> resolved, Long expectedId) {
        String actor = sender instanceof Player player ? player.getUniqueId().toString() : SQLiteRepository.CONSOLE;
        return resolved
                .thenCompose(target -> {
                    Type type = action == Action.UNBAN && target.address() != null ? Type.IP_BAN : action.type;
                    if (action == Action.UNBAN && target.uuid() == null && target.address() == null) {
                        return service.revokeBanByName(target.name(), actor);
                    }
                    if (action.revokes()) {
                        return service.revoke(type, target.uuid(), target.address(), actor, expectedId);
                    }
                    if (type == Type.BAN && target.uuid() == null) {
                        return service.applyBanByName(target.name(), actor, reason, silent, duration);
                    }
                    return service.apply(type, target.uuid(), target.name(), target.address(), actor,
                            reason, silent, duration);
                });
    }

    private void submitMenu(Player actor, ModerationMenu.Request request, Runnable refresh) {
        var preset = request.preset();
        if (preset != null) {
            complete(actor, new PresetStore(repository).list(), current -> {
                if (actor.isConnected() && current.contains(preset)) executeMenu(actor, request, refresh);
                else actor.sendMessage(messages.render("ui.preset-conflict", Map.of()));
            });
        } else executeMenu(actor, request, refresh);
    }

    private void executeMenu(Player actor, ModerationMenu.Request request, Runnable refresh) {
        var action = request.action();
        var target = request.target();
        if (!actor.hasPermission("veto.punish") || !actor.hasPermission(permission(action.label))
                || request.silent() && (!action.supportsSilentInMenu(request.preset()) || !actor.hasPermission("veto.silent"))
                || target.awaitingFirstLogin() || !validReason(actor, request.reason())) return;
        InetAddress address = null;
        if (action == Action.KICK || action == Action.IPBAN) {
            var live = plugin.getServer().getPlayer(target.uuid());
            if (live == null || live != request.live() || !live.isConnected() || !actor.canSee(live)) {
                actor.sendMessage(messages.render("notices.player-not-online", Map.of("player", target.name())));
                refresh.run();
                return;
            }
            if (action == Action.IPBAN) {
                address = playerAddress(live);
                if (address == null) {
                    actor.sendMessage(messages.render("errors.address-unavailable", Map.of("player", target.name())));
                    refresh.run();
                    return;
                }
            }
        }
        var resolved = new ResolvedTarget(target.uuid(), target.name(), address);
        var operation = change(actor, action, request.silent(), request.duration(), request.reason(),
                CompletableFuture.completedFuture(resolved), request.expectedId());
        complete(actor, operation.handle((result, error) -> (Runnable) () -> {
            if (error == null) announce(actor, request.silent(), result);
            else feedback(actor, error);
            refresh.run();
        }), Runnable::run);
    }

    private int showHistory(CommandContext<CommandSourceStack> context, int page) {
        CommandSender sender = context.getSource().getSender();
        Target argument = context.getArgument("target", Target.class);
        var query = resolve(argument, null, true)
                .thenCompose(target -> repository.historyPage(target.uuid(), page, pageSize));
        complete(sender, query, result -> {
            if (sender.hasPermission("veto.history")) {
                historyView.show(sender, argument.name(), page, result, System.currentTimeMillis());
            }
        });
        return 1;
    }

    private int showOwnWarnings(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        if (!(context.getSource().getSender() instanceof Player player) || !player.hasPermission("veto.warnings.self")) {
            throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherUnknownArgument().create();
        }
        complete(player, repository.activeWarnings(player.getUniqueId()), result -> {
            if (player.hasPermission("veto.warnings.self")) historyView.showWarnings(player, player.getName(), result);
        });
        return 1;
    }

    private int showWarnings(CommandContext<CommandSourceStack> context) {
        CommandSender sender = context.getSource().getSender();
        Target argument = context.getArgument("target", Target.class);
        var query = resolve(argument, null, true)
                .thenCompose(target -> repository.activeWarnings(target.uuid()));
        complete(sender, query, result -> {
            if (sender.hasPermission("veto.warnings")) {
                historyView.showWarnings(sender, argument.name(), result);
            }
        });
        return 1;
    }

    // The connection's client address is the proxy on Paper 1.21.8 to 1.21.10.
    private static InetAddress playerAddress(Player player) {
        var address = player.getAddress();
        return address == null ? null : address.getAddress();
    }

    private CompletableFuture<ResolvedTarget> resolve(Target target, Action action, boolean includePending) {
        boolean ipBan = action == Action.IPBAN;
        if (target.address() != null) {
            return CompletableFuture.completedFuture(new ResolvedTarget(null, null, target.address()));
        }
        Player player = plugin.getServer().getPlayerExact(target.name());
        if (player != null) {
            InetAddress address = ipBan ? playerAddress(player) : null;
            if (ipBan && address == null) {
                return targetError("errors.address-unavailable", target.name());
            }
            return CompletableFuture.completedFuture(new ResolvedTarget(player.getUniqueId(), player.getName(), address));
        }
        if (action == Action.KICK || ipBan) {
            return targetError("notices.player-not-online", target.name());
        }
        if (action == Action.BAN || action == Action.TEMPBAN || action == Action.UNBAN) {
            return CompletableFuture.completedFuture(new ResolvedTarget(null, target.name(), null));
        }
        var candidates = action == Action.UNMUTE || action == Action.UNWARN
                ? repository.findRevocationTargets(target.name(), action.type, System.currentTimeMillis())
                : repository.findPlayersByName(target.name());
        return candidates.thenCompose(players -> {
            var eligible = includePending ? players
                    : players.stream().filter(playerInfo -> !playerInfo.awaitingFirstLogin()).toList();
            if (eligible.size() != 1) {
                return targetError(eligible.isEmpty() ? "errors.player-not-found" : "errors.ambiguous-player", target.name());
            }
            var known = eligible.getFirst();
            return CompletableFuture.completedFuture(new ResolvedTarget(known.uuid(), known.name(), null));
        });
    }

    private static CompletableFuture<ResolvedTarget> targetError(String key, String player) {
        return CompletableFuture.failedFuture(new TargetError(key, player));
    }

    private <T> void complete(CommandSender sender, CompletableFuture<T> operation, Consumer<T> success) {
        operation.whenComplete((result, failure) -> {
            if (!plugin.isEnabled()) return;
            try {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (failure == null) {
                        success.accept(result);
                    } else {
                        feedback(sender, failure);
                    }
                });
            } catch (IllegalPluginAccessException ex) {
                if (plugin.isEnabled()) {
                    plugin.getLogger().log(Level.WARNING, "Could not schedule moderation feedback", ex);
                }
            }
        });
    }

    private static Throwable unwrap(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    private void feedback(CommandSender sender, Throwable failure) {
        failure = unwrap(failure);
        if (failure instanceof TargetError error) {
            sender.sendMessage(messages.render(error.key, Map.of("player", error.player)));
        } else if (failure instanceof BanTargetException error) {
            String key = error.ambiguous() ? "errors.ambiguous-player" : "errors.player-not-found";
            sender.sendMessage(messages.render(key, Map.of("player", error.playerName())));
        } else if (failure instanceof PunishmentService.RuleViolation violation) {
            String key = switch (violation.conflict()) {
                case ALREADY_ACTIVE -> "errors.restriction-exists";
                case MISSING_WARNING -> "errors.warning-missing";
                case MISSING_RESTRICTION -> "errors.restriction-missing";
            };
            sender.sendMessage(messages.render(key, Map.of()));
        } else if (failure instanceof ArithmeticException) {
            sender.sendMessage(messages.render("errors.duration-overflow", Map.of()));
        } else {
            plugin.getLogger().log(Level.WARNING, "Moderation operation failed", failure);
            sender.sendMessage(messages.render("errors.storage-unavailable", Map.of()));
        }
    }

    private void announce(CommandSender sender, boolean silent, Punishment result) {
        var details = result.details();
        var notices = notices(messages, sender.getName(), silent, result, System.currentTimeMillis());
        var audit = notices.audit();
        var publicNotice = notices.broadcast();
        var server = plugin.getServer();
        var console = server.getConsoleSender();
        console.sendMessage(audit);
        if (!sender.equals(console)) {
            sender.sendMessage(audit);
        }
        Player target = details.targetUuid() == null ? null : server.getPlayer(details.targetUuid());
        if (target != null && notices.direct() != null) {
            target.sendMessage(notices.direct());
        }
        for (Player viewer : server.getOnlinePlayers()) {
            if (viewer.equals(sender)) {
                continue;
            }
            if (viewer.hasPermission("veto.audit")) {
                viewer.sendMessage(audit);
            } else if (publicNotice != null && !viewer.equals(target)) {
                viewer.sendMessage(publicNotice);
            }
        }
    }

    record Notices(Component audit, Component broadcast, Component direct) {}

    static Notices notices(Messages messages, String actor, boolean silent, Punishment result, long now) {
        var details = result.details();
        boolean revoked = result.revokedAt() != null;
        Long expiry = details.expiresAt();
        String label = HistoryView.label(result);
        var values = Map.of("target", details.targetName() == null ? "an address" : details.targetName(),
                "action", label,
                "duration", expiry == null ? "Permanent" : PunishmentListener.formatTime(expiry - details.createdAt()),
                "remaining", expiry == null ? "Permanent" : PunishmentListener.formatTime(expiry - now));
        var directValues = new java.util.HashMap<>(values);
        directValues.put("reason", details.reason());
        directValues.put("actor", actor);
        String verb = !revoked ? "Applied" : details.type() == Type.WARNING ? "Lifted" : "Revoked";
        directValues.put("action", verb + " " + label);
        directValues.put("mode", silent ? "Silent" : "Public");
        var auditValues = new java.util.HashMap<>(directValues);
        auditValues.put("id", PunishmentId.format(result.id()));
        var audit = messages.render("notices.audit", auditValues);
        if (!revoked && expiry != null && expiry <= now) {
            return new Notices(audit.append(Component.space()).append(messages.render("notices.duration-expired", auditValues)),
                    null, null);
        }
        Component timing = switch (details.type()) {
            case BAN, IP_BAN, MUTE -> revoked ? Component.empty()
                    : messages.render(expiry == null ? "notices.permanent" : "notices.temporary", values);
            case WARNING -> revoked || expiry == null ? Component.empty() : messages.render("notices.temporary", values);
            case KICK -> Component.empty();
        };
        String announcement = revoked ? "revoked" : switch (details.type()) {
            case BAN -> expiry == null ? "ban-applied" : "tempban-applied";
            case IP_BAN -> "ipban-applied";
            case MUTE -> expiry == null ? "mute-applied" : "tempmute-applied";
            case WARNING -> expiry == null ? "warn-applied" : "tempwarn-applied";
            case KICK -> "kick-applied";
        };
        String direct = switch (details.type()) {
            case MUTE -> revoked ? "unmuted" : "muted";
            case WARNING -> revoked ? "unwarned" : "warned";
            case BAN, IP_BAN -> revoked ? "unbanned" : null;
            case KICK -> null;
        };
        return new Notices(audit.append(timing), silent ? null : messages.render("notices." + announcement, values),
                direct == null ? null : messages.render("notices." + direct, directValues).append(timing));
    }

    private static String permission(String label) {
        return "veto." + label;
    }

    private record ResolvedTarget(UUID uuid, String name, InetAddress address) {}

    private static final class TargetError extends RuntimeException {
        private final String key;
        private final String player;

        private TargetError(String key, String player) {
            this.key = key;
            this.player = player;
        }
    }

    enum Action {
        BAN("ban", Type.BAN, false), TEMPBAN("tempban", Type.BAN, true),
        IPBAN("ipban", Type.IP_BAN, false), UNBAN("unban", Type.BAN, false),
        MUTE("mute", Type.MUTE, false), TEMPMUTE("tempmute", Type.MUTE, true),
        UNMUTE("unmute", Type.MUTE, false), WARN("warn", Type.WARNING, false),
        TEMPWARN("tempwarn", Type.WARNING, true), UNWARN("unwarn", Type.WARNING, false),
        KICK("kick", Type.KICK, false);

        final String label;
        final Type type;
        final boolean timed;

        Action(String label, Type type, boolean timed) {
            this.label = label;
            this.type = type;
            this.timed = timed;
        }

        boolean revokes() {
            return this == UNBAN || this == UNMUTE || this == UNWARN;
        }

        boolean supportsSilent() {
            return this == BAN || this == TEMPBAN || this == IPBAN || this == UNBAN;
        }

        boolean supportsSilentInMenu(ConfigLoader.Preset preset) {
            return supportsSilent() || preset == null && !revokes();
        }
    }
}
