package me.labagama.veto.config;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

import java.util.Map;
import java.util.Objects;

public final class Messages {
    private static final MiniMessage MINI_MESSAGE = MiniMessage.builder().strict(true).build();

    private final Map<String, String> templates;
    private final Map<String, TextColor> punishmentColors;

    Messages(Map<String, String> templates, Map<String, TextColor> punishmentColors) {
        this.templates = Map.copyOf(templates);
        this.punishmentColors = Map.copyOf(punishmentColors);
    }

    public TextColor punishmentColor(String action) {
        return Objects.requireNonNull(punishmentColors.get(action), action);
    }

    static void validate(String template) {
        MINI_MESSAGE.deserialize(template);
    }

    public Component render(String key, Map<String, String> values) {
        return render(key, values, TagResolver.empty());
    }

    public Component render(String key, Map<String, String> values, TagResolver tags) {
        String template = templates.get(key);
        if (template == null) {
            throw new IllegalArgumentException("Unknown message key " + key);
        }
        var resolver = TagResolver.builder().resolver(tags);
        values.forEach((name, value) -> resolver.resolver(Placeholder.unparsed(name, value)));
        return MINI_MESSAGE.deserialize(template, resolver.build());
    }
}
