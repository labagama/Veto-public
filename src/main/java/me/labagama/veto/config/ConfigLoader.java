package me.labagama.veto.config;

import me.labagama.veto.command.DurationParser;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.ParsingException;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class ConfigLoader {
    private static final Pattern COMMAND = Pattern.compile("/[a-z0-9._-]+(?::[a-z0-9._-]+)?");
    private static final Pattern PRESET_ID = Pattern.compile("[a-z0-9_-]+");
    private static final Pattern ID_TAG = Pattern.compile("</?id[:>]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEGACY_ID = Pattern.compile("#(?=<id>)", Pattern.CASE_INSENSITIVE);
    private static final Pattern COLOR_TAG = Pattern.compile("<([a-z_]+|#[0-9a-f]{6})>", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNOWFLAKE = Pattern.compile("[1-9][0-9]{16,18}");

    private final Path directory;
    private final Function<String, InputStream> resources;
    private final Consumer<String> warning;

    public ConfigLoader(Path directory, Function<String, InputStream> resources, Consumer<String> warning) {
        this.directory = directory;
        this.resources = resources;
        this.warning = warning;
    }

    public Loaded load() throws IOException {
        Files.createDirectories(directory);
        return load(false);
    }

    public Loaded reload() throws IOException {
        return load(true);
    }

    private Loaded load(boolean reloading) throws IOException {
        var config = read("config.yml", reloading);
        var messages = messages(read("messages.yml", reloading));
        boolean webhookEnabled = setting(config, "webhook.enabled", value -> value instanceof Boolean enabled ? enabled : null);
        String webhookUrl = setting(config, "webhook.url", ConfigLoader::webhookUrl);
        if (webhookEnabled && webhookUrl.isBlank()) {
            warn("config.yml", "webhook.url", "an enabled webhook needs a URL. The webhook is disabled");
            webhookEnabled = false;
        }

        var bot = config.user().getConfigurationSection("bot");
        boolean botEnabled = bot != null && bot.getBoolean("enabled");
        String botToken = bot != null && bot.get("token") instanceof String token ? token : "";
        String botChannelId = bot == null ? "" : snowflake(bot.get("channel-id"), false);
        String botGuildId = bot == null ? "" : snowflake(bot.get("guild-id"), true);
        if (webhookEnabled && botEnabled) {
            warn("config.yml", "bot.enabled", "both Discord transports are enabled. The webhook takes priority");
        }
        if (botEnabled && botToken.isBlank()) {
            warning.accept(PlainTextComponentSerializer.plainText()
                    .serialize(messages.render("notices.bot-token-missing", Map.of())));
            botEnabled = false;
        }
        if (botEnabled && botChannelId == null) {
            warn("config.yml", "bot.channel-id", "expected a quoted 17–19 digit Discord channel ID. The bot is disabled");
            botEnabled = false;
        }
        if (botEnabled && botGuildId == null) {
            warn("config.yml", "bot.guild-id", "expected a quoted 17–19 digit Discord server ID. The bot is disabled");
            botEnabled = false;
        }

        int pageSize = positiveInt(config, "history.page-size");
        int maxPageSize = positiveInt(config, "history.max-page-size");
        if (pageSize > maxPageSize) {
            warn("config.yml", "history.page-size", pageSize + " exceeds history.max-page-size, using " + maxPageSize);
            pageSize = maxPageSize;
        }
        var settings = new Settings(
                setting(config, "mute.blocked-commands", ConfigLoader::commands),
                pageSize,
                reloading ? List.of() : legacyPresets(config), webhookEnabled, webhookUrl, botEnabled, botToken,
                Objects.requireNonNullElse(botChannelId, ""), Objects.requireNonNullElse(botGuildId, ""),
                maxPageSize, positiveInt(config, "login.timeout-seconds"),
                positiveInt(config, "webhook.timeout-seconds"), positiveInt(config, "webhook.retry-delay-seconds"),
                positiveInt(config, "bot.startup-timeout-seconds"));
        return new Loaded(settings, messages, config.user().getBoolean("force-text-mode", false),
                config.user().getBoolean("verified-player-heads", true));
    }

    private static String snowflake(Object value, boolean optional) {
        if (optional && (value == null || value instanceof String text && text.isBlank())) {
            return "";
        }
        return value instanceof String text && SNOWFLAKE.matcher(text).matches() ? text : null;
    }

    private YamlFiles read(String name, boolean reloading) throws IOException {
        byte[] bytes;
        try (var stream = resources.apply(name)) {
            if (stream == null) {
                throw new IOException("Missing bundled resource " + name);
            }
            bytes = stream.readAllBytes();
        }

        var defaults = new YamlConfiguration();
        try {
            defaults.loadFromString(new String(bytes, StandardCharsets.UTF_8));
        } catch (InvalidConfigurationException ex) {
            throw new IOException("Invalid bundled resource " + name, ex);
        }

        Path file = directory.resolve(name);
        if (!reloading && Files.notExists(file)) {
            try (var stream = new java.io.ByteArrayInputStream(bytes)) {
                Files.copy(stream, file);
            } catch (java.nio.file.FileAlreadyExistsException ignored) {
                // A file was installed concurrently. Load that copy.
            }
        }

        var user = new YamlConfiguration();
        try (var reader = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8)) {
            user.load(reader);
        } catch (InvalidConfigurationException ex) {
            if (reloading) {
                throw new IOException(name + " is invalid YAML.", ex);
            }
            warning.accept(name + " is invalid YAML. Using bundled defaults.");
            return new YamlFiles(defaults, defaults);
        } catch (IOException ex) {
            throw new IOException("Could not read " + name + ".", ex);
        }
        if (!reloading && addMissingDefaults(user, defaults)) {
            try {
                saveMergedYaml(file, user);
            } catch (IOException ex) {
                warning.accept("Could not save missing defaults to " + name + ". Using them in memory.");
            }
        }
        return new YamlFiles(user, defaults);
    }

    private static boolean addMissingDefaults(ConfigurationSection user, ConfigurationSection defaults) {
        boolean changed = false;
        var existing = user.getValues(false);
        for (var entry : defaults.getValues(false).entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (existing.containsKey(key)) {
                if (value instanceof ConfigurationSection defaultSection
                        && existing.get(key) instanceof ConfigurationSection userSection) {
                    changed |= addMissingDefaults(userSection, defaultSection);
                }
                continue;
            }
            if (value instanceof ConfigurationSection defaultSection) {
                addMissingDefaults(user.createSection(key), defaultSection);
            } else {
                user.set(key, value);
            }
            user.setComments(key, defaults.getComments(key));
            user.setInlineComments(key, defaults.getInlineComments(key));
            changed = true;
        }
        return changed;
    }

    private static void saveMergedYaml(Path file, YamlConfiguration user) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, user.saveToString(), StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private int positiveInt(YamlFiles files, String key) {
        if (!files.user().contains(key)) {
            return files.defaults().getInt(key);
        }
        return setting(files, key, value -> value instanceof Integer number && number > 0 ? number : null);
    }

    private <T> T setting(YamlFiles files, String key, Function<Object, T> validator) {
        T parsed = validator.apply(files.user().get(key));
        if (parsed != null) {
            return parsed;
        }
        warn("config.yml", key, "using the bundled default");
        return Objects.requireNonNull(validator.apply(files.defaults().get(key)), key);
    }

    private static List<String> commands(Object value) {
        if (!(value instanceof List<?> list)) {
            return null;
        }
        var commands = new ArrayList<String>();
        for (Object element : list) {
            if (!(element instanceof String label)) {
                return null;
            }
            String normalized = label.toLowerCase(Locale.ROOT);
            if (!COMMAND.matcher(normalized).matches()) {
                return null;
            }
            commands.add(normalized);
        }
        return List.copyOf(commands);
    }

    private static String webhookUrl(Object value) {
        if (!(value instanceof String text)) {
            return null;
        }
        if (text.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(text);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getUserInfo() == null && uri.getFragment() == null) {
                return text;
            }
        } catch (IllegalArgumentException ignored) {
            // The caller reports the key without logging the URL.
        }
        return null;
    }

    private List<Preset> legacyPresets(YamlFiles files) {
        // Only used to import older installations during the version 3 database upgrade.
        var user = files.user().getConfigurationSection("presets");
        if (user == null) return List.of();

        var presets = new ArrayList<Preset>();
        for (String id : user.getKeys(false)) {
            Preset preset = preset(id, user.getConfigurationSection(id));
            if (preset == null) {
                warn("config.yml", "presets." + id, "skipping the invalid preset");
            } else {
                presets.add(preset);
            }
        }
        return List.copyOf(presets);
    }

    private static Preset preset(String id, ConfigurationSection section) {
        if (section == null || !PRESET_ID.matcher(id).matches()) {
            return null;
        }
        if (!(section.get("label") instanceof String label) || label.isBlank()
                || !(section.get("reason") instanceof String reason) || reason.isBlank()
                || !(section.get("action") instanceof String actionName)) {
            return null;
        }
        PresetAction action;
        try {
            action = PresetAction.valueOf(actionName.toUpperCase(Locale.ROOT));
            Messages.validate(label);
        } catch (IllegalArgumentException | ParsingException ex) {
            return null;
        }

        Object durationValue = section.get("duration");
        if (action == PresetAction.TEMPBAN || action == PresetAction.TEMPMUTE || action == PresetAction.TEMPWARN) {
            if (!(durationValue instanceof String duration) || !validDuration(duration)) {
                return null;
            }
            return new Preset(id, label, action, reason, duration);
        }
        return durationValue == null ? new Preset(id, label, action, reason, null) : null;
    }

    private static boolean validDuration(String text) {
        try {
            DurationParser.parse(text);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private Messages messages(YamlFiles files) {
        Map<String, String> templates = new LinkedHashMap<>();
        Map<String, TextColor> colors = new LinkedHashMap<>();
        List<String> invalid = new ArrayList<>();
        for (var entry : files.defaults().getValues(true).entrySet()) {
            if (!(entry.getValue() instanceof String fallback)) {
                continue;
            }
            String key = entry.getKey();
            Object value = files.user().get(key);
            if (key.startsWith("colors.")) {
                TextColor color = messageColor(value);
                if (color == null) {
                    if (value != null) {
                        invalid.add(key);
                    }
                    color = Objects.requireNonNull(messageColor(fallback), key);
                }
                colors.put(key.substring("colors.".length()), color);
                continue;
            }
            Messages.validate(fallback);
            if (value instanceof String text && !text.isBlank()
                    && (!key.startsWith("notices.") || !ID_TAG.matcher(text).find() || ID_TAG.matcher(fallback).find())) {
                try {
                    Messages.validate(text);
                    // Upgrade unchanged plain dialog labels while preserving customized templates.
                    if ((key.startsWith("ui.") || key.startsWith("dialogs."))
                            && text.equals(fallback.replaceFirst("^<(gold|aqua|gray|yellow|green|red)>(.*)</\\1>$", "$2"))) {
                        text = fallback;
                    }
                    if (key.equals("ui.preset-invalid") && text.equals("<red>Check the name, reason "
                            + "(1–256 characters), duration and silent permission. YAML names are reserved.</red>")) {
                        text = fallback;
                    }
                    if (ID_TAG.matcher(fallback).find()) {
                        text = LEGACY_ID.matcher(text).replaceAll("");
                    }
                    if (key.equals("notices.warning-entry") && text.equals(fallback.replace("<type>", "Warning"))) {
                        text = fallback;
                    }
                    templates.put(key, text);
                    continue;
                } catch (ParsingException ignored) {
                    // Report the key and use the bundled template.
                }
            }
            if (value != null) {
                invalid.add(key);
            }
            templates.put(key, fallback);
        }
        if (!invalid.isEmpty()) {
            warn("messages.yml", String.join("] [", invalid), "invalid overrides, using bundled defaults");
        }
        return new Messages(templates, colors);
    }

    private static TextColor messageColor(Object value) {
        if (!(value instanceof String text)) {
            return null;
        }
        var matcher = COLOR_TAG.matcher(text.strip());
        if (!matcher.matches()) {
            return null;
        }
        String color = matcher.group(1).toLowerCase(Locale.ROOT);
        if (color.startsWith("#")) {
            return TextColor.fromHexString(color);
        }
        return NamedTextColor.NAMES.value(color.equals("purple") ? "light_purple" : color);
    }

    private void warn(String file, String key, String detail) {
        warning.accept(file + " [" + key + "] " + detail + ".");
    }

    private record YamlFiles(YamlConfiguration user, YamlConfiguration defaults) {}

    public record Loaded(Settings settings, Messages messages, boolean forceText, boolean verifiedHeads) {}

    public record Settings(List<String> blockedCommands, int historyPageSize, List<Preset> legacyPresets,
                           boolean webhookEnabled, String webhookUrl, boolean botEnabled, String botToken,
                           String botChannelId, String botGuildId, int historyMaxPageSize, int loginTimeoutSeconds,
                           int webhookTimeoutSeconds, int webhookRetryDelaySeconds, int botStartupTimeoutSeconds) {
        public Settings(List<String> blockedCommands, int historyPageSize, List<Preset> presets,
                        boolean webhookEnabled, String webhookUrl) {
            this(blockedCommands, historyPageSize, presets, webhookEnabled, webhookUrl, false, "", "", "", 100, 2, 5, 1, 30);
        }
    }

    public record Preset(String id, String label, PresetAction action, String reason, String duration,
                         boolean silent, String revision, String color) {
        public Preset(String id, String label, PresetAction action, String reason, String duration,
                      boolean silent, String revision) {
            this(id, label, action, reason, duration, silent, revision, "white");
        }

        public static TextColor parseColor(String input) {
            return messageColor("<" + input.strip() + ">");
        }

        public Preset(String id, String label, PresetAction action, String reason, String duration) {
            this(id, label, action, reason, duration, false, null);
        }
    }

    public enum PresetAction { BAN, TEMPBAN, MUTE, TEMPMUTE, WARN, TEMPWARN, KICK }
}
