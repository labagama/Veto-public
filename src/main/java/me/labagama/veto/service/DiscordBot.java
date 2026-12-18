package me.labagama.veto.service;

import me.labagama.veto.config.ConfigLoader.Settings;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.GatewayIntent;

import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public final class DiscordBot {
    private final CompletableFuture<JDA> client;
    private final CompletableFuture<TextChannel> channel;
    private final Consumer<String> warning;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong lastSuccessfulSend = new AtomicLong();
    private final AtomicLong lastFailureTime = new AtomicLong();

    public enum State { DISABLED, CONNECTING, CONNECTED, DISCONNECTED, FAILED }

    public record Status(State state, String username, String channelName, long lastSuccessfulSend, long lastFailureTime) {
        public static Status disabled() {
            return new Status(State.DISABLED, "", "", 0, 0);
        }
    }

    public Status status() {
        if (!channel.isDone()) {
            return new Status(State.CONNECTING, "", "", 0, 0);
        }
        if (channel.isCompletedExceptionally()) {
            return new Status(State.FAILED, "", "", 0, 0);
        }
        TextChannel target = channel.resultNow();
        JDA jda = target.getJDA();
        State state = jda.getStatus() == JDA.Status.CONNECTED ? State.CONNECTED : State.DISCONNECTED;
        return new Status(state, jda.getSelfUser().getName(), target.getName(),
                lastSuccessfulSend.get(), lastFailureTime.get());
    }

    public DiscordBot(Settings settings, Runnable connected, Runnable startupFailed, Consumer<String> warning) {
        this.warning = warning;
        var ready = new CompletableFuture<Void>();
        client = CompletableFuture.supplyAsync(() -> JDABuilder
                .createLight(settings.botToken(), EnumSet.noneOf(GatewayIntent.class))
                .setEnableShutdownHook(false)
                .addEventListeners(new ListenerAdapter() {
                    @Override
                    public void onReady(ReadyEvent event) {
                        ready.complete(null);
                    }

                    @Override
                    public void onShutdown(ShutdownEvent event) {
                        ready.completeExceptionally(new IllegalStateException("Discord disconnected during startup"));
                    }
                })
                .build());
        channel = client.thenCompose(jda -> ready.thenApply(ignored -> resolveChannel(jda, settings)))
                .orTimeout(settings.botStartupTimeoutSeconds(), TimeUnit.SECONDS);
        channel.whenComplete((textChannel, failure) -> {
            if (failure != null) {
                if (close()) {
                    startupFailed.run();
                }
            } else if (!closed.get()) {
                connected.run();
            }
        });
    }

    private static TextChannel resolveChannel(JDA jda, Settings settings) {
        var channel = jda.getTextChannelById(settings.botChannelId());
        if (channel == null || !settings.botGuildId().isEmpty() && !settings.botGuildId().equals(channel.getGuild().getId())
                || !channel.canTalk() || !channel.getGuild().getSelfMember().hasPermission(channel, Permission.MESSAGE_EMBED_LINKS)) {
            throw new IllegalStateException("The bot needs access to a text channel with Send Messages and Embed Links");
        }
        return channel;
    }

    public void send(Punishment punishment, String actorName) {
        if (closed.get()) {
            return;
        }
        channel.thenAcceptAsync(target -> {
            if (!closed.get()) {
                target.sendMessageEmbeds(DiscordPunishmentEmbed.create(punishment, actorName))
                        .setAllowedMentions(List.of())
                        .queue(ignored -> lastSuccessfulSend.accumulateAndGet(System.currentTimeMillis(), Math::max),
                                failure -> warnDeliveryFailure());
            }
        }).exceptionally(failure -> {
            if (!channel.isCompletedExceptionally()) {
                warnDeliveryFailure();
            }
            return null;
        });
    }

    private void warnDeliveryFailure() {
        if (!closed.get()) {
            lastFailureTime.accumulateAndGet(System.currentTimeMillis(), Math::max);
            warning.accept("Discord bot delivery failed.");
        }
    }

    public boolean isClosed() {
        return closed.get();
    }

    public void shutdown() {
        close();
    }

    private boolean close() {
        if (!closed.compareAndSet(false, true)) {
            return false;
        }
        channel.cancel(false);
        client.thenAcceptAsync(JDA::shutdownNow);
        return true;
    }
}
