package me.labagama.veto.service;

import me.labagama.veto.config.ConfigLoader.Settings;
import me.labagama.veto.storage.SQLiteRepository.Punishment;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public final class DiscordWebhook {
    private final URI endpoint;
    private final String maskedUrl;
    private final HttpClient client;
    private final Duration timeout;
    private final long fallbackDelayMillis;
    private final Consumer<String> warning;
    private final AtomicLong retryAt = new AtomicLong();
    private final AtomicLong lastSuccessfulSend = new AtomicLong();
    private final AtomicLong lastFailureTime = new AtomicLong();
    private volatile boolean closed;
    private volatile Identity identity;

    public record Identity(String name, String channelId) {}

    public Identity identity() {
        return identity;
    }

    public CompletableFuture<Void> refreshIdentity() {
        if (closed || endpoint == null || !isDiscordWebhook(endpoint)) {
            return CompletableFuture.completedFuture(null);
        }
        return fetchIdentity(endpoint);
    }

    private static boolean isDiscordWebhook(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme())
                && ("discord.com".equalsIgnoreCase(uri.getHost()) || "discordapp.com".equalsIgnoreCase(uri.getHost()))
                && uri.getRawPath().matches("/api/(v[0-9]+/)?webhooks/[0-9]+/[A-Za-z0-9._-]+/?");
    }

    CompletableFuture<Void> fetchIdentity(URI uri) {
        var request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenAcceptAsync(response -> {
                    if (response.statusCode() == 200 && !closed) {
                        var data = DataObject.fromJson(response.body());
                        identity = new Identity(data.getString("name", ""), data.getString("channel_id", ""));
                    }
                }).exceptionally(failure -> null);
    }

    public DiscordWebhook(Settings settings, Consumer<String> warning) {
        this(settings.webhookEnabled(), settings.webhookUrl(), Duration.ofSeconds(settings.webhookTimeoutSeconds()),
                TimeUnit.SECONDS.toMillis(settings.webhookRetryDelaySeconds()), warning);
    }

    DiscordWebhook(boolean enabled, String url, Duration timeout, Consumer<String> warning) {
        this(enabled, url, timeout, 1_000L, warning);
    }

    private DiscordWebhook(boolean enabled, String url, Duration timeout, long fallbackDelayMillis, Consumer<String> warning) {
        this.fallbackDelayMillis = fallbackDelayMillis;
        URI configuredUrl = url.isBlank() ? null : URI.create(url);
        endpoint = enabled ? configuredUrl : null;
        maskedUrl = configuredUrl == null ? "" : maskUrl(configuredUrl);
        client = endpoint == null ? null : HttpClient.newBuilder().connectTimeout(timeout).build();
        this.timeout = timeout;
        this.warning = warning;
    }

    private static String maskUrl(URI url) {
        String port = url.getPort() < 0 ? "" : ":" + url.getPort();
        String path = url.getRawPath().startsWith("/api/webhooks/") ? "/api/webhooks/" : "/";
        return url.getScheme() + "://" + url.getHost() + port + path + "****";
    }

    public boolean isEnabled() {
        return endpoint != null;
    }

    public String getMaskedUrl() {
        return maskedUrl;
    }

    public long lastSuccessfulSend() {
        return lastSuccessfulSend.get();
    }

    public long lastFailureTime() {
        return lastFailureTime.get();
    }

    public CompletableFuture<Void> send(Punishment punishment) {
        return send(punishment, null);
    }

    public CompletableFuture<Void> send(Punishment punishment, String actorName) {
        if (endpoint == null || closed) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.completedFuture(punishment)
                .thenComposeAsync(entry -> deliver(entry, actorName))
                .exceptionally(failure -> {
                    if (!closed) {
                        lastFailureTime.accumulateAndGet(System.currentTimeMillis(), Math::max);
                        warning.accept("Discord webhook request failed or timed out.");
                    }
                    return null;
                });
    }

    private CompletableFuture<Void> deliver(Punishment punishment, String actorName) {
        if (closed || System.currentTimeMillis() < retryAt.get()) {
            return CompletableFuture.completedFuture(null);
        }
        var request = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload(punishment, actorName)))
                .build();
        var requestResult = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        return requestResult.copy().orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((response, failure) -> {
                    if (failure != null) {
                        requestResult.cancel(true);
                    }
                })
                .thenAccept(this::handleResponse);
    }

    private void handleResponse(HttpResponse<Void> response) {
        int status = response.statusCode();
        long now = System.currentTimeMillis();
        if (status >= 200 && status < 300) {
            lastSuccessfulSend.accumulateAndGet(now, Math::max);
            return;
        }
        lastFailureTime.accumulateAndGet(now, Math::max);
        if (status == 429) {
            long delay = retryDelayMillis(response.headers().firstValue("Retry-After").orElse(""), fallbackDelayMillis);
            retryAt.accumulateAndGet(now + delay, Math::max);
            warning.accept("Discord webhook rate limited delivery. Notifications are paused for the cooldown.");
        } else {
            warning.accept("Discord webhook delivery failed with HTTP " + status + ".");
        }
    }

    static long retryDelayMillis(String value, long fallbackDelayMillis) {
        try {
            double seconds = Double.parseDouble(value);
            if (Double.isFinite(seconds) && seconds >= 0) {
                return (long) Math.ceil(Math.min(seconds, 86_400) * 1_000);
            }
        } catch (NumberFormatException ignored) {
            // Discord normally supplies a delay in seconds.
        }
        return fallbackDelayMillis;
    }

    private static String payload(Punishment punishment, String actorName) {
        var embed = DiscordPunishmentEmbed.create(punishment, actorName).toData();
        return DataObject.empty()
                .put("embeds", DataArray.empty().add(embed))
                .put("allowed_mentions", DataObject.empty().put("parse", DataArray.empty()))
                .toString();
    }

    public void shutdown() {
        closed = true;
        if (client != null) {
            client.shutdownNow();
        }
    }
}
