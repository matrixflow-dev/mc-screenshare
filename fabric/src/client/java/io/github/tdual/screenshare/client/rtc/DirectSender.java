package io.github.tdual.screenshare.client.rtc;

import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.RTCPeerConnectionState;
import dev.onvoid.webrtc.RTCRtpSender;
import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.CustomVideoSource;
import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrack;
import io.github.tdual.screenshare.net.SignalPayload;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The sharer's side: one WebRTC connection per watcher that asked (HELLO), all carrying the same video track.
 * Watchers that never ask, or whose connection fails, keep getting JPEGs through the server.
 */
public final class DirectSender {
    private final SignalSink signals;
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();

    // Set on the client thread, read on the capture thread and the rtc executor.
    private volatile boolean active;
    private volatile String stun = "";
    private volatile int fps = 10;
    /** Created on the rtc executor, fed on the capture thread. */
    private volatile CustomVideoSource source;
    private VideoTrack track;
    private byte[] argb = new byte[0];

    private static final class Connection {
        final RtcPeer peer;
        final RTCRtpSender sender;
        volatile boolean connected;
        volatile RTCPeerConnectionState state = RTCPeerConnectionState.NEW;

        Connection(RtcPeer peer, RTCRtpSender sender) {
            this.peer = peer;
            this.sender = sender;
        }
    }

    public DirectSender(SignalSink signals) {
        this.signals = signals;
    }

    /** Client thread. Starts accepting watchers' HELLOs. */
    public void start(String stun, int fps) {
        this.stun = stun;
        this.fps = fps;
        this.active = true;
    }

    /** Client thread. Ends every direct connection; watchers fall back to the server relay on their own. */
    public void stop() {
        active = false;
        Rtc.EXECUTOR.execute(() -> {
            for (UUID watcher : List.copyOf(connections.keySet())) {
                close(watcher);
                signals.send(watcher, SignalPayload.BYE, new byte[0]);
            }
        });
    }

    /** Whether any watcher is connected, i.e. whether capturing faster than the relay's frame rate is worth it. */
    public boolean hasViewers() {
        for (Connection c : connections.values()) {
            if (c.connected) {
                return true;
            }
        }
        return false;
    }

    /**
     * For /ss status: each watcher that asked for a direct connection, with its route when connected
     * or its connection state ({@code connecting}, ...) otherwise. Completes on a libwebrtc thread.
     */
    public CompletableFuture<Map<UUID, String>> describe() {
        CompletableFuture<Map<UUID, String>> out = new CompletableFuture<>();
        Rtc.EXECUTOR.execute(() -> { // serialized with close(), so no stats are asked of a closed connection
            Map<UUID, CompletableFuture<String>> pending = new LinkedHashMap<>();
            connections.forEach((watcher, c) -> pending.put(watcher, c.connected
                    ? c.peer.route().exceptionally(e -> "?")
                    : CompletableFuture.completedFuture(c.state.name().toLowerCase())));
            CompletableFuture.allOf(pending.values().toArray(CompletableFuture[]::new)).whenComplete((v, e) -> {
                Map<UUID, String> result = new LinkedHashMap<>();
                pending.forEach((watcher, route) -> result.put(watcher, route.getNow("?")));
                out.complete(result);
            });
        });
        return out;
    }

    /** Client thread. */
    public void onSignal(UUID watcher, int kind, byte[] data) {
        switch (kind) {
            case SignalPayload.HELLO -> {
                if (active) {
                    Rtc.EXECUTOR.execute(() -> offer(watcher));
                }
            }
            case SignalPayload.ANSWER -> Rtc.EXECUTOR.execute(() -> answered(watcher, new String(data, StandardCharsets.UTF_8)));
            case SignalPayload.BYE -> Rtc.EXECUTOR.execute(() -> close(watcher));
            default -> {
            }
        }
    }

    /** Capture thread. Sends one captured frame to every connected watcher. */
    public void push(BufferedImage img) {
        CustomVideoSource s = source;
        if (s == null || !hasViewers()) {
            return;
        }
        int w = img.getWidth();
        int h = img.getHeight();
        // FrameEncoder.scale returns TYPE_INT_RGB; libyuv's "ARGB" is those ints in little-endian byte order.
        int[] pixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        if (argb.length != w * h * 4) {
            argb = new byte[w * h * 4];
        }
        ByteBuffer.wrap(argb).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(pixels, 0, w * h);
        NativeI420Buffer buffer = NativeI420Buffer.allocate(w, h);
        try {
            VideoBufferConverter.convertToI420(argb, buffer, FourCC.ARGB);
            VideoFrame frame = new VideoFrame(buffer, System.nanoTime());
            s.pushFrame(frame);
            frame.release();
        } catch (Exception e) {
            buffer.release();
            Rtc.LOG.warn("could not send a frame over WebRTC", e);
        }
    }

    // rtc executor
    private void offer(UUID watcher) {
        close(watcher); // a watcher saying HELLO again starts over
        PeerConnectionFactory factory = Rtc.factory();
        if (factory == null || !active) {
            signals.send(watcher, SignalPayload.BYE, new byte[0]);
            return;
        }
        try {
            if (source == null) {
                source = new CustomVideoSource();
                track = factory.createVideoTrack("screen", source);
            }
            Connection[] self = new Connection[1];
            RtcPeer peer = new RtcPeer(factory, stun, state -> onState(watcher, self[0], state), t -> {});
            self[0] = new Connection(peer, peer.pc.addTrack(track, List.of("screen")));
            connections.put(watcher, self[0]);
            String sdp = peer.createLocal(true);
            signals.send(watcher, SignalPayload.OFFER, sdp.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Rtc.LOG.warn("could not offer a direct connection to {}", watcher, e);
            close(watcher);
            signals.send(watcher, SignalPayload.BYE, new byte[0]);
        }
    }

    // rtc executor
    private void answered(UUID watcher, String sdp) {
        Connection c = connections.get(watcher);
        if (c == null) {
            return;
        }
        try {
            c.peer.setRemote(false, sdp);
            c.peer.tuneForScreen(c.sender, fps);
        } catch (Exception e) {
            Rtc.LOG.warn("bad answer from {}", watcher, e);
            close(watcher);
        }
    }

    // libwebrtc thread
    private void onState(UUID watcher, Connection c, RTCPeerConnectionState state) {
        if (c == null) {
            return;
        }
        c.connected = state == RTCPeerConnectionState.CONNECTED;
        c.state = state;
        if (c.connected) {
            c.peer.route().thenAccept(route -> Rtc.LOG.info("direct connection to {}: {}", watcher, route));
        }
        if (state == RTCPeerConnectionState.FAILED) {
            Rtc.LOG.info("direct connection to {} failed; it keeps getting the server relay", watcher);
            Rtc.EXECUTOR.execute(() -> {
                if (connections.get(watcher) == c) {
                    close(watcher);
                }
            });
        }
    }

    // rtc executor
    private void close(UUID watcher) {
        Connection c = connections.remove(watcher);
        if (c != null) {
            c.connected = false;
            c.peer.pc.close();
        }
    }
}
