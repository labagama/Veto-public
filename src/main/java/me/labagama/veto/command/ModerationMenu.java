package me.labagama.veto.command;

import me.labagama.veto.command.ModerationCommands.Action;
import me.labagama.veto.config.ConfigLoader.Preset;
import me.labagama.veto.config.ConfigLoader.PresetAction;
import me.labagama.veto.storage.PresetStore;
import me.labagama.veto.config.Messages;
import me.labagama.veto.config.PunishmentId;
import me.labagama.veto.dialog.PunishDialog;
import me.labagama.veto.dialog.PunishDialog.Screen;
import me.labagama.veto.service.PunishmentListener;
import me.labagama.veto.storage.SQLiteRepository;
import me.labagama.veto.storage.SQLiteRepository.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

final class ModerationMenu {
    static final int SIZE = 6;
    private static final String MENU = "veto.punish";
    private static final String GLOBAL = "veto.punishments";
    private final Player viewer;
    private final SQLiteRepository db;
    private final PunishDialog ui;
    private final Messages messages;
    private final Execution execute;

    interface Execution {
        void run(Player actor, Request request, Runnable refresh);
    }

    record Request(KnownPlayer target, Action action, String reason, Duration duration, boolean silent,
                   Preset preset, Long expectedId, Player live) {}

    ModerationMenu(Player viewer, SQLiteRepository db, PunishDialog ui, Messages messages,
                   Execution execute) {
        this.viewer = viewer;
        this.db = db;
        this.ui = ui;
        this.messages = messages;
        this.execute = execute;
    }

    private Component text(String key) {
        return messages.render("ui." + key, Map.of());
    }

    private boolean has(String permission) {
        return viewer.hasPermission(permission);
    }

    private boolean permitted(String permission) {
        return has(permission) && (permission.equals(GLOBAL) || has(MENU));
    }

    private Screen open() {
        return ui.open(viewer, false);
    }

    private <T> void load(Screen screen, String permission, CompletableFuture<T> query, Consumer<T> success) {
        query.whenComplete((result, error) -> ui.schedule(viewer, () -> {
            if (!screen.current()) return;
            if (!permitted(permission)) viewer.sendMessage(text("denied"));
            else if (error != null) viewer.sendMessage(messages.render("errors.storage-unavailable", Map.of()));
            else {
                success.accept(result);
                return;
            }
            screen.close();
        }));
    }

    private void end(Screen screen, Component title, Runnable back, int columns) {
        if (back != null) screen.button(text("back"), true, back);
        screen.button(text("close"), true, screen::close);
        screen.show(title, columns);
    }

    private void pages(Screen screen, int page, boolean next, IntConsumer go) {
        pageControls(screen, page, next, go, false);
    }

    private void pageControls(Screen screen, int page, boolean next, IntConsumer go, boolean afterRows) {
        var label = messages.render("ui.page", Map.of("page", Integer.toString(page)));
        if (afterRows) screen.actionLabel(label);
        else screen.line(label);
        if (page > 1) screen.button(text("previous"), true, () -> go.accept(page - 1));
        if (next) screen.button(text("next"), true, () -> go.accept(page + 1));
    }

    void home() {
        if (!has(MENU)) return;
        var screen = open();
        screen.button(text("online"), true, () -> directory(true, "", 1));
        screen.button(text("known"), true, () -> directory(false, "", 1));
        screen.button(text("active"), has(GLOBAL), () -> active(Filter.ALL, 1));
        if (has("veto.preset.create") || canBrowsePresets()) {
            screen.button(text("manage"), true, () -> manage(1));
        }
        end(screen, text("home"), null, 2);
    }

    private Player visible(UUID id) {
        var player = viewer.getServer().getPlayer(id);
        return player != null && viewer.canSee(player) ? player : null;
    }

    void lookup(String name) {
        if (!has(MENU)) return;
        load(open(), MENU, db.findPlayersByName(name), matches -> {
            var candidates = new HashMap<UUID, KnownPlayer>();
            for (var match : matches) candidates.put(match.uuid(), match);
            var live = viewer.getServer().getPlayerExact(name);
            if (live != null && viewer.canSee(live)) candidates.put(live.getUniqueId(), known(live));
            if (candidates.size() == 1) overview(candidates.values().iterator().next(), this::home);
            else {
                viewer.sendMessage(messages.render(candidates.isEmpty() ? "errors.player-not-found"
                        : "errors.ambiguous-player", Map.of("player", name)));
                directory(false, name, 1);
            }
        });
    }

    private static KnownPlayer known(Player player) {
        return new KnownPlayer(player.getUniqueId(), player.getName(), 0);
    }

    private void directory(boolean online, String prefix, int page) {
        if (!has(MENU)) return;
        var screen = open();
        Runnable here = () -> directory(online, prefix, page);
        Consumer<String> search = value -> directory(online, value.strip(), 1);
        screen.field("search", text("search"), prefix, search);
        screen.submit(text("search-button"), true, 90, fields -> search.accept(fields.getOrDefault("search", prefix)));
        screen.submit(text("clear"), true, 90, fields -> search.accept(""));
        Consumer<List<DirectoryEntry>> display = entries -> {
            if (entries.isEmpty()) screen.line(text("empty"));
            for (var entry : entries.stream().limit(SIZE).toList()) {
                var player = entry.player();
                String name = player.name();
                if (entry.duplicate()) name += " · " + player.uuid().toString().substring(0, 8);
                Component label = Component.text(name, NamedTextColor.WHITE);
                if (player.awaitingFirstLogin()) label = label.append(text("provisional"));
                else label = screen.playerLabel(player.uuid(), label);
                screen.button(label, true, () -> overview(player, here));
            }
            pages(screen, page, entries.size() > SIZE, n -> directory(online, prefix, n));
            end(screen, text(online ? "online" : "known"), this::home, 2);
        };
        if (online) {
            display.accept(viewer.getServer().getOnlinePlayers().stream().filter(viewer::canSee)
                    .map(ModerationMenu::known).filter(p -> p.name().regionMatches(true, 0, prefix, 0, prefix.length()))
                    .sorted(Comparator.comparing(KnownPlayer::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(p -> p.uuid().toString()))
                    .skip((page - 1L) * SIZE).limit(SIZE + 1)
                    .map(p -> new DirectoryEntry(p, false)).toList());
        } else load(screen, MENU, db.directory(prefix, page, SIZE), display);
    }

    private void overview(KnownPlayer target, Runnable back) {
        if (!has(MENU)) return;
        var screen = open();
        long now = System.currentTimeMillis();
        load(screen, MENU, db.summary(target.uuid(), now), summary -> {
            if (target.awaitingFirstLogin()) screen.line(text("readonly"));
            if (summary.restrictions().isEmpty()) screen.line(text("free"));
            for (var restriction : summary.restrictions()) screen.line(row(messages, restriction, now));
            if (has("veto.warnings")) screen.line(messages.render("ui.counts", Map.of(
                    "total", String.valueOf(summary.warnings()), "seen", String.valueOf(summary.acknowledged()))));
            Runnable here = () -> overview(target, back);
            if (!target.awaitingFirstLogin()) {
                screen.button(text("presets"), true, () -> presets(target, here, 1));
                screen.button(text("custom"), true, () -> custom(target, summary, here));
            }
            screen.button(text("warnings"), has("veto.warnings"), () -> records(target, true, 1, here));
            screen.button(text("history"), has("veto.history"), () -> records(target, false, 1, here));
            end(screen, messages.render("dialogs.punish-title", Map.of("player", target.name())), back, 2);
        });
    }

    private void records(KnownPlayer target, boolean warnings, int page, Runnable back) {
        String permission = warnings ? "veto.warnings" : "veto.history";
        if (!permitted(permission)) return;
        var screen = open();
        long now = System.currentTimeMillis();
        load(screen, permission, warnings ? db.warningPage(target.uuid(), page, SIZE)
                : db.historyPage(target.uuid(), page, SIZE), rows -> {
            Runnable here = () -> records(target, warnings, page, back);
            if (rows.entries().isEmpty()) screen.line(text("empty"));
            for (var entry : rows.entries()) {
                screen.button(row(messages, entry, now), true, () -> {
                    if (!permitted(permission)) return;
                    var detail = open();
                    detail.line(row(messages, entry, now));
                    detail.line(details(messages, entry, rows));
                    liftButton(detail, target, entry, here);
                    end(detail, text(warnings ? "warnings" : "history"), here, 2);
                });
            }
            pageControls(screen, page, rows.hasNext(), n -> records(target, warnings, n, back), true);
            end(screen, text(warnings ? "warnings" : "history").append(Component.text(" · " + target.name())), back, 1);
        });
    }

    static Component title(Messages messages, Filter filter, int page) {
        return messages.render("ui.list", Map.of("filter", filter.name().toLowerCase(Locale.ROOT),
                "page", Integer.toString(page)));
    }

    static Component row(Messages messages, Punishment entry, long now) {
        var d = entry.details();
        String id = PunishmentId.format(entry.id());
        var line = messages.render("ui.row", Map.of("id", id, "type", HistoryView.label(entry),
                "target", d.targetUuid() == null || d.targetName() == null ? "" : d.targetName()));
        if (entry.revokedAt() != null || d.type() == Type.WARNING || d.type() == Type.KICK
                || d.expiresAt() != null && d.expiresAt() <= now) {
            return line.append(new HistoryView(messages).status(entry, now));
        }
        return line.append(d.expiresAt() == null ? messages.render("ui.permanent", Map.of())
                : Component.text(PunishmentListener.formatTime(d.expiresAt() - now)));
    }

    static Component details(Messages messages, Punishment entry, HistoryPage rows) {
        var d = entry.details();
        var result = messages.render("hover.history-entry", Map.of("actor", rows.actorName(d.actor()),
                "created", time(d.createdAt()), "reason", d.reason()));
        if (d.expiresAt() != null) result = result.append(Component.newline()).append(
                messages.render("hover.history-expiry", Map.of("expires", time(d.expiresAt()))));
        if (entry.revokedAt() != null) result = result.append(Component.newline()).append(
                messages.render("hover.history-revocation", Map.of("revoked", time(entry.revokedAt()),
                        "actor", rows.actorName(entry.revokedBy()))));
        if (entry.acknowledgedAt() != null) result = result.append(Component.newline()).append(
                messages.render("hover.history-acknowledgment", Map.of("acknowledged", time(entry.acknowledgedAt()))));
        return result;
    }

    private static String time(long millis) {
        return Instant.ofEpochMilli(millis).toString();
    }

    void active(Filter filter, int page) {
        if (!has(GLOBAL)) return;
        var screen = open();
        long now = System.currentTimeMillis();
        load(screen, GLOBAL, db.activePage(filter, now, page, SIZE), rows -> {
            Runnable here = () -> active(filter, page);
            if (rows.entries().isEmpty()) {
                screen.line(text("empty"));
                if (page > 1) screen.button(text("first"), true, () -> active(filter, 1));
            }
            for (var entry : rows.entries()) {
                screen.button(row(messages, entry, now), true, () -> activeDetails(entry.id(), rows, here));
            }
            pageControls(screen, page, rows.hasNext(), n -> active(filter, n), true);
            for (var option : Filter.values()) {
                screen.button(text(option.name().toLowerCase(Locale.ROOT)), true, () -> active(option, 1));
            }
            end(screen, title(messages, filter, page), has(MENU) ? this::home : null, 1);
        });
    }

    static boolean activeAt(Punishment entry, long now) {
        if (entry.revokedAt() != null) return false;
        var d = entry.details();
        return switch (d.type()) {
            case WARNING -> entry.acknowledgedAt() == null && (d.expiresAt() == null || d.expiresAt() > now);
            case KICK -> false;
            default -> d.expiresAt() == null || d.expiresAt() > now;
        };
    }

    private void activeDetails(long id, HistoryPage rows, Runnable back) {
        if (!has(GLOBAL)) return;
        var screen = open();
        load(screen, GLOBAL, db.findById(id), found -> {
            long now = System.currentTimeMillis();
            if (found.isEmpty() || !activeAt(found.get(), now)) {
                screen.line(text("changed"));
                end(screen, text("active"), back, 2);
                return;
            }
            var entry = found.get();
            screen.line(row(messages, entry, now));
            screen.line(details(messages, entry, rows));
            UUID uuid = entry.details().targetUuid();
            Runnable finish = () -> end(screen, text("active"), back, 2);
            if (uuid == null) {
                finish.run();
                return;
            }
            load(screen, GLOBAL, db.findPlayerName(uuid.toString()), name -> {
                name.ifPresent(value -> {
                    var target = new KnownPlayer(uuid, value, 0);
                    screen.button(text("overview"), has(MENU), () -> overview(target, () -> activeDetails(id, rows, back)));
                    liftButton(screen, target, entry, back);
                });
                finish.run();
            });
        });
    }

    private void liftButton(Screen screen, KnownPlayer target, Punishment entry, Runnable back) {
        if (entry.details().type() != Type.WARNING || entry.revokedAt() != null || target.awaitingFirstLogin()
                || entry.details().expiresAt() != null && entry.details().expiresAt() <= System.currentTimeMillis()) return;
        screen.button(text("unwarn"), allowed(Action.UNWARN), () ->
                new Draft(target, Action.UNWARN, null, entry.id(), null, back, back).review(null, null, false));
    }

    private boolean allowed(Action action) {
        return has(MENU) && has("veto." + action.label);
    }

    private boolean canBrowsePresets() {
        return has("veto.preset.list") || has("veto.preset.edit") || has("veto.preset.delete");
    }

    private void manage(int page) {
        if (!has(MENU)) return;
        var screen = open();
        if (has("veto.preset.create")) {
            screen.button(text("create"), true, () -> chooseType(null, () -> manage(page)));
        }
        if (!canBrowsePresets()) {
            end(screen, text("manage"), this::home, 1);
            return;
        }
        load(screen, MENU, new PresetStore(db).list(), items -> {
            if (!canBrowsePresets()) return;
            if (page > 1 && items.size() <= (page - 1) * SIZE) {
                manage(1);
                return;
            }
            for (var item : items.stream().skip((page - 1L) * SIZE).limit(SIZE).toList()) {
                screen.button(Component.text(item.id(), Preset.parseColor(item.color())), true, () -> inspect(item, page));
            }
            pages(screen, page, items.size() > page * SIZE, n -> manage(n));
            end(screen, text("manage"), this::home, 2);
        });
    }

    private void inspect(Preset item, int page) {
        if (!has(MENU) || !canBrowsePresets()) return;
        var screen = open();
        screen.line(PresetCommands.detail(messages, item));
        screen.button(text("edit"), has("veto.preset.edit"), () -> chooseType(item, () -> manage(page)));
        screen.button(text("preset-delete"), has("veto.preset.delete"), () -> {
            if (!permitted("veto.preset.delete")) return;
            var confirm = open();
            confirm.line(PresetCommands.detail(messages, item));
            confirm.button(text("preset-confirm"), true, () -> {
                if (!permitted("veto.preset.delete")) return;
                load(open(), "veto.preset.delete", new PresetStore(db).delete(item), ok -> {
                    viewer.sendMessage(text(ok ? "preset-deleted" : "preset-conflict"));
                    manage(page);
                });
            });
            end(confirm, text("preset-delete"), () -> inspect(item, page), 1);
        });
        end(screen, Component.text(item.id(), Preset.parseColor(item.color())), () -> manage(page), 2);
    }

    private void chooseType(Preset item, Runnable back) {
        if (!permitted(item == null ? "veto.preset.create" : "veto.preset.edit")) return;
        var screen = open();
        if (item != null) screen.line(PresetCommands.detail(messages, item));
        for (var type : PresetAction.values()) {
            Action action = Action.valueOf(type.name());
            screen.button(text(action.label), true, () -> {
                var form = item == null ? new PresetForm("", "white", "", "", false)
                        : new PresetForm(item.id(), item.color(), item.reason(), Objects.toString(item.duration(), ""),
                                item.silent() && action.supportsSilent() && has("veto.silent"));
                presetForm(item, action, form, back, false);
            });
        }
        end(screen, text(item == null ? "create" : "edit"), back, 2);
    }

    private record PresetForm(String name, String color, String reason, String duration, boolean silent) {
        PresetForm update(Map<String, String> fields, boolean visibility) {
            return new PresetForm(fields.getOrDefault("name", name), fields.getOrDefault("colour", color),
                    fields.getOrDefault("reason", reason),
                    fields.getOrDefault("duration", duration), visibility);
        }
    }

    private void presetForm(Preset old, Action action, PresetForm form, Runnable back, boolean invalid) {
        String permission = old == null ? "veto.preset.create" : "veto.preset.edit";
        if (!permitted(permission)) return;
        var screen = open();
        if (invalid) screen.line(text("preset-invalid"));
        for (var key : action.timed ? List.of("name", "colour", "reason", "duration")
                : List.of("name", "colour", "reason")) {
            String value = switch (key) {
                case "name" -> form.name();
                case "colour" -> form.color();
                case "reason" -> form.reason();
                default -> form.duration();
            };
            screen.field(key, text(key.equals("name") ? "preset-name" : key), value, input ->
                    presetForm(old, action, form.update(Map.of(key, input), form.silent()), back, false));
        }
        if (action.supportsSilent() && has("veto.silent")) {
            screen.submit(text(form.silent() ? "silent" : "public"), true, fields ->
                    presetForm(old, action, form.update(fields, !form.silent()), back, false));
        }
        screen.submit(text("preset-save"), true, fields -> {
            if (!permitted(permission)) return;
            var next = form.update(fields, form.silent());
            try {
                var value = PresetCommands.validate(viewer, old, next.name(), next.color(), action, next.reason(),
                        next.duration(), next.silent());
                load(open(), permission, new PresetStore(db).save(value, old), ok -> {
                    viewer.sendMessage(text(ok ? "preset-saved" : "preset-conflict"));
                    back.run();
                });
            } catch (IllegalArgumentException | ArithmeticException error) {
                presetForm(old, action, next, back, true);
            }
        });
        end(screen, text(action.label), () -> chooseType(old, back), 2);
    }

    private void presets(KnownPlayer target, Runnable back, int page) {
        if (!has(MENU)) return;
        var screen = open();
        load(screen, MENU, new PresetStore(db).list(), saved -> showPresets(screen, target, back, page, saved));
    }

    private void showPresets(Screen screen, KnownPlayer target, Runnable back, int page, List<Preset> presets) {
        if (presets.isEmpty()) screen.line(messages.render("dialogs.no-presets", Map.of()));
        for (var preset : presets.stream().skip((page - 1L) * SIZE).limit(SIZE).toList()) {
            Action action = Action.valueOf(preset.action().name());
            var label = Component.text(preset.label(), Preset.parseColor(preset.color()));
            screen.button(label, PunishDialog.authorized(preset, viewer::hasPermission)
                    && (!preset.silent() || has("veto.silent")), () -> {
                var draft = new Draft(target, action, preset, null, visible(target.uuid()), back,
                        () -> presets(target, back, page));
                draft.review(preset.reason(), preset.duration(), preset.silent());
            });
        }
        pages(screen, page, presets.size() > page * SIZE, n -> presets(target, back, n));
        end(screen, text("presets"), back, 2);
    }

    private void custom(KnownPlayer target, Summary summary, Runnable back) {
        if (!has(MENU)) return;
        var screen = open();
        var live = visible(target.uuid());
        for (var action : Action.values()) {
            if ((action == Action.KICK || action == Action.IPBAN) && live == null) continue;
            Long id = summary.restrictions().stream().filter(p -> p.details().type() == action.type)
                    .map(Punishment::id).findFirst().orElse(null);
            if (action.revokes() && id == null) continue;
            screen.button(text(action.label), allowed(action), () -> {
                var draft = new Draft(target, action, null, id, live, back, () -> custom(target, summary, back));
                draft.form("", "", false, null);
            });
        }
        end(screen, text("custom").append(Component.text(" · " + target.name())), back, 2);
    }

    private final class Draft {
        private final KnownPlayer target;
        private final Action action;
        private final Preset preset;
        private final Long expectedId;
        private final Player live;
        private final Runnable overview;
        private final Runnable cancel;

        Draft(KnownPlayer target, Action action, Preset preset, Long expectedId, Player live,
              Runnable overview, Runnable cancel) {
            this.target = target;
            this.action = action;
            this.preset = preset;
            this.expectedId = expectedId;
            this.live = live;
            this.overview = overview;
            this.cancel = cancel;
        }

        void form(String reason, String duration, boolean silent, String error) {
            if (!allowed(action)) return;
            var screen = open();
            if (error != null) screen.line(text(error));
            if (!action.revokes()) screen.field("reason", text("reason"), reason,
                    value -> form(value, duration, silent, null));
            if (action.timed) screen.field("duration", text("duration"), duration,
                    value -> form(reason, value, silent, null));
            if (action.supportsSilentInMenu(preset) && has("veto.silent")) {
                screen.submit(text(silent ? "silent" : "public"), true, fields ->
                        form(fields.getOrDefault("reason", reason), fields.getOrDefault("duration", duration),
                                !silent, null));
            }
            screen.submit(text("review"), true, fields -> {
                if (!action.revokes() && !fields.containsKey("reason") || action.timed && !fields.containsKey("duration")) {
                    form(fields.getOrDefault("reason", reason), fields.getOrDefault("duration", duration), silent, "invalid");
                } else review(fields.get("reason"), fields.get("duration"), silent);
            });
            end(screen, text(action.label).append(Component.text(" · " + target.name())), cancel, 2);
        }

        void review(String raw, String duration, boolean silent) {
            if (!allowed(action) || silent && !has("veto.silent")) return;
            String reason = action.revokes() ? null : raw.isBlank() && action.type != Type.WARNING
                    ? ModerationCommands.DEFAULT_REASON : raw;
            Duration parsed;
            try {
                parsed = action.timed ? DurationParser.parse(duration) : null;
                if (parsed != null) Math.addExact(System.currentTimeMillis(), parsed.toMillis());
                if (reason != null && (reason.isBlank() || ModerationCommands.reasonTooLong(reason))) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException | ArithmeticException invalid) {
                if (preset == null) form(raw, duration, silent, "invalid");
                else {
                    viewer.sendMessage(text("invalid"));
                    cancel.run();
                }
                return;
            }
            var request = new Request(target, action, reason, parsed, silent, preset, expectedId, live);
            var screen = open();
            screen.line(text(action.label).append(Component.text(" · " + target.name())));
            if (expectedId != null) screen.line(Component.text(PunishmentId.format(expectedId)));
            if (action.timed) screen.line(text("duration").append(Component.text(" " + duration)));
            else if (!action.revokes() && action.type != Type.WARNING && action != Action.KICK) screen.line(text("permanent"));
            if (reason != null) screen.line(text("reason").append(Component.text(" " + reason)));
            screen.line(text(silent ? "silent" : "public"));
            if (preset == null && action != Action.UNWARN) screen.button(text("edit"), true, () -> form(raw == null ? "" : raw,
                    duration == null ? "" : duration, silent, null));
            screen.button(messages.render("dialogs.confirm", Map.of()), allowed(action), () -> {
                screen.close();
                confirm(request);
            });
            screen.button(messages.render("dialogs.cancel", Map.of()), true, cancel);
            screen.show(text("review"), 2);
        }

        private void confirm(Request request) {
            if (!allowed(action)) return;
            var screen = open();
            load(screen, "veto." + action.label, db.findPlayerName(target.uuid().toString()), stored -> {
                var current = visible(target.uuid());
                String name = current == null ? stored.orElse(null) : current.getName();
                if (!target.name().equals(name) || target.awaitingFirstLogin()) {
                    viewer.sendMessage(text("changed"));
                    directory(false, target.name(), 1);
                    return;
                }
                execute.run(viewer, request, () -> {
                    if (screen.current()) overview.run();
                });
            });
        }
    }
}
