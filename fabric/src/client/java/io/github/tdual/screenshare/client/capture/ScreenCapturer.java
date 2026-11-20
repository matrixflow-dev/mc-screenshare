package io.github.tdual.screenshare.client.capture;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;

/**
 * Lists and grabs the user's monitors and windows.
 * Minecraft runs with {@code java.awt.headless=true}, so {@code java.awt.Robot} is unavailable. By default the desktop
 * capturer bundled with the WebRTC library is used; each platform's screenshot tool is the fallback.
 * Calls may block for a few seconds, so make them off the client thread.
 */
public interface ScreenCapturer extends AutoCloseable {
    /** What can be shared right now, monitors first. */
    List<CaptureSource> list() throws IOException;

    BufferedImage capture(CaptureSource source) throws IOException;

    /** May return an image already scaled down to {@code maxWidth}, when the capturer can do that cheaply. */
    default BufferedImage capture(CaptureSource source, int maxWidth) throws IOException {
        return capture(source);
    }

    /** How frames are captured, for logs and /ss status: {@code native}, {@code command} or {@code testpattern}. */
    default String method() {
        return "command";
    }

    @Override
    default void close() {}

    /** @param mode {@code auto} (built-in capture, screenshot tools if it fails), {@code native} or {@code command} */
    static ScreenCapturer forCurrentOs(String mode) {
        if (Boolean.getBoolean("screenshare.testpattern")) {
            return new TestPatternCapturer();
        }
        return switch (mode) {
            case "native" -> new NativeCapturer();
            case "command" -> commandForCurrentOs();
            default -> new AutoCapturer(ScreenCapturer::commandForCurrentOs);
        };
    }

    /** The screenshot-tool capturers used before the built-in one; kept as a fallback for now. */
    private static ScreenCapturer commandForCurrentOs() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("mac")) {
            return new MacCapturer();
        }
        if (os.contains("win")) {
            return new WindowsCapturer();
        }
        return new LinuxCapturer();
    }
}
