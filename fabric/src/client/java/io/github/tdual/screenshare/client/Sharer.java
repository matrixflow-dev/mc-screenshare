package io.github.tdual.screenshare.client;

import io.github.tdual.screenshare.client.capture.CaptureSource;
import io.github.tdual.screenshare.client.capture.ScreenCapturer;
import io.github.tdual.screenshare.client.rtc.DirectSender;
import io.github.tdual.screenshare.net.ControlPayload;
import io.github.tdual.screenshare.net.FrameChunk;
import io.github.tdual.screenshare.net.FrameUpPayload;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;

/**
 * Captures the chosen monitor or window on a background thread. Every {@code 1/fps} seconds a JPEG goes to the server
 * for watchers it relays to; while any watcher is connected directly, frames are also captured at {@code direct_fps}
 * and sent to them as video. When the server says nobody needs the relay (no watchers, or all of them direct),
 * JPEGs stop and only a keepalive goes to the server; older servers never say so, and get JPEGs throughout.
 */
final class Sharer {
    /** Well inside the plugin's idle timeout (10 s by default). */
    private static final long KEEPALIVE_NANOS = 3_000_000_000L;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "screenshare-capture");
        t.setDaemon(true);
        return t;
    });

    private final DirectSender direct;
    private ScheduledFuture<?> task;
    // Set on the client thread, read on the capture thread.
    private volatile ScreenCapturer capturer;
    private volatile CaptureSource source;
    private int frameId;
    private int failures;
    private long nextJpegNanos;
    /** Set on the client thread when the server says so; until then, assume the relay is needed. */
    private volatile boolean relayNeeded = true;
    // Capture thread only.
    private boolean relayWasNeeded;
    private long nextKeepAliveNanos;

    Sharer(DirectSender direct) {
        this.direct = direct;
    }

    boolean isSharing() {
        return task != null;
    }

    /** Client thread. Whether anyone watches through the server; JPEGs are only sent while someone does. */
    void setRelayNeeded(boolean needed) {
        if (task != null && relayNeeded != needed) {
            ScreenShareClient.LOG.info(needed ? "someone watches through the server; sending frames to it"
                    : "nobody watches through the server; not sending frames to it");
        }
        relayNeeded = needed;
    }

    boolean isRelayNeeded() {
        return relayNeeded;
    }

    /** For /ss status; null when not sharing. */
    String captureMethod() {
        ScreenCapturer c = capturer;
        return c == null ? null : c.method();
    }

    /**
     * @param capturer closed when sharing stops
     * @param onError called on the client thread with a message for the player when sharing has to stop
     */
    void start(Config config, ScreenCapturer capturer, CaptureSource source, Consumer<String> onError) {
        if (task != null) {
            capturer.close();
            return;
        }
        failures = 0;
        nextJpegNanos = 0;
        nextKeepAliveNanos = 0;
        relayNeeded = true; // the first frame is what starts the share on the server
        relayWasNeeded = true;
        this.capturer = capturer;
        this.source = source;
        ScreenShareClient.LOG.info("sharing {} using {} capture", source, capturer.method());
        if (config.direct) {
            direct.start(config.stun, config.directFps);
        }
        long tickMs = Math.round(1000 / Math.max(config.fps, config.direct ? config.directFps : 0));
        // Fixed rate, so a slow capture does not stretch the interval (it never overlaps; late runs just follow on).
        task = executor.scheduleAtFixedRate(() -> tick(config, onError), 0, tickMs, TimeUnit.MILLISECONDS);
    }

    void stop(boolean tellServer) {
        if (task == null) {
            return;
        }
        task.cancel(false);
        task = null;
        direct.stop();
        ScreenCapturer done = capturer;
        capturer = null;
        executor.execute(done::close);
        if (tellServer && ClientPlayNetworking.canSend(ControlPayload.TYPE)) {
            ClientPlayNetworking.send(new ControlPayload(ControlPayload.STOP_SHARING, ""));
        }
    }

    private void tick(Config config, Consumer<String> onError) {
        long now = System.nanoTime();
        boolean relay = relayNeeded;
        if (relay && !relayWasNeeded) {
            nextJpegNanos = 0; // someone just started watching through the server: give them a frame right away
        }
        relayWasNeeded = relay;
        if (!relay && now >= nextKeepAliveNanos) {
            nextKeepAliveNanos = now + KEEPALIVE_NANOS;
            Minecraft.getInstance().execute(() -> {
                if (task != null && ClientPlayNetworking.canSend(ControlPayload.TYPE)) {
                    ClientPlayNetworking.send(new ControlPayload(ControlPayload.KEEPALIVE, ""));
                }
            });
        }
        boolean jpegDue = relay && now >= nextJpegNanos;
        if (!jpegDue && !direct.hasViewers()) {
            return;
        }
        if (jpegDue) {
            nextJpegNanos = now + Math.round(1e9 / config.fps);
        }
        captureOnce(config, onError, jpegDue);
    }

    private void captureOnce(Config config, Consumer<String> onError, boolean sendJpeg) {
        try {
            ScreenCapturer current = capturer;
            if (current == null) {
                return; // stopped
            }
            BufferedImage scaled = FrameEncoder.scale(current.capture(source, config.maxWidth), config.maxWidth);
            direct.push(scaled);
            if (!sendJpeg) {
                failures = 0;
                return;
            }
            byte[] jpeg = FrameEncoder.jpeg(scaled, config.jpegQuality);
            if (jpeg.length > FrameEncoder.MAX_FRAME_BYTES) {
                ScreenShareClient.LOG.warn("frame of {} bytes dropped; lower max_width or jpeg_quality", jpeg.length);
                return;
            }
            List<FrameChunk> chunks = FrameEncoder.split(frameId++, scaled.getWidth(), scaled.getHeight(), jpeg);
            Minecraft.getInstance().execute(() -> {
                if (task == null || !ClientPlayNetworking.canSend(FrameUpPayload.TYPE)) {
                    return;
                }
                for (FrameChunk c : chunks) {
                    ClientPlayNetworking.send(new FrameUpPayload(c));
                }
            });
            failures = 0;
        } catch (Exception e) {
            ScreenShareClient.LOG.warn("screen capture failed", e);
            if (++failures >= 3) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                Minecraft.getInstance().execute(() -> {
                    stop(true);
                    onError.accept(msg);
                });
            }
        }
    }
}
