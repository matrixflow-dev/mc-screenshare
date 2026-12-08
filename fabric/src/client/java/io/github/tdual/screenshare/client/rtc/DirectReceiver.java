package io.github.tdual.screenshare.client.rtc;

import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.RTCPeerConnectionState;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrack;
import io.github.tdual.screenshare.net.SignalPayload;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * The watcher's side: once we see someone's screen through the server, ask them for a direct connection.
 * While it carries frames we tell the server to stop relaying; when it drops, the relay takes over again.
 */
public final class DirectReceiver {
    /** Receives decoded frames on a libwebrtc thread and must release each one. */
    public interface FrameSink {
        void onFrame(UUID sharer, VideoFrame frame);
    }

    /** Client thread: frames from {@code sharer} now come directly ({@code true}) or through the server again. */
    public interface DirectListener {
        void onDirect(UUID sharer, boolean direct);
    }

    private final SignalSink signals;
    private final FrameSink frames;
    private final DirectListener listener;
    private final Executor clientThread;

    // Client thread only.
    private UUID sharer;
    private volatile boolean direct;
    private String stun = "";
    /** Bumped on every connect/close so callbacks from an older connection are ignored. */
    private volatile int session;

    /** Touched only on the rtc executor. */
    private RtcPeer peer;

    public DirectReceiver(SignalSink signals, FrameSink frames, DirectListener listener, Executor clientThread) {
        this.signals = signals;
        this.frames = frames;
        this.listener = listener;
        this.clientThread = clientThread;
    }

    /** Client thread. Asks {@code sharer} for a direct connection, replacing any current one. */
    public void connect(UUID sharer, String stun) {
        if (sharer.equals(this.sharer)) {
            return;
        }
        close();
        this.sharer = sharer;
        this.stun = stun;
        session++;
        signals.send(sharer, SignalPayload.HELLO, new byte[0]);
        Rtc.EXECUTOR.execute(Rtc::factory); // load libwebrtc while the sharer prepares its offer
    }

    /** Client thread. Ends the direct connection, if any; the server relay continues. */
    public void close() {
        if (sharer == null) {
            return;
        }
        UUID old = sharer;
        signals.send(old, SignalPayload.BYE, new byte[0]);
        setDirect(old, false);
        sharer = null;
        session++;
        Rtc.EXECUTOR.execute(this::closePeer);
    }

    /** Client thread. */
    public void onSignal(UUID from, int kind, byte[] data) {
        if (!from.equals(sharer)) {
            return;
        }
        switch (kind) {
            case SignalPayload.OFFER -> {
                int s = session;
                String stunNow = stun;
                String sdp = new String(data, StandardCharsets.UTF_8);
                Rtc.EXECUTOR.execute(() -> answer(from, sdp, stunNow, s));
            }
            case SignalPayload.BYE -> {
                // The sharer ended it (stopped sharing, or could not load WebRTC). Keep watching through the server.
                setDirect(from, false);
                session++;
                Rtc.EXECUTOR.execute(this::closePeer);
            }
            default -> {
            }
        }
    }

    public boolean isDirect() {
        return direct;
    }

    /** For /ss status: the direct connection's route, or null without one. Completes on a libwebrtc thread. */
    public CompletableFuture<String> describe() {
        CompletableFuture<String> out = new CompletableFuture<>();
        Rtc.EXECUTOR.execute(() -> {
            if (peer == null) {
                out.complete(null);
            } else {
                peer.route().whenComplete((route, e) -> out.complete(route == null ? "?" : route));
            }
        });
        return out;
    }

    // rtc executor
    private void answer(UUID from, String offer, String stun, int s) {
        closePeer();
        PeerConnectionFactory factory = Rtc.factory();
        if (factory == null || s != session) {
            if (factory == null) {
                signals.send(from, SignalPayload.BYE, new byte[0]);
            }
            return;
        }
        try {
            peer = new RtcPeer(factory, stun, state -> onState(from, state, s), transceiver -> {
                if (transceiver.getReceiver().getTrack() instanceof VideoTrack track) {
                    track.addSink(frame -> onFrame(from, frame, s));
                }
            });
            peer.setRemote(true, offer);
            String answer = peer.createLocal(false);
            signals.send(from, SignalPayload.ANSWER, answer.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Rtc.LOG.warn("could not answer {}'s direct connection", from, e);
            closePeer();
            signals.send(from, SignalPayload.BYE, new byte[0]);
        }
    }

    // libwebrtc thread
    private void onFrame(UUID from, VideoFrame frame, int s) {
        if (s != session) {
            frame.release();
            return;
        }
        if (!direct) {
            clientThread.execute(() -> {
                if (s == session) {
                    setDirect(from, true);
                }
            });
        }
        frames.onFrame(from, frame);
    }

    // libwebrtc thread
    private void onState(UUID from, RTCPeerConnectionState state, int s) {
        if (state == RTCPeerConnectionState.CONNECTED) {
            Rtc.EXECUTOR.execute(() -> {
                if (s == session && peer != null) {
                    peer.route().thenAccept(route -> Rtc.LOG.info("direct connection from {}: {}", from, route));
                }
            });
        }
        if (state == RTCPeerConnectionState.DISCONNECTED || state == RTCPeerConnectionState.FAILED
                || state == RTCPeerConnectionState.CLOSED) {
            // DISCONNECTED may recover; until then (and for good otherwise) the server relays again.
            clientThread.execute(() -> {
                if (s == session) {
                    setDirect(from, false);
                }
            });
        }
        if (state == RTCPeerConnectionState.FAILED) {
            Rtc.LOG.info("direct connection from {} failed; watching through the server", from);
            Rtc.EXECUTOR.execute(() -> {
                if (s == session) {
                    closePeer();
                }
            });
        }
    }

    // Client thread.
    private void setDirect(UUID from, boolean on) {
        if (direct != on) {
            direct = on;
            listener.onDirect(from, on);
        }
    }

    // rtc executor
    private void closePeer() {
        if (peer != null) {
            peer.pc.close();
            peer = null;
        }
    }
}
