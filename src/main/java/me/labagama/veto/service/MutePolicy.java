package me.labagama.veto.service;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class MutePolicy {
    private final Set<String> blockedLabels;

    public MutePolicy(Collection<String> blockedCommands, Map<String, String[]> aliases) {
        var labels = new HashSet<String>();
        blockedCommands.forEach(command -> labels.add(label(command.substring(1))));
        boolean changed;
        do {
            changed = false;
            // Vanilla Brigadier redirects are absent from Bukkit's commands.yml aliases.
            if (labels.contains("msg")) changed |= labels.addAll(Set.of("tell", "w"));
            if (labels.contains("minecraft:msg")) changed |= labels.addAll(Set.of("minecraft:tell", "minecraft:w"));
            for (var entry : aliases.entrySet()) {
                for (String expansion : entry.getValue()) {
                    String command = expansion.stripLeading();
                    String target = label(command.startsWith("/") ? command.substring(1) : command);
                    if (matches(labels, target)) {
                        changed |= labels.add(label(entry.getKey()));
                    }
                }
            }
        } while (changed);
        blockedLabels = Set.copyOf(labels);
    }

    public boolean blocks(String command) {
        return command.startsWith("/") && matches(blockedLabels, label(command.substring(1)));
    }

    private static String label(String command) {
        int end = 0;
        while (end < command.length() && !Character.isWhitespace(command.charAt(end))) {
            end++;
        }
        return command.substring(0, end).toLowerCase(Locale.ROOT);
    }

    private static boolean matches(Set<String> labels, String label) {
        int namespace = label.indexOf(':');
        return labels.contains(label)
                || (namespace > 0 && labels.contains(label.substring(namespace + 1)));
    }
}
