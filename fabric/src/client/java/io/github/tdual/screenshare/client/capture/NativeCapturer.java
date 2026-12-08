package io.github.tdual.screenshare.client.capture;

import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoFrameBuffer;
import dev.onvoid.webrtc.media.video.desktop.DesktopCapturer;
import dev.onvoid.webrtc.media.video.desktop.DesktopSource;
import dev.onvoid.webrtc.media.video.desktop.WindowCapturer;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * libwebrtc's own desktop capturer, bundled with the WebRTC library: CGDisplayStream/IOSurface on macOS, XShm on X11,
 * PipeWire (with the system's sharing dialog) on Wayland, DXGI on Windows. It reads frames straight from the OS
 * instead of starting a screenshot tool for every frame, so it keeps up with {@code direct_fps}.
 * <p>
 * libwebrtc expects one thread per capturer (and on macOS, a run loop it pumps in {@code captureFrame}),
 * so every call runs on a thread of our own.
 */
final class NativeCapturer implements ScreenCapturer {
    private static final Logger LOG = LoggerFactory.getLogger("screenshare");
    /** The first frames after selecting a source are often "try again" (no frame from the OS yet). */
    private static final int TEMPORARY_RETRIES = 20;
    private static final long RETRY_SLEEP_MS = 25;

    private final ExecutorService thread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "screenshare-native-capture");
        t.setDaemon(true);
        return t;
    });

    // Capture thread only.
    private DesktopCapturer screens;
    private DesktopCapturer windows;
    private CaptureSource selectedScreen;
    private CaptureSource selectedWindow;
    /** Set by the capture callback, which libwebrtc normally calls on this thread inside captureFrame(). */
    private volatile DesktopCapturer.Result lastResult;
    private volatile VideoFrame lastFrame;
    private byte[] argb = new byte[0];

    @Override
    public List<CaptureSource> list() throws IOException {
        return call(() -> {
            List<CaptureSource> out = new ArrayList<>();
            for (DesktopSource s : screens().getDesktopSources()) {
                out.add(new CaptureSource(CaptureSource.Kind.DISPLAY, Long.toString(s.id), s.title == null ? "" : s.title.trim()));
            }
            if (out.isEmpty()) {
                throw new IOException("no screens found");
            }
            // On Wayland the window list would open the system's sharing dialog a second time; the screen dialog
            // already lets the user pick a window there.
            if (System.getenv("WAYLAND_DISPLAY") == null) {
                try {
                    for (DesktopSource s : windows().getDesktopSources()) {
                        if (s.title != null && !s.title.isBlank()) {
                            out.add(new CaptureSource(CaptureSource.Kind.WINDOW, Long.toString(s.id), s.title.trim()));
                        }
                    }
                } catch (Exception e) {
                    LOG.debug("could not list windows", e);
                }
            }
            return out;
        });
    }

    @Override
    public BufferedImage capture(CaptureSource source) throws IOException {
        return capture(source, Integer.MAX_VALUE);
    }

    @Override
    public BufferedImage capture(CaptureSource source, int maxWidth) throws IOException {
        return call(() -> grab(source, maxWidth));
    }

    @Override
    public String method() {
        return "native";
    }

    @Override
    public void close() {
        thread.execute(() -> {
            dispose(screens);
            dispose(windows);
            screens = null;
            windows = null;
        });
        thread.shutdown();
    }

    // Capture thread.
    private BufferedImage grab(CaptureSource source, int maxWidth) throws Exception {
        boolean window = source.kind() == CaptureSource.Kind.WINDOW;
        DesktopCapturer capturer = window ? windows() : screens();
        if (!source.equals(window ? selectedWindow : selectedScreen)) {
            // DESKTOP is never listed here, but the ids are libwebrtc's own, so -1 (all screens) works too.
            long id = source.kind() == CaptureSource.Kind.DESKTOP ? -1 : Long.parseLong(source.id());
            capturer.selectSource(new DesktopSource(source.name(), id));
            if (window) {
                selectedWindow = source;
            } else {
                selectedScreen = source;
            }
        }
        for (int attempt = 0; ; attempt++) {
            lastResult = null;
            lastFrame = null;
            capturer.captureFrame(); // calls back on this thread before returning
            VideoFrame frame = lastFrame;
            if (frame != null) {
                try {
                    return toImage(frame.buffer, maxWidth);
                } finally {
                    frame.release();
                }
            }
            if (lastResult == DesktopCapturer.Result.ERROR_PERMANENT) {
                throw new IOException(window ? "this window cannot be captured (closed?)" : "this screen cannot be captured");
            }
            if (attempt >= TEMPORARY_RETRIES) {
                throw new IOException("no frame from the screen yet");
            }
            Thread.sleep(RETRY_SLEEP_MS);
        }
    }

    /** Scales in native code first (much cheaper than Java2D at full size), then copies out as TYPE_INT_RGB. */
    private BufferedImage toImage(VideoFrameBuffer buffer, int maxWidth) throws Exception {
        int w = buffer.getWidth();
        int h = buffer.getHeight();
        VideoFrameBuffer scaled = buffer;
        if (w > maxWidth) {
            int sw = maxWidth & ~1;
            int sh = Math.max(2, Math.round(h * (sw / (float) w)) & ~1);
            scaled = buffer.cropAndScale(0, 0, w, h, sw, sh);
            w = sw;
            h = sh;
        }
        try {
            if (argb.length != w * h * 4) {
                argb = new byte[w * h * 4];
            }
            // libyuv's "ARGB" is B,G,R,A in memory: little-endian 0xAARRGGBB ints, which TYPE_INT_RGB reads as is.
            VideoBufferConverter.convertFromI420(scaled, argb, FourCC.ARGB);
        } finally {
            if (scaled != buffer) {
                scaled.release();
            }
        }
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int[] pixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        ByteBuffer.wrap(argb).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels);
        return img;
    }

    // Capture thread.
    private DesktopCapturer screens() {
        if (screens == null) {
            screens = started(new dev.onvoid.webrtc.media.video.desktop.ScreenCapturer());
        }
        return screens;
    }

    // Capture thread.
    private DesktopCapturer windows() {
        if (windows == null) {
            windows = started(new WindowCapturer());
        }
        return windows;
    }

    private DesktopCapturer started(DesktopCapturer capturer) {
        capturer.start((result, frame) -> {
            if (lastFrame != null) {
                lastFrame.release(); // should not happen: one frame per captureFrame()
            }
            lastResult = result;
            lastFrame = frame;
        });
        return capturer;
    }

    private static void dispose(DesktopCapturer capturer) {
        if (capturer != null) {
            capturer.dispose();
        }
    }

    private <T> T call(Callable<T> task) throws IOException {
        try {
            return thread.submit(task).get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException(cause.getMessage() == null ? cause.toString() : cause.getMessage(), cause);
        } catch (TimeoutException e) {
            throw new IOException("screen capture timed out", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (RejectedExecutionException e) {
            throw new IOException("capturer closed", e);
        }
    }
}
