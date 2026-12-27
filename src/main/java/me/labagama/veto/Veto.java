package me.labagama.veto;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import me.labagama.veto.command.DatabaseCommands;
import me.labagama.veto.command.ModerationCommands;
import me.labagama.veto.config.ConfigLoader;
import me.labagama.veto.dialog.PunishDialog;
import me.labagama.veto.service.DiscordBot;
import me.labagama.veto.service.DiscordWebhook;
import me.labagama.veto.service.PunishmentListener;
import me.labagama.veto.service.PunishmentService;
import me.labagama.veto.storage.SQLiteRepository;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.logging.Level;

public final class Veto extends JavaPlugin {
    private static final BiConsumer<Punishment, String> NO_NOTIFICATIONS = (punishment, actorName) -> {};

    private ConfigLoader configLoader;
    private ConfigLoader.Loaded configuration;
    private SQLiteRepository repository;
    private volatile DiscordWebhook webhook;
    private DiscordBot bot;
    private volatile BiConsumer<Punishment, String> discordSender = NO_NOTIFICATIONS;
    private PunishmentListener listener;
    private PunishDialog dialog;
    private ModerationCommands commands;
    private DatabaseCommands databaseCommands;
    private CompletableFuture<Void> reloadTail = CompletableFuture.completedFuture(null);
    private final CountDownLatch storageClosed = new CountDownLatch(1);
    private final Thread shutdownHook = new Thread(this::awaitStorageClose, "Veto-SQLite-shutdown");

    @Override
    public void onEnable() {
        var directory = getDataFolder().toPath();
        configLoader = new ConfigLoader(directory, this::getResource, getLogger()::warning);
        try {
            configuration = configLoader.load();
        } catch (IOException ex) {
            getLogger().log(Level.SEVERE, "Could not load Veto configuration", ex);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        repository = new SQLiteRepository(directory.resolve("veto.db"), configuration.settings().legacyPresets());
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        repository.setHistoryMaxPageSize(configuration.settings().historyMaxPageSize());
        webhook = new DiscordWebhook(configuration.settings(), getLogger()::warning);
        configureDiscordBot(null, configuration);
        dialog = new PunishDialog(this, configuration);
        listener = new PunishmentListener(this, repository, configuration, this::notifyDiscord, dialog);
        getServer().getPluginManager().registerEvents(listener, this);
        getServer().getPluginManager().registerEvents(dialog, this);
        commands = new ModerationCommands(this, repository, listener.service(), configuration, dialog);
        databaseCommands = new DatabaseCommands(this, repository, configuration.messages());
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            commands.register(event.registrar());
            databaseCommands.register(event.registrar(), commands.statusNode(() -> webhook,
                            () -> bot == null ? DiscordBot.Status.disabled() : bot.status()),
                    commands.reloadNode(this::reloadConfigAsync), commands.uiNode());
        });
        repository.ready().whenComplete((ignored, failure) -> {
            if (failure != null) {
                getLogger().log(Level.SEVERE, "Could not initialize Veto storage", failure);
            }
        });
    }

    public synchronized CompletableFuture<Void> reloadConfigAsync() {
        reloadTail = reloadTail.handleAsync((ignored, previousFailure) -> {
            try {
                return configLoader.reload();
            } catch (IOException ex) {
                throw new CompletionException(ex);
            }
        }).handleAsync((loaded, failure) -> {
            if (failure != null) {
                throw new CompletionException(failure);
            }
            applyConfiguration(loaded);
            return null;
        }, task -> getServer().getScheduler().runTask(this, task));
        return reloadTail.copy();
    }

    private void applyConfiguration(ConfigLoader.Loaded loaded) {
        var before = configuration.settings();
        var after = loaded.settings();
        var previousWebhook = webhook;
        var replacement = before.webhookEnabled() != after.webhookEnabled()
                || !before.webhookUrl().equals(after.webhookUrl())
                || before.webhookTimeoutSeconds() != after.webhookTimeoutSeconds()
                || before.webhookRetryDelaySeconds() != after.webhookRetryDelaySeconds()
                ? new DiscordWebhook(after, getLogger()::warning)
                : previousWebhook;

        repository.setHistoryMaxPageSize(after.historyMaxPageSize());
        listener.updateConfiguration(loaded);
        dialog.updateConfiguration(loaded);
        commands.updateConfiguration(loaded);
        databaseCommands.updateMessages(loaded.messages());
        configuration = loaded;
        webhook = replacement;
        configureDiscordBot(before, loaded);
        if (previousWebhook != replacement) {
            previousWebhook.shutdown();
        }
    }

    private void configureDiscordBot(ConfigLoader.Settings before, ConfigLoader.Loaded loaded) {
        var after = loaded.settings();
        var previousBot = bot;
        if (webhook.isEnabled() || !after.botEnabled()) {
            bot = null;
            if (previousBot != null && !previousBot.isClosed()) {
                logBotNotice(loaded, Level.INFO, "notices.bot-disabled", Map.of());
            }
        } else if (previousBot == null || previousBot.isClosed()
                || before.botStartupTimeoutSeconds() != after.botStartupTimeoutSeconds()
                || !before.botToken().equals(after.botToken())
                || !before.botChannelId().equals(after.botChannelId())
                || !before.botGuildId().equals(after.botGuildId())) {
            bot = new DiscordBot(after,
                    () -> logBotNotice(loaded, Level.INFO, "notices.bot-enabled", Map.of()),
                    () -> logBotNotice(loaded, Level.WARNING, "notices.bot-failed",
                            Map.of("error", "Check the bot credentials, channel, and permissions.")),
                    getLogger()::warning);
        }
        if (webhook.isEnabled()) {
            webhook.refreshIdentity();
            discordSender = webhook::send;
        } else {
            discordSender = bot == null ? NO_NOTIFICATIONS : bot::send;
        }
        if (previousBot != null && previousBot != bot) {
            previousBot.shutdown();
        }
    }

    private void notifyDiscord(Punishment punishment) {
        var sender = discordSender;
        if (sender == NO_NOTIFICATIONS) {
            return;
        }
        String actor = punishment.revokedAt() == null ? punishment.details().actor() : punishment.revokedBy();
        if (actor == null || SQLiteRepository.CONSOLE.equals(actor)) {
            sender.accept(punishment, null);
            return;
        }
        repository.findPlayerName(actor).whenComplete((name, failure) -> {
            if (failure != null) {
                getLogger().log(Level.WARNING, "Could not look up the Discord notification actor", failure);
            }
            sender.accept(punishment, failure == null ? name.orElse(null) : null);
        });
    }

    private void logBotNotice(ConfigLoader.Loaded loaded, Level level, String key, Map<String, String> values) {
        var component = loaded.messages().render(key, values);
        getLogger().log(level, PlainTextComponentSerializer.plainText().serialize(component));
    }

    // Paper calls System.exit after saving worlds. Only this JVM hook waits for SQLite.
    private void awaitStorageClose() {
        try {
            if (!storageClosed.await(5, TimeUnit.SECONDS)) {
                getLogger().warning("Timed out waiting for Veto storage to close. Some changes may not have been saved.");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void onDisable() {
        if (dialog != null) dialog.clear();
        discordSender = NO_NOTIFICATIONS;
        if (bot != null) {
            bot.shutdown();
        }
        if (databaseCommands != null) {
            databaseCommands.shutdown();
        }
        if (webhook != null) {
            webhook.shutdown();
        }
        if (repository != null) {
            // Paper closes the plugin JAR when onDisable returns. Resolve the nested
            // types that queued lookups and writes may still need for the first time.
            SQLiteRepository.class.getNestMembers();
            PunishmentService.class.getNestMembers();
            ModerationCommands.class.getNestMembers();
            var closing = listener == null ? repository.closeAsync() : listener.service().closeAsync();
            closing.whenComplete((ignored, failure) -> {
                storageClosed.countDown();
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ignoredShutdown) {
                    // The JVM has already started running shutdown hooks.
                }
                if (failure != null) {
                    getLogger().log(Level.SEVERE, "Could not close Veto storage", failure);
                }
            });
        }
    }
}
