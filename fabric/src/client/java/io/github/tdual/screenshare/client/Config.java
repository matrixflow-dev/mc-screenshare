package io.github.tdual.screenshare.client;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import net.fabricmc.loader.api.FabricLoader;

/** Settings stored in {@code config/screenshare.properties}. */
public final class Config {
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("screenshare.properties");

    /** Frames per second sent while sharing. Each frame is sent to every watcher, so keep this low. */
    public double fps = 1.0;
    /** Frames are scaled down to at most this width before encoding. */
    public int maxWidth = 1280;
    /** JPEG quality, 0.0 to 1.0. */
    public float jpegQuality = 0.6f;
    /** Send the screen straight to watchers over WebRTC when their PC can be reached; the server relay stays as fallback. */
    public boolean direct = true;
    /** Frames per second for watchers connected directly. Capturing is the limit, not the network. */
    public int directFps = 10;
    /** STUN server used to find a route through NAT for direct connections; empty to use local addresses only. */
    public String stun = "stun:stun.l.google.com:19302";
    /**
     * How screens are captured: {@code auto} uses the capturer built into the WebRTC library and falls back to
     * screenshot tools if it cannot start, {@code native} uses only the former, {@code command} only the latter.
     */
    public String capture = "auto";
    /** Which monitor the picker selects first, starting at 1. Updated whenever a monitor is shared. */
    public int display = 1;

    public static Config load() {
        Config c = new Config();
        Properties p = new Properties();
        if (Files.exists(FILE)) {
            try (Reader r = Files.newBufferedReader(FILE)) {
                p.load(r);
            } catch (IOException e) {
                ScreenShareClient.LOG.warn("could not read {}", FILE, e);
            }
        }
        c.fps = clamp(parse(p, "fps", c.fps), 0.2, 5.0);
        c.maxWidth = (int) clamp(parse(p, "max_width", c.maxWidth), 320, 1920);
        c.jpegQuality = (float) clamp(parse(p, "jpeg_quality", c.jpegQuality), 0.1, 1.0);
        c.display = (int) clamp(parse(p, "display", c.display), 1, 16);
        c.direct = Boolean.parseBoolean(p.getProperty("direct", Boolean.toString(c.direct)).trim());
        c.directFps = (int) clamp(parse(p, "direct_fps", c.directFps), 1, 30);
        c.stun = p.getProperty("stun", c.stun).trim();
        String capture = p.getProperty("capture", c.capture).trim().toLowerCase();
        c.capture = capture.equals("native") || capture.equals("command") ? capture : "auto";
        c.save();
        return c;
    }

    public void save() {
        Properties p = new Properties();
        p.setProperty("fps", Double.toString(fps));
        p.setProperty("max_width", Integer.toString(maxWidth));
        p.setProperty("jpeg_quality", Float.toString(jpegQuality));
        p.setProperty("display", Integer.toString(display));
        p.setProperty("direct", Boolean.toString(direct));
        p.setProperty("direct_fps", Integer.toString(directFps));
        p.setProperty("stun", stun);
        p.setProperty("capture", capture);
        try (Writer w = Files.newBufferedWriter(FILE)) {
            p.store(w, "Screen Share settings. fps: 0.2-5, max_width: 320-1920, jpeg_quality: 0.1-1.0, display: monitor selected first in the picker, "
                    + "direct: true/false, direct_fps: 1-30, stun: STUN server URL or empty, "
                    + "capture: auto/native/command (command = screenshot tools, the old method)");
        } catch (IOException e) {
            ScreenShareClient.LOG.warn("could not write {}", FILE, e);
        }
    }

    private static double parse(Properties p, String key, double fallback) {
        try {
            return Double.parseDouble(p.getProperty(key, Double.toString(fallback)).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
