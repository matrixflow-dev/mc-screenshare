package io.github.tdual.screenshare.paper.room;

import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.Group;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.plugin.Plugin;

/**
 * Each room is a Simple Voice Chat group that players are moved into while they are inside it. The groups are hidden
 * and have a random password, so they can only be joined by walking in; their ids come from the room name, so they are
 * found again after a restart instead of piling up.
 * <p>
 * A player inside a room is kept in its group (leaving it from the voice chat menu puts them back), and entering a room
 * takes them out of any group of their own. Groups that are not rooms are left alone everywhere else.
 */
final class RoomVoice implements Voice, VoicechatPlugin {
    private final Logger log;
    private final Group.Type type;
    private volatile VoicechatServerApi api;

    private RoomVoice(Logger log, Group.Type type) {
        this.log = log;
        this.type = type;
    }

    /** Only call when the voicechat plugin is present; returns null if its service is missing. */
    static Voice register(Plugin plugin, String groupType) {
        BukkitVoicechatService service = plugin.getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            return null;
        }
        Group.Type type = switch (groupType) {
            case "normal" -> Group.Type.NORMAL;
            case "open" -> Group.Type.OPEN;
            default -> Group.Type.ISOLATED;
        };
        RoomVoice voice = new RoomVoice(plugin.getLogger(), type);
        service.registerPlugin(voice);
        return voice;
    }

    @Override
    public String getPluginId() {
        return "screenshare-rooms";
    }

    @Override
    public void registerEvents(EventRegistration events) {
        events.registerEvent(VoicechatServerStartedEvent.class, e -> {
            api = e.getVoicechat();
            log.info("Simple Voice Chat found: rooms are voice groups");
        });
    }

    @Override
    public boolean active() {
        return api != null;
    }

    @Override
    public void apply(UUID player, Rooms.Room room) {
        VoicechatServerApi a = api;
        if (a == null) {
            return;
        }
        VoicechatConnection conn = a.getConnectionOf(player);
        if (conn == null) {
            return; // no voice chat mod, or not connected to voice yet
        }
        Group current = conn.getGroup();
        if (room == null) {
            if (current != null && isRoomGroup(current)) {
                conn.setGroup(null);
            }
            return;
        }
        if (current == null || !current.getId().equals(Rooms.groupId(room.name()))) {
            conn.setGroup(group(a, room));
        }
    }

    @Override
    public void removed(Rooms.Room room) {
        VoicechatServerApi a = api;
        if (a != null) {
            a.removeGroup(Rooms.groupId(room.name()));
        }
    }

    private Group group(VoicechatServerApi a, Rooms.Room room) {
        UUID id = Rooms.groupId(room.name());
        Group g = a.getGroup(id);
        if (g == null || g.getType() != type) {
            if (g != null) {
                a.removeGroup(id); // the configured type changed
            }
            g = a.groupBuilder()
                    .setId(id)
                    .setName(room.name())
                    .setType(type)
                    .setHidden(true)
                    .setPassword(UUID.randomUUID().toString())
                    .setPersistent(true) // stays while empty, so walking in and out does not recreate it
                    .build();
        }
        return g;
    }

    private static boolean isRoomGroup(Group g) {
        return g.getId().equals(Rooms.groupId(g.getName()));
    }
}
