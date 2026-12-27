package me.labagama.veto.command;

import com.google.common.net.InetAddresses;
import com.mojang.brigadier.LiteralMessage;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;

import java.net.InetAddress;
import java.time.Duration;
import java.util.regex.Pattern;

final class CommandArguments {
    private static final Pattern PLAYER_NAME = Pattern.compile("[a-zA-Z0-9_]{1,16}");
    private static final Pattern IPV4 = Pattern.compile("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
    private static final SimpleCommandExceptionType INVALID_TARGET =
            new SimpleCommandExceptionType(new LiteralMessage("Expected a valid player name."));
    private static final SimpleCommandExceptionType INVALID_ADDRESS_TARGET =
            new SimpleCommandExceptionType(new LiteralMessage("Expected a player name or an IPv4 or IPv6 literal."));
    private static final SimpleCommandExceptionType INVALID_DURATION =
            new SimpleCommandExceptionType(new LiteralMessage("Expected a positive duration such as 30m or 1d12h."));

    private CommandArguments() {}

    record Target(String name, InetAddress address) {}

    record TargetArgument(boolean allowsAddress) implements CustomArgumentType<Target, String> {
        @Override
        public Target parse(StringReader reader) throws CommandSyntaxException {
            int start = reader.getCursor();
            while (reader.canRead() && !Character.isWhitespace(reader.peek())) {
                reader.skip();
            }
            String token = reader.getString().substring(start, reader.getCursor());
            if (PLAYER_NAME.matcher(token).matches()) {
                return new Target(token, null);
            }
            if (allowsAddress && (IPV4.matcher(token).matches()
                    || (token.indexOf(':') >= 0 && token.indexOf('%') < 0 && !token.startsWith("[")))) {
                try {
                    return new Target(null, InetAddresses.forString(token));
                } catch (IllegalArgumentException ignored) {
                    // Invalid literals and hostnames must never reach address resolution.
                }
            }
            reader.setCursor(start);
            throw (allowsAddress ? INVALID_ADDRESS_TARGET : INVALID_TARGET).createWithContext(reader);
        }

        @Override
        public ArgumentType<String> getNativeType() {
            return StringArgumentType.word();
        }
    }

    static final class WarningIdArgument implements CustomArgumentType<Long, String> {
        private static final SimpleCommandExceptionType INVALID_ID =
                new SimpleCommandExceptionType(new LiteralMessage("Expected a warning ID such as #0005 or 5."));

        @Override
        public Long parse(StringReader reader) throws CommandSyntaxException {
            int start = reader.getCursor();
            if (reader.canRead() && reader.peek() == '#') reader.skip();
            int digits = reader.getCursor();
            while (reader.canRead() && reader.peek() >= '0' && reader.peek() <= '9') reader.skip();
            try {
                long id = Long.parseLong(reader.getString(), digits, reader.getCursor(), 10);
                if (id > 0) return id;
            } catch (NumberFormatException ignored) {
                // Missing or overflowing ID.
            }
            reader.setCursor(start);
            throw INVALID_ID.createWithContext(reader);
        }

        @Override
        public ArgumentType<String> getNativeType() {
            return StringArgumentType.greedyString();
        }
    }

    static final class DurationArgument implements CustomArgumentType<Duration, String> {
        @Override
        public Duration parse(StringReader reader) throws CommandSyntaxException {
            int start = reader.getCursor();
            try {
                return DurationParser.parse(reader.readUnquotedString());
            } catch (IllegalArgumentException ex) {
                reader.setCursor(start);
                throw INVALID_DURATION.createWithContext(reader);
            }
        }

        @Override
        public ArgumentType<String> getNativeType() {
            return StringArgumentType.word();
        }
    }
}
