package io.github.tdual.screenshare.client.rtc;

import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.RTCConfiguration;
import dev.onvoid.webrtc.RTCIceServer;
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads libwebrtc on first use. If the native library cannot be loaded on this machine,
 * {@link #factory()} returns null and the mod keeps using the server relay.
 */
public final class Rtc {
    static final Logger LOG = LoggerFactory.getLogger("screenshare");

    /** All WebRTC setup runs here, so blocking on libwebrtc's callbacks never stalls the game. */
    static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "screenshare-rtc");
        t.setDaemon(true);
        return t;
    });

    private static PeerConnectionFactory factory;
    private static boolean failed;

    private Rtc() {}

    /** Null when WebRTC is unavailable. Call off the client thread: the first call loads a large native library. */
    static synchronized PeerConnectionFactory factory() {
        if (factory == null && !failed) {
            try {
                long t0 = System.nanoTime();
                // No microphone or speakers: we only send video, and opening audio devices may ask for permission.
                factory = new PeerConnectionFactory(new HeadlessAudioDeviceModule());
                LOG.info("WebRTC loaded in {} ms", (System.nanoTime() - t0) / 1_000_000);
            } catch (Throwable e) {
                failed = true;
                LOG.warn("WebRTC is not available on this machine; screens go through the server instead", e);
            }
        }
        return factory;
    }

    /** For /ss status: whether libwebrtc has been loaded, failed to load, or not been needed yet. */
    public static synchronized String state() {
        return factory != null ? "loaded" : failed ? "unavailable" : "not_loaded";
    }

    static RTCConfiguration config(String stun) {
        RTCConfiguration config = new RTCConfiguration();
        config.iceServers = new ArrayList<>();
        if (!stun.isBlank()) {
            RTCIceServer server = new RTCIceServer();
            server.urls = List.of(stun.trim());
            config.iceServers.add(server);
        }
        return config;
    }
}
