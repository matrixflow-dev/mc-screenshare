package io.github.tdual.screenshare.client.capture;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tries libwebrtc's capturer first and falls back to the screenshot tools if it cannot be loaded or finds nothing.
 * The choice is made once, when listing; the two use different source ids, so it cannot switch in the middle of sharing.
 */
final class AutoCapturer implements ScreenCapturer {
    private static final Logger LOG = LoggerFactory.getLogger("screenshare");

    private final Supplier<ScreenCapturer> fallback;
    private ScreenCapturer current;
    private boolean isNative;

    AutoCapturer(Supplier<ScreenCapturer> fallback) {
        this.fallback = fallback;
    }

    @Override
    public synchronized List<CaptureSource> list() throws IOException {
        if (current == null) {
            try {
                ScreenCapturer n = new NativeCapturer();
                try {
                    List<CaptureSource> found = n.list();
                    current = n;
                    isNative = true;
                    return found;
                } catch (Exception e) {
                    n.close();
                    throw e;
                }
            } catch (Throwable e) { // UnsatisfiedLinkError when the native library is missing for this OS
                LOG.warn("built-in screen capture is not available; using screenshot tools instead", e);
                current = fallback.get();
            }
        }
        return current.list();
    }

    @Override
    public BufferedImage capture(CaptureSource source) throws IOException {
        return capture(source, Integer.MAX_VALUE);
    }

    @Override
    public BufferedImage capture(CaptureSource source, int maxWidth) throws IOException {
        ScreenCapturer c;
        synchronized (this) {
            c = current;
        }
        if (c == null) {
            throw new IOException("list() first");
        }
        try {
            return c.capture(source, maxWidth);
        } catch (IOException e) {
            if (!isNative) {
                throw e;
            }
            throw new IOException(e.getMessage() + " (to use screenshot tools instead, set capture=command in config/screenshare.properties)", e);
        }
    }

    /** Decided when listing; until then, the built-in capturer is what will be tried. */
    @Override
    public synchronized String method() {
        return current == null ? "native" : current.method();
    }

    @Override
    public synchronized void close() {
        if (current != null) {
            current.close();
        }
    }
}
