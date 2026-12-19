package me.labagama.veto.command;

import me.labagama.veto.config.ConfigLoader;
import me.labagama.veto.dialog.PunishDialog;
import me.labagama.veto.service.PunishmentService;
import me.labagama.veto.storage.SQLiteRepository;
import me.labagama.veto.storage.SQLiteRepository.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ModerationMenuTest {
    private final List<Component> output = new ArrayList<>();
    private final Set<String> permissions = new HashSet<>(Set.of("veto.punish", "veto.tempmute", "veto.punishments"));
    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private Player player;
    private Player onlineTarget;
    private PunishDialog dialog;

    private Player player() {
        var server = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(), new Class[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayer" -> onlineTarget;
                    case "getPlayerExact" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getServer" -> server;
                    case "getUniqueId" -> new UUID(0, 1);
                    case "hasPermission" -> permissions.contains(args[0]);
                    case "isConnected" -> true;
                    case "canSee" -> true;
                    case "getName" -> "Alex";
                    case "sendMessage" -> { output.add((Component) args[0]); yield null; }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static String plain(Component value) {
        return PlainTextComponentSerializer.plainText().serialize(value);
    }

    private String token(String name) {
        return output.reversed().stream().map(ModerationMenuTest::plain)
                .filter(s -> s.startsWith("[" + name + "] /veto ui "))
                .findFirst().orElseThrow(() -> new AssertionError(name + output.stream().map(ModerationMenuTest::plain).toList()))
                .split("/veto ui ")[1].split(" ")[0];
    }

    private void click(String name, String value) {
        String token = token(name);
        output.clear();
        assertEquals(1, dialog.reply(player, token, value));
    }

    private void await() throws Exception {
        var task = tasks.poll(5, TimeUnit.SECONDS);
        assertNotNull(task);
        task.run();
    }

    @Test
    void customActionsKeepSilentSelectionThroughConfirmation(@TempDir Path directory) throws Exception {
        var config = new ConfigLoader(directory, name -> getClass().getResourceAsStream("/" + name), s -> fail(s)).load();
        var forced = new ConfigLoader.Loaded(config.settings(), config.messages(), true, false);
        player = player();
        onlineTarget = player();
        dialog = new PunishDialog(null, forced, (viewer, task) -> tasks.add(task));
        permissions.add("veto.silent");
        var db = new SQLiteRepository(directory.resolve("test.db"));
        try {
            db.rememberPlayer(new KnownPlayer(onlineTarget.getUniqueId(), "Alex", 10)).join();
            var requests = new ArrayList<ModerationMenu.Request>();
            var menu = new ModerationMenu(player, db, dialog, forced.messages(),
                    (viewer, request, refresh) -> requests.add(request));
            for (String label : List.of("Kick", "Mute", "Tempmute", "Warn", "Tempwarn")) {
                var action = ModerationCommands.Action.valueOf(label.toUpperCase(Locale.ROOT));
                permissions.add("veto." + action.label);
                menu.lookup("Alex");
                await();
                await();
                click("Custom action", "");
                click(label, "");
                click("Reason", "test reason");
                if (action.timed) click("Duration (e.g. 1d2h)", "10m");
                click("Public", "");
                click("Review", "");
                click("Confirm", "");
                await();
                var request = requests.removeFirst();
                assertEquals(action, request.action());
                assertTrue(request.silent());
                assertEquals("test reason", request.reason());
                if (action.timed) assertEquals(600, request.duration().toSeconds());
                if (action == ModerationCommands.Action.KICK) assertSame(onlineTarget, request.live());
            }
        } finally {
            db.closeAsync().join();
        }
    }

    @Test
    void fallbackManagesSharedPresetsAndChecksDeletePermission(@TempDir Path directory) throws Exception {
        var config = new ConfigLoader(directory, name -> getClass().getResourceAsStream("/" + name), s -> fail(s)).load();
        var forced = new ConfigLoader.Loaded(config.settings(), config.messages(), true, false);
        player = player();
        permissions.addAll(Set.of("veto.preset.create", "veto.preset.edit", "veto.preset.delete", "veto.silent"));
        dialog = new PunishDialog(null, forced, (viewer, task) -> tasks.add(task));
        var file = directory.resolve("test.db");
        var db = new SQLiteRepository(file);
        var store = new me.labagama.veto.storage.PresetStore(db);
        try {
            var menu = new ModerationMenu(player, db, dialog, forced.messages(),
                    (viewer, request, refresh) -> fail());
            menu.home();
            click("Manage Presets", "");
            await();
            click("Create Preset", "");
            click("Tempban", "");
            click("Name (1–32 letters, digits, _ or -)", "raid");
            click("Colour (e.g. gold or #FFAA00)", "#123456");
            click("Reason", "check <red>");
            click("Duration (e.g. 1d2h)", "1h");
            click("Public", "");
            click("Save preset", "");
            await();
            await();
            assertTrue(store.list().join().getFirst().silent());
            assertEquals("#123456", store.list().join().getFirst().color());
            click("raid", "");
            click("Edit", "");
            click("Warn", "");
            click("Colour (e.g. gold or #FFAA00)", "red><bold");
            click("Save preset", "");
            assertTrue(output.stream().anyMatch(c -> plain(c).contains("Check the name")));
            click("Colour (e.g. gold or #FFAA00)", "gold");
            click("Save preset", "");
            await();
            await();
            var changed = store.list().join().getFirst();
            assertEquals("check <red>", changed.reason());
            assertEquals("gold", changed.color());
            assertFalse(changed.silent());
            assertNull(changed.duration());
            click("raid", "");
            click("Delete preset", "");
            permissions.remove("veto.preset.delete");
            click("Confirm deletion", "");
            var saved = store.list().join();
            assertEquals(2, saved.size());
            assertEquals(changed, saved.getFirst());
            assertEquals("spam", saved.getLast().id());
            db.closeAsync().join();
            var reopened = new SQLiteRepository(file);
            try {
                assertEquals(saved, new me.labagama.veto.storage.PresetStore(reopened).list().join());
            } finally {
                reopened.closeAsync().join();
            }
        } finally {
            db.closeAsync().join();
        }
    }

    @Test
    void fallbackEditsConfirmsOnceAndRejectsStaleTokens(@TempDir Path directory) throws Exception {
        var loader = new ConfigLoader(directory, name -> getClass().getResourceAsStream("/" + name), s -> fail(s));
        var config = loader.load();
        var forced = new ConfigLoader.Loaded(config.settings(), config.messages(), true, false);
        player = player();
        dialog = new PunishDialog(null, forced, (viewer, task) -> tasks.add(task));
        var db = new SQLiteRepository(directory.resolve("test.db"));
        var uuid = UUID.randomUUID();
        try {
            db.rememberPlayer(new KnownPlayer(uuid, "Alex", 10)).join();
            var notifications = new AtomicInteger();
            var service = new PunishmentService(db, Clock.systemUTC(), entry -> notifications.incrementAndGet());
            var menu = new ModerationMenu(player, db, dialog, forced.messages(),
                    (viewer, request, refresh) -> {
                        if (request.action().revokes()) {
                            service.revoke(request.action().type, uuid, null, "CONSOLE", request.expectedId()).join();
                            refresh.run();
                            return;
                        }
                        assertEquals("check <red>", request.reason());
                        assertEquals(600, request.duration().toSeconds());
                        service.apply(request.action().type, uuid, "Alex", null, "CONSOLE", request.reason(),
                                request.silent(), request.duration()).join();
                        refresh.run();
                    });
            menu.lookup("Alex");
            await();
            await();
            var denied = output.stream().filter(c -> plain(c).equals("History")).findFirst().orElseThrow();
            assertNull(denied.clickEvent());
            assertEquals("You don't have permission to do this.", plain((Component) denied.hoverEvent().value()));
            click("Custom action", "");
            click("Tempmute", "");
            click("Reason", "check <red>");
            click("Duration (e.g. 1d2h)", "bad");
            click("Review", "");
            assertTrue(output.stream().anyMatch(c -> plain(c).contains("Check the duration")));
            click("Duration (e.g. 1d2h)", "10m");
            click("Review", "");
            String stale = token("Confirm");
            click("Edit", "");
            assertEquals(0, dialog.reply(player, stale, ""));
            click("Review", "");
            String confirm = token("Confirm");
            assertEquals(0, dialog.reply(player(), confirm, ""));
            assertEquals(0, dialog.reply(player, "fake", ""));
            assertTrue(db.history(uuid, 1, 10).join().isEmpty());
            click("Confirm", "");
            assertEquals(0, dialog.reply(player, confirm, ""));
            await();
            await();
            assertEquals(1, notifications.get());
            assertEquals(1, db.history(uuid, 1, 10).join().size());
            permissions.add("veto.unmute");
            click("Custom action", "");
            click("Unmute", "");
            click("Review", "");
            click("Cancel", "");
            assertEquals(1, db.summary(uuid, System.currentTimeMillis()).join().restrictions().size());
            click("Unmute", "");
            click("Review", "");
            click("Confirm", "");
            await();
            await();
            assertTrue(db.summary(uuid, System.currentTimeMillis()).join().restrictions().isEmpty());
            permissions.addAll(Set.of("veto.warnings", "veto.unwarn"));
            long id = db.insert(new PunishmentDraft(Type.WARNING, uuid, "Alex", null, "CONSOLE",
                    "test", false, 1, null)).join();
            menu.lookup("Alex");
            await();
            await();
            click("Warnings", "");
            await();
            String warningId = me.labagama.veto.config.PunishmentId.format(id);
            click(warningId + " Alex · Warning · Pending", "");
            click("Lift Warning", "");
            assertTrue(output.stream().anyMatch(line -> plain(line).equals(warningId)));
            click("Confirm", "");
            await();
            await();
            assertTrue(db.pendingWarnings(uuid).join().isEmpty());
            assertNotNull(db.findById(id).join().orElseThrow().revokedAt());
            click("Back", "");
            await();
            permissions.add("veto.tempwarn");
            click("Custom action", "");
            click("Tempwarn", "");
            click("Duration (e.g. 1d2h)", "10m");
            click("Review", "");
            assertTrue(output.stream().anyMatch(c -> plain(c).contains("Warnings require a reason")));
            click("Reason", "check <red>");
            click("Review", "");
            click("Confirm", "");
            await();
            await();
            var timed = db.activeWarnings(uuid).join().getFirst();
            assertEquals(600_000, timed.details().expiresAt() - timed.details().createdAt());
            assertTrue(ModerationMenu.activeAt(timed, timed.details().expiresAt() - 1));
            assertFalse(ModerationMenu.activeAt(timed, timed.details().expiresAt()));
            String preReload = token("Custom action");
            dialog.updateConfiguration(forced);
            assertEquals(0, dialog.reply(player, preReload, ""));

            db.insert(new PunishmentDraft(Type.IP_BAN, null, null, "192.0.2.2", "CONSOLE",
                    "test", false, 1, null)).join();
            output.clear();
            menu.active(Filter.IPBANS, 1);
            await();
            var firstButton = output.stream().map(ModerationMenuTest::plain)
                    .filter(line -> line.contains("] /veto ui ")).findFirst().orElseThrow();
            assertTrue(firstButton.contains("IP ban"), firstButton);
            var lines = output.stream().map(ModerationMenuTest::plain).toList();
            assertTrue(lines.indexOf(firstButton) < lines.indexOf("Page 1"));
            token("All");
            assertFalse(output.stream().anyMatch(c -> plain(c).contains("192.0.2.2")));

            var warnings = new me.labagama.veto.dialog.WarningDialogs(null, config.messages(), db, dialog);
            for (int i = 1; i <= 2; i++) {
                db.insert(new PunishmentDraft(Type.WARNING, player.getUniqueId(), "Viewer", null, "CONSOLE",
                        "Warning " + i, false, i, i == 1 ? System.currentTimeMillis() + 60000 : null)).join();
            }
            warnings.onJoin(player);
            await();
            assertTrue(output.stream().anyMatch(c -> plain(c).contains("Remaining:")));
            var command = "/veto ui " + token("Acknowledge");
            assertTrue(dialog.warningReply(player, command));
            assertFalse(dialog.warningReply(player(), command));
            assertFalse(dialog.warningReply(player, "/veto ui " + token("Close")));
            assertEquals(2, db.pendingWarnings(player.getUniqueId()).join().size());
            click("Acknowledge", "");
            await();
            click("Dismiss", "");
            player = player();
            warnings.onJoin(player);
            await();
            assertTrue(output.stream().anyMatch(c -> plain(c).contains("Warning 2")));
            assertFalse(output.stream().anyMatch(c -> plain(c).contains("Warning 1")));
            var summary = db.summary(player.getUniqueId(), 5).join();
            assertEquals(2, summary.warnings());
            assertEquals(1, summary.acknowledged());
        } finally {
            db.closeAsync().join();
        }
    }
}
