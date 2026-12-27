package me.labagama.veto.storage;

import me.labagama.veto.config.ConfigLoader.Preset;
import me.labagama.veto.config.ConfigLoader.PresetAction;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public record PresetStore(SQLiteRepository repository) {
    public CompletableFuture<List<Preset>> list() {
        return repository.submit(db -> {
            var result = new ArrayList<Preset>();
            try (var query = db.prepareStatement("SELECT name, action, reason, duration, silent, revision, color, label FROM presets ORDER BY name");
                 var rows = query.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString(1);
                    result.add(new Preset(name, rows.getString(8) == null ? name : rows.getString(8), PresetAction.valueOf(rows.getString(2)),
                            rows.getString(3), rows.getString(4), rows.getBoolean(5), rows.getString(6), rows.getString(7)));
                }
            }
            return List.copyOf(result);
        });
    }

    public CompletableFuture<Boolean> save(Preset value, Preset previous) {
        return repository.submit(db -> {
            String sql = previous == null
                    ? "INSERT INTO presets(name, action, reason, duration, silent, revision, color, label) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(name) DO NOTHING"
                    : """
                      UPDATE presets SET name=?, action=?, reason=?, duration=?, silent=?, revision=?, color=?, label=?
                      WHERE name=? AND revision=? AND (name=?1 OR NOT EXISTS (SELECT 1 FROM presets WHERE name=?1))
                      """;
            try (var query = db.prepareStatement(sql)) {
                query.setString(1, value.id());
                query.setString(2, value.action().name());
                query.setString(3, value.reason());
                query.setString(4, value.duration());
                query.setBoolean(5, value.silent());
                query.setString(6, value.revision());
                query.setString(7, value.color());
                query.setString(8, value.label());
                if (previous != null) {
                    query.setString(9, previous.id());
                    query.setString(10, previous.revision());
                }
                return query.executeUpdate() == 1;
            }
        });
    }

    public CompletableFuture<Boolean> delete(Preset previous) {
        return repository.submit(db -> {
            try (var query = db.prepareStatement("DELETE FROM presets WHERE name=? AND revision=?")) {
                query.setString(1, previous.id());
                query.setString(2, previous.revision());
                return query.executeUpdate() == 1;
            }
        });
    }
}
