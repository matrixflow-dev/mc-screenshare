package io.github.tdual.screenshare.client.rtc;

import dev.onvoid.webrtc.CreateSessionDescriptionObserver;
import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.PeerConnectionObserver;
import dev.onvoid.webrtc.RTCAnswerOptions;
import dev.onvoid.webrtc.RTCDegradationPreference;
import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.RTCIceGatheringState;
import dev.onvoid.webrtc.RTCOfferOptions;
import dev.onvoid.webrtc.RTCPeerConnection;
import dev.onvoid.webrtc.RTCPeerConnectionState;
import dev.onvoid.webrtc.RTCRtpEncodingParameters;
import dev.onvoid.webrtc.RTCRtpSendParameters;
import dev.onvoid.webrtc.RTCRtpSender;
import dev.onvoid.webrtc.RTCRtpTransceiver;
import dev.onvoid.webrtc.RTCSdpType;
import dev.onvoid.webrtc.RTCSessionDescription;
import dev.onvoid.webrtc.RTCStats;
import dev.onvoid.webrtc.RTCStatsReport;
import dev.onvoid.webrtc.SetSessionDescriptionObserver;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One WebRTC connection, with libwebrtc's callbacks turned into blocking calls.
 * Blocking methods must run on {@link Rtc#EXECUTOR}, never on the client thread.
 */
final class RtcPeer implements PeerConnectionObserver {
    /** How long to wait for our own candidates (STUN answers in well under a second when reachable). */
    private static final long GATHER_TIMEOUT_MS = 3000;

    final RTCPeerConnection pc;
    private final CountDownLatch gathered = new CountDownLatch(1);
    private final Consumer<RTCPeerConnectionState> onState;
    private final Consumer<RTCRtpTransceiver> onTrack;

    /** Both callbacks run on libwebrtc's threads. */
    RtcPeer(PeerConnectionFactory factory, String stun, Consumer<RTCPeerConnectionState> onState,
            Consumer<RTCRtpTransceiver> onTrack) {
        this.onState = onState;
        this.onTrack = onTrack;
        this.pc = factory.createPeerConnection(Rtc.config(stun), this);
    }

    @Override
    public void onIceCandidate(RTCIceCandidate candidate) {
        // Not sent one by one: they are collected into the local description (see createLocal).
    }

    @Override
    public void onIceGatheringChange(RTCIceGatheringState state) {
        if (state == RTCIceGatheringState.COMPLETE) {
            gathered.countDown();
        }
    }

    @Override
    public void onConnectionChange(RTCPeerConnectionState state) {
        onState.accept(state);
    }

    @Override
    public void onTrack(RTCRtpTransceiver transceiver) {
        onTrack.accept(transceiver);
    }

    /**
     * Creates and applies an offer or answer, then waits for ICE gathering so the returned SDP carries every
     * candidate. One offer and one answer are then the whole exchange through the server.
     */
    String createLocal(boolean offer) throws Exception {
        CompletableFuture<RTCSessionDescription> created = new CompletableFuture<>();
        CreateSessionDescriptionObserver obs = new CreateSessionDescriptionObserver() {
            @Override
            public void onSuccess(RTCSessionDescription d) {
                created.complete(d);
            }

            @Override
            public void onFailure(String error) {
                created.completeExceptionally(new IllegalStateException(error));
            }
        };
        if (offer) {
            pc.createOffer(new RTCOfferOptions(), obs);
        } else {
            pc.createAnswer(new RTCAnswerOptions(), obs);
        }
        CompletableFuture<Void> set = new CompletableFuture<>();
        pc.setLocalDescription(created.get(10, TimeUnit.SECONDS), observer(set));
        set.get(10, TimeUnit.SECONDS);
        gathered.await(GATHER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        return pc.getLocalDescription().sdp;
    }

    void setRemote(boolean offer, String sdp) throws Exception {
        CompletableFuture<Void> set = new CompletableFuture<>();
        pc.setRemoteDescription(new RTCSessionDescription(offer ? RTCSdpType.OFFER : RTCSdpType.ANSWER, sdp), observer(set));
        set.get(10, TimeUnit.SECONDS);
    }

    /**
     * libwebrtc treats a track like a camera by default: on a tight bandwidth estimate it lowers the resolution and
     * starts from about 300 kbit/s, which makes text unreadable for the first 10+ seconds. For a screen, keep the
     * resolution and let the frame rate drop instead, and start the estimate higher.
     */
    void tuneForScreen(RTCRtpSender sender, int fps) {
        RTCRtpSendParameters params = sender.getParameters();
        params.degradationPreference = RTCDegradationPreference.MAINTAIN_RESOLUTION;
        for (RTCRtpEncodingParameters e : params.encodings) {
            e.maxFramerate = (double) fps;
            e.maxBitrate = 2_500_000;
        }
        sender.setParameters(params);
        pc.setBitrate(300_000, 1_500_000, 2_500_000);
    }

    /**
     * How this connection actually runs, e.g. {@code host udp 192.168.1.20 <-> host udp 192.168.1.31, rtt 3 ms}.
     * host = same network; srflx/prflx = across NAT, found with STUN's help (still direct); relay = through a TURN server.
     */
    CompletableFuture<String> route() {
        CompletableFuture<String> out = new CompletableFuture<>();
        pc.getStats(report -> out.complete(route(report)));
        return out.orTimeout(3, TimeUnit.SECONDS);
    }

    private static String route(RTCStatsReport report) {
        Map<String, RTCStats> all = report.getStats();
        for (RTCStats s : all.values()) {
            Map<String, Object> a = s.getAttributes();
            if (s.getType().name().equals("CANDIDATE_PAIR") && "succeeded".equals(String.valueOf(a.get("state")))
                    && Boolean.TRUE.equals(a.get("nominated"))) {
                Object rtt = a.get("currentRoundTripTime");
                return candidate(all.get(String.valueOf(a.get("localCandidateId")))) + " <-> "
                        + candidate(all.get(String.valueOf(a.get("remoteCandidateId"))))
                        + (rtt instanceof Number n ? String.format(", rtt %.0f ms", n.doubleValue() * 1000) : "");
            }
        }
        return "no connected route";
    }

    private static String candidate(RTCStats c) {
        if (c == null) {
            return "?";
        }
        Map<String, Object> a = c.getAttributes();
        return a.get("candidateType") + " " + a.get("protocol") + " " + a.get("address");
    }

    private static SetSessionDescriptionObserver observer(CompletableFuture<Void> done) {
        return new SetSessionDescriptionObserver() {
            @Override
            public void onSuccess() {
                done.complete(null);
            }

            @Override
            public void onFailure(String error) {
                done.completeExceptionally(new IllegalStateException(error));
            }
        };
    }
}
