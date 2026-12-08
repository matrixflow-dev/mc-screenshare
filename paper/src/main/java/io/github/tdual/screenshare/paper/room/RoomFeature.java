package io.github.tdual.screenshare.paper.room;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.Gate;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Rooms: parts of the world, made with {@code /room create}, whose occupants talk only to each other in Simple Voice
 * Chat. A room is either the space enclosed by walls and doors around the player, or everything within a radius.
 */
public final class RoomFeature implements TabExecutor, Listener {
    /** How often players' positions are checked, in ticks. */
    private static final long CHECK_TICKS = 10;

    private final JavaPlugin plugin;
    private final Rooms rooms = new Rooms();
    private final RoomStore store;
    private final int maxBlocks;
    private final int maxDistance;
    private final int maxHeight;
    private Voice voice = Voice.NONE;
    /** The room each online player was last seen in, for the enter/leave notice. */
    private final Map<UUID, String> lastRoom = new HashMap<>();

    public RoomFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        FileConfiguration c = plugin.getConfig();
        this.maxBlocks = c.getInt("rooms.max-blocks", 20_000);
        this.maxDistance = c.getInt("rooms.max-distance", 48);
        this.maxHeight = c.getInt("rooms.max-height", 24);
        this.store = new RoomStore(new File(plugin.getDataFolder(), "rooms.yml"), plugin.getLogger());
    }

    public void enable() {
        store.load(rooms);
        if (Bukkit.getPluginManager().getPlugin("voicechat") != null) {
            Voice v = RoomVoice.register(plugin, plugin.getConfig().getString("rooms.voice-group-type", "isolated"));
            if (v != null) {
                voice = v;
            }
        } else {
            plugin.getLogger().info("Simple Voice Chat is not installed: rooms only show where you are");
        }
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, this::check, CHECK_TICKS, CHECK_TICKS);
    }

    private void check() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            Location l = p.getLocation();
            Rooms.Room room = rooms.at(l.getWorld().getName(), l.getX(), l.getY(), l.getZ());
            voice.apply(p.getUniqueId(), room);
            String now = room == null ? null : room.name();
            String before = lastRoom.get(p.getUniqueId());
            if (now == null ? before != null : !now.equals(before)) {
                if (now != null) {
                    p.sendActionBar(Component.text("「" + now + "」に入りました"
                            + (voice.active() ? "（声はこの部屋の中だけに届きます）" : ""), NamedTextColor.YELLOW));
                } else {
                    p.sendActionBar(Component.text("「" + before + "」から出ました", NamedTextColor.GRAY));
                }
            }
            if (now == null) {
                lastRoom.remove(p.getUniqueId());
            } else {
                lastRoom.put(p.getUniqueId(), now);
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        lastRoom.remove(e.getPlayer().getUniqueId());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase();
        switch (sub) {
            case "create" -> create(sender, args);
            case "delete", "remove" -> delete(sender, args);
            case "list" -> list(sender);
            case "here" -> here(sender);
            default -> help(sender);
        }
        return true;
    }

    private void create(CommandSender sender, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("ゲーム内から実行してください。");
            return;
        }
        if (!sender.hasPermission("screenshare.room.manage")) {
            sender.sendMessage(Component.text("権限がありません。", NamedTextColor.RED));
            return;
        }
        if (args.length < 2 || args.length > 3) {
            help(sender);
            return;
        }
        String name = args[1];
        if (!Rooms.validName(name)) {
            sender.sendMessage(Component.text("部屋の名前は空白と「.」を含まない24文字以内にしてください。", NamedTextColor.RED));
            return;
        }
        if (rooms.get(name) != null) {
            sender.sendMessage(Component.text("「" + name + "」はもうあります。先に /room delete " + name + " してください。",
                    NamedTextColor.RED));
            return;
        }
        Location l = p.getLocation();
        Shape shape;
        String detail;
        if (args.length == 3) {
            double radius;
            try {
                radius = Double.parseDouble(args[2]);
            } catch (NumberFormatException e) {
                radius = -1;
            }
            if (!(radius >= 1 && radius <= maxDistance)) {
                sender.sendMessage(Component.text("半径は 1〜" + maxDistance + " ブロックで指定してください。", NamedTextColor.RED));
                return;
            }
            shape = new Shape.Sphere(l.getX(), l.getY(), l.getZ(), radius);
            detail = "今いる場所から半径 " + args[2] + " ブロック";
        } else {
            World w = l.getWorld();
            try {
                Shape.Area area = FloodFill.fill((x, y, z) -> cell(w, x, y, z),
                        l.getBlockX(), l.getBlockY(), l.getBlockZ(), maxBlocks, maxDistance, maxHeight);
                shape = area;
                detail = "壁と扉で囲まれた " + area.volume() + " ブロック（" + area.sizeX() + "×" + area.sizeY() + "×"
                        + area.sizeZ() + " の範囲）";
            } catch (FloodFill.Failed e) {
                sender.sendMessage(Component.text(switch (e.reason) {
                    case START_BLOCKED -> "ブロックの中にいるため部屋を調べられません。部屋の床の上に立って実行してください。";
                    case NOT_CLOSED -> "周りが閉じていません（壁や天井の穴、扉のない出入口があるか、" + maxDistance
                            + " ブロックより広い）。穴をふさぐか、/room create " + name + " <半径> で距離で作ってください。";
                    case TOO_BIG -> "広すぎるか、どこか（洞窟など屋根のある場所）につながっています。上限は " + maxBlocks
                            + " ブロックで、config.yml の rooms.max-blocks で変えられます。";
                }, NamedTextColor.RED));
                return;
            }
        }
        rooms.add(new Rooms.Room(name, l.getWorld().getName(), shape));
        store.save(rooms);
        sender.sendMessage(Component.text("部屋「" + name + "」を作りました: " + detail
                + (voice.active() ? "。中にいる人の声は部屋の中だけに届きます。" : "。（Simple Voice Chat がないので声は分かれません）"),
                NamedTextColor.GREEN));
    }

    /**
     * Doors, trapdoors and fence gates are walls whether open or shut; everything without collision is open.
     * Open sky (nothing above) is outside, so a leak is found within a few blocks instead of after filling the outdoors.
     */
    private static FloodFill.Cell cell(World w, int x, int y, int z) {
        if (y < w.getMinHeight() || y >= w.getMaxHeight() || !w.isChunkLoaded(x >> 4, z >> 4)
                || y > w.getHighestBlockYAt(x, z)) {
            return FloodFill.Cell.OUTSIDE;
        }
        Block b = w.getBlockAt(x, y, z);
        BlockData d = b.getBlockData();
        if (d instanceof Door || d instanceof TrapDoor || d instanceof Gate) {
            return FloodFill.Cell.WALL;
        }
        return b.isPassable() ? FloodFill.Cell.OPEN : FloodFill.Cell.WALL;
    }

    private void delete(CommandSender sender, String[] args) {
        if (!sender.hasPermission("screenshare.room.manage")) {
            sender.sendMessage(Component.text("権限がありません。", NamedTextColor.RED));
            return;
        }
        if (args.length != 2) {
            help(sender);
            return;
        }
        Rooms.Room removed = rooms.remove(args[1]);
        if (removed == null) {
            sender.sendMessage(Component.text("「" + args[1] + "」という部屋はありません。", NamedTextColor.RED));
            return;
        }
        voice.removed(removed);
        store.save(rooms);
        sender.sendMessage(Component.text("部屋「" + removed.name() + "」を消しました。", NamedTextColor.GREEN));
    }

    private void list(CommandSender sender) {
        if (rooms.all().isEmpty()) {
            sender.sendMessage("部屋はまだありません。/room create <名前> で作れます。");
            return;
        }
        sender.sendMessage("部屋: " + String.join(", ", rooms.names()));
    }

    private void here(CommandSender sender) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("ゲーム内から実行してください。");
            return;
        }
        Location l = p.getLocation();
        Rooms.Room room = rooms.at(l.getWorld().getName(), l.getX(), l.getY(), l.getZ());
        sender.sendMessage(room == null ? "いまはどの部屋にもいません。" : "いまは「" + room.name() + "」にいます。");
    }

    private static void help(CommandSender sender) {
        sender.sendMessage(String.join("\n",
                "/room create <名前> … 立っている場所を囲む壁と扉の内側を部屋にする",
                "/room create <名前> <半径> … 今いる場所から半径〇ブロックを部屋にする",
                "/room delete <名前> … 部屋を消す",
                "/room list … 部屋の一覧",
                "/room here … 今いる部屋"));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1) {
            return List.of("create", "delete", "list", "here").stream().filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("delete") || args[0].equalsIgnoreCase("remove"))) {
            return rooms.names().stream().filter(s -> s.toLowerCase().startsWith(args[1].toLowerCase())).toList();
        }
        return List.of();
    }
}
