package io.github.tdual.screenshare.paper.room;

import java.io.File;
import java.io.IOException;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;
import java.util.logging.Logger;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Keeps rooms in {@code plugins/ScreenShare/rooms.yml}. A sphere is its center and radius; an enclosed area is its
 * bounding box and one bit per block, base64-encoded.
 */
final class RoomStore {
    private final File file;
    private final Logger log;

    RoomStore(File file, Logger log) {
        this.file = file;
        this.log = log;
    }

    void load(Rooms rooms) {
        if (!file.exists()) {
            return;
        }
        ConfigurationSection all = YamlConfiguration.loadConfiguration(file).getConfigurationSection("rooms");
        if (all == null) {
            return;
        }
        for (String name : all.getKeys(false)) {
            ConfigurationSection s = all.getConfigurationSection(name);
            Shape shape = s == null ? null : shape(s);
            if (shape == null) {
                log.warning("rooms.yml: skipping room " + name + " (unreadable)");
                continue;
            }
            rooms.add(new Rooms.Room(name, s.getString("world", "world"), shape));
        }
    }

    void save(Rooms rooms) {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().setHeader(List.of("Rooms made with /room create. Edit with the command rather than by hand."));
        ConfigurationSection all = yaml.createSection("rooms");
        for (Rooms.Room r : rooms.all()) {
            ConfigurationSection s = all.createSection(r.name());
            s.set("world", r.world());
            switch (r.shape()) {
                case Shape.Sphere sp -> {
                    s.set("center", List.of(sp.x(), sp.y(), sp.z()));
                    s.set("radius", sp.radius());
                }
                case Shape.Area a -> {
                    s.set("min", List.of(a.minX(), a.minY(), a.minZ()));
                    s.set("size", List.of(a.sizeX(), a.sizeY(), a.sizeZ()));
                    s.set("blocks", Base64.getEncoder().encodeToString(a.cells().toByteArray()));
                }
            }
        }
        try {
            yaml.save(file);
        } catch (IOException e) {
            log.warning("could not save " + file + ": " + e);
        }
    }

    private static Shape shape(ConfigurationSection s) {
        try {
            if (s.contains("radius")) {
                List<Double> c = s.getDoubleList("center");
                return new Shape.Sphere(c.get(0), c.get(1), c.get(2), s.getDouble("radius"));
            }
            List<Integer> min = s.getIntegerList("min");
            List<Integer> size = s.getIntegerList("size");
            BitSet cells = BitSet.valueOf(Base64.getDecoder().decode(s.getString("blocks", "")));
            return new Shape.Area(min.get(0), min.get(1), min.get(2), size.get(0), size.get(1), size.get(2), cells);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
