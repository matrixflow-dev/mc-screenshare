package io.github.tdual.screenshare.paper.room;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** The rooms that exist, by name (case-insensitive). No Bukkit dependency so it can be unit tested. */
final class Rooms {
    record Room(String name, String world, Shape shape) {}

    /** Names are command arguments and config keys: no spaces, no dots. Japanese is fine. */
    private static final Pattern NAME = Pattern.compile("[^\\s.]{1,24}");

    private final Map<String, Room> rooms = new LinkedHashMap<>();

    static boolean validName(String name) {
        return NAME.matcher(name).matches();
    }

    /** The same id every time for the same room, so its voice group is found again after a restart. */
    static UUID groupId(String roomName) {
        return UUID.nameUUIDFromBytes(("screenshare-room:" + key(roomName)).getBytes(StandardCharsets.UTF_8));
    }

    /** Returns false if a room with that name already exists. */
    boolean add(Room room) {
        return rooms.putIfAbsent(key(room.name()), room) == null;
    }

    Room remove(String name) {
        return rooms.remove(key(name));
    }

    Room get(String name) {
        return rooms.get(key(name));
    }

    Collection<Room> all() {
        return List.copyOf(rooms.values());
    }

    List<String> names() {
        List<String> out = new ArrayList<>();
        rooms.values().forEach(r -> out.add(r.name()));
        return out;
    }

    /** The room a player at this position is in; when rooms overlap, the smallest. Null when outside every room. */
    Room at(String world, double x, double y, double z) {
        Room best = null;
        for (Room r : rooms.values()) {
            if (r.world().equals(world) && r.shape().contains(x, y, z)
                    && (best == null || r.shape().volume() < best.shape().volume())) {
                best = r;
            }
        }
        return best;
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
