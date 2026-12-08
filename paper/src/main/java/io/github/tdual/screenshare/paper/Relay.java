package io.github.tdual.screenshare.paper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Who is sharing and who is watching whom. Has no Bukkit dependency so it can be unit tested.
 * Not thread safe; the plugin only calls it from the main server thread.
 */
final class Relay {
    record Player(UUID id, String name) {}

    enum FrameResult { ACCEPTED, STARTED, RATE_LIMITED, TOO_MANY_SHARERS }

    private static final class Share {
        final String name;
        long lastFrameMillis;
        /** Last frame or keepalive; a share without either for the idle timeout has ended. */
        long lastSeenMillis;
        double allowanceBytes;
        /** Whether anyone needed this share relayed when the sharer was last told; null before the first time. */
        Boolean relayNeeded;

        Share(String name, long now, double capacity) {
            this.name = name;
            this.lastFrameMillis = now;
            this.lastSeenMillis = now;
            this.allowanceBytes = capacity;
        }
    }

    static final int MAX_SIGNALS_PER_SECOND = 20;

    private final int maxSharers;
    private final double bytesPerMilli;
    private final double burstBytes;
    private final long idleTimeoutMillis;
    private final Map<UUID, Share> shares = new HashMap<>();
    /** Watcher id to target name; an empty target means "anyone except me". */
    private final Map<UUID, String> watchers = new HashMap<>();
    /** Watcher id to the sharers it receives directly over WebRTC; their frames are not relayed to it. */
    private final Map<UUID, Set<UUID>> direct = new HashMap<>();
    /** Signal messages per player in the current one-second window, to stop a client flooding another. */
    private final Map<UUID, int[]> signalCounts = new HashMap<>();
    private long signalWindow;

    Relay(int maxSharers, int maxKilobytesPerSecond, int idleTimeoutSeconds) {
        this.maxSharers = maxSharers;
        this.bytesPerMilli = maxKilobytesPerSecond * 1024 / 1000.0;
        this.burstBytes = maxKilobytesPerSecond * 1024 * 2.0;
        this.idleTimeoutMillis = idleTimeoutSeconds * 1000L;
    }

    FrameResult onChunk(Player sharer, int bytes, long now) {
        Share s = shares.get(sharer.id());
        boolean started = false;
        if (s == null) {
            if (shares.size() >= maxSharers) {
                return FrameResult.TOO_MANY_SHARERS;
            }
            s = new Share(sharer.name(), now, burstBytes);
            shares.put(sharer.id(), s);
            started = true;
        }
        s.allowanceBytes = Math.min(burstBytes, s.allowanceBytes + (now - s.lastFrameMillis) * bytesPerMilli);
        s.lastFrameMillis = now;
        s.lastSeenMillis = now;
        if (s.allowanceBytes < bytes) {
            return started ? FrameResult.STARTED : FrameResult.RATE_LIMITED;
        }
        s.allowanceBytes -= bytes;
        return started ? FrameResult.STARTED : FrameResult.ACCEPTED;
    }

    /** Players among {@code online} who should receive frames from {@code sharer}. */
    List<UUID> recipients(Player sharer, Iterable<Player> online) {
        List<UUID> out = new ArrayList<>();
        for (Player p : online) {
            String target = watchers.get(p.id());
            if (target == null) {
                continue;
            }
            boolean wantsAnyone = target.isEmpty() && !p.id().equals(sharer.id());
            boolean viaWebRtc = direct.getOrDefault(p.id(), Set.of()).contains(sharer.id());
            if ((wantsAnyone || target.equalsIgnoreCase(sharer.name())) && !viaWebRtc) {
                out.add(p.id());
            }
        }
        return out;
    }

    /** A sharer that sends no frames because nobody needs them is still there. */
    void keepAlive(UUID sharer, long now) {
        Share s = shares.get(sharer);
        if (s != null) {
            s.lastSeenMillis = now;
        }
    }

    /**
     * Sharers whose "does anyone need my frames through the server" answer changed since the last call (every sharer
     * the first time), with the new answer. A sharer told {@code false} only captures for its direct watchers.
     */
    Map<UUID, Boolean> relayNeedChanges(Iterable<Player> online) {
        Map<UUID, Boolean> changed = new HashMap<>();
        shares.forEach((id, s) -> {
            boolean needed = !recipients(new Player(id, s.name), online).isEmpty();
            if (s.relayNeeded == null || s.relayNeeded != needed) {
                s.relayNeeded = needed;
                changed.put(id, needed);
            }
        });
        return changed;
    }

    void watch(UUID watcher, String target) {
        watchers.put(watcher, target);
    }

    void unwatch(UUID watcher) {
        watchers.remove(watcher);
        direct.remove(watcher);
    }

    void directOn(UUID watcher, UUID sharer) {
        if (shares.containsKey(sharer)) {
            direct.computeIfAbsent(watcher, k -> new HashSet<>()).add(sharer);
        }
    }

    void directOff(UUID watcher, UUID sharer) {
        Set<UUID> set = direct.get(watcher);
        if (set != null && set.remove(sharer) && set.isEmpty()) {
            direct.remove(watcher);
        }
    }

    /**
     * Whether {@code from} may send a WebRTC signal to {@code to}: one of them must be sharing,
     * and {@code from} may send at most {@code MAX_SIGNALS_PER_SECOND}.
     */
    boolean allowSignal(UUID from, UUID to, long now) {
        if (from.equals(to) || !(shares.containsKey(from) || shares.containsKey(to))) {
            return false;
        }
        if (now / 1000 != signalWindow) {
            signalWindow = now / 1000;
            signalCounts.clear();
        }
        return ++signalCounts.computeIfAbsent(from, k -> new int[1])[0] <= MAX_SIGNALS_PER_SECOND;
    }

    /** Returns the name of the share that ended, or null if the player was not sharing. */
    String stop(UUID sharer) {
        direct.values().forEach(set -> set.remove(sharer));
        direct.values().removeIf(Set::isEmpty);
        Share s = shares.remove(sharer);
        return s == null ? null : s.name;
    }

    /** Forget a player who left. Returns their share's name if they were sharing. */
    String leave(UUID player) {
        watchers.remove(player);
        direct.remove(player);
        signalCounts.remove(player);
        return stop(player);
    }

    /** Ends shares that have gone quiet and returns them. */
    List<Player> expire(long now) {
        List<Player> ended = new ArrayList<>();
        Iterator<Map.Entry<UUID, Share>> it = shares.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Share> e = it.next();
            if (now - e.getValue().lastSeenMillis > idleTimeoutMillis) {
                ended.add(new Player(e.getKey(), e.getValue().name));
                it.remove();
                direct.values().forEach(set -> set.remove(e.getKey()));
            }
        }
        direct.values().removeIf(Set::isEmpty);
        return ended;
    }

    Map<UUID, String> sharers() {
        Map<UUID, String> out = new HashMap<>();
        shares.forEach((id, s) -> out.put(id, s.name));
        return out;
    }

    int watcherCount() {
        return watchers.size();
    }
}
