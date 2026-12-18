package me.labagama.veto.command;

import java.time.Duration;
import java.util.regex.Pattern;

public final class DurationParser {
    private static final Pattern PART = Pattern.compile("([0-9]+)([smhdw])");
    private static final long[] UNIT_MILLIS = {1_000L, 60_000L, 3_600_000L, 86_400_000L, 604_800_000L};

    private DurationParser() {}

    public static Duration parse(String text) {
        var matcher = PART.matcher(text);
        int end = 0;
        int seen = 0;
        long total = 0;
        try {
            while (matcher.find()) {
                int unit = "smhdw".indexOf(matcher.group(2));
                int flag = 1 << unit;
                long amount = Long.parseLong(matcher.group(1));
                if (matcher.start() != end || amount == 0 || (seen & flag) != 0) {
                    throw new IllegalArgumentException("Expected positive, unrepeated duration units");
                }
                total = Math.addExact(total, Math.multiplyExact(amount, UNIT_MILLIS[unit]));
                seen |= flag;
                end = matcher.end();
            }
        } catch (ArithmeticException | NumberFormatException ex) {
            throw new IllegalArgumentException("Duration exceeds the supported range", ex);
        }
        if (total == 0 || end != text.length()) {
            throw new IllegalArgumentException("Expected a complete duration");
        }
        return Duration.ofMillis(total);
    }
}
