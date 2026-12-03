package io.github.tdual.screenshare.paper;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Byte layouts shared with the client mod (see the mod's {@code net} package).
 * Big-endian; strings are a 2-byte length followed by UTF-8.
 */
final class Wire {
    static final String FRAME_UP = "screenshare:frame_up";
    static final String FRAME_DOWN = "screenshare:frame_down";
    static final String CONTROL = "screenshare:control";
    static final String STATE = "screenshare:state";
    static final String SIGNAL = "screenshare:signal";

    static final int MAX_CHUNK_DATA = 30_000;
    static final int MAX_CHUNKS = 64;

    static final int OP_STOP_SHARING = 1;
    static final int OP_WATCH = 2;
    static final int OP_UNWATCH = 3;
    /** The watcher now gets this sharer's screen directly (WebRTC); stop relaying its frames. Target: sharer UUID. */
    static final int OP_DIRECT_ON = 4;
    /** The direct connection ended; relay frames again. Target: sharer UUID. */
    static final int OP_DIRECT_OFF = 5;
    /** A sharer that is not sending frames (nobody needs the relay) is still sharing. */
    static final int OP_KEEPALIVE = 6;

    static final int SIGNAL_HELLO = 1;
    static final int SIGNAL_OFFER = 2;
    static final int SIGNAL_ANSWER = 3;
    static final int SIGNAL_BYE = 4;
    /** An SDP offer or answer with all candidates is about 5 KB. */
    static final int MAX_SIGNAL_DATA = 16_000;

    static final int STATE_STOPPED = 0;
    static final int STATE_STARTED = 1;
    /**
     * Sent only to the sharer: someone needs (2) or nobody needs (3) its frames through the server. Only clients
     * listening on {@link #SIGNAL} get these; 0.1.0 clients read any unknown op as "stopped".
     */
    static final int STATE_RELAY_ON = 2;
    static final int STATE_RELAY_OFF = 3;

    private Wire() {}

    /** Checks that a frame_up message is well formed. Returns the JPEG slice length, or -1 if invalid. */
    static int validateChunk(byte[] msg) {
        try {
            ByteBuffer b = ByteBuffer.wrap(msg);
            b.getInt(); // frame id
            int index = Short.toUnsignedInt(b.getShort());
            int count = Short.toUnsignedInt(b.getShort());
            int width = Short.toUnsignedInt(b.getShort());
            int height = Short.toUnsignedInt(b.getShort());
            int len = b.getInt();
            if (count == 0 || count > MAX_CHUNKS || index >= count) {
                return -1;
            }
            if (width == 0 || height == 0 || width > 4096 || height > 4096) {
                return -1;
            }
            if (len < 0 || len > MAX_CHUNK_DATA || len != b.remaining()) {
                return -1;
            }
            return len;
        } catch (BufferUnderflowException e) {
            return -1;
        }
    }

    /** frame_down = sharer UUID, sharer name, then the frame_up message unchanged. */
    static byte[] frameDown(UUID sharer, String name, byte[] chunk) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(chunk.length + 40);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            writeUuid(out, sharer);
            writeString(out, name);
            out.write(chunk);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    static byte[] state(int op, UUID sharer, String name) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(40);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(op);
            writeUuid(out, sharer);
            writeString(out, name);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    record Control(int op, String target) {}

    /** Returns null if the message is malformed. */
    static Control control(byte[] msg) {
        try {
            ByteBuffer b = ByteBuffer.wrap(msg);
            int op = b.get();
            int len = Short.toUnsignedInt(b.getShort());
            if (len > 64 || len != b.remaining()) {
                return null;
            }
            byte[] s = new byte[len];
            b.get(s);
            return new Control(op, new String(s, StandardCharsets.UTF_8));
        } catch (BufferUnderflowException e) {
            return null;
        }
    }

    /** signal = peer UUID, kind, then 4-byte length and data. The client names the recipient; we replace it with the sender. */
    record Signal(UUID peer, int kind, byte[] data) {}

    /** Returns null if the message is malformed. */
    static Signal signal(byte[] msg) {
        try {
            ByteBuffer b = ByteBuffer.wrap(msg);
            UUID peer = new UUID(b.getLong(), b.getLong());
            int kind = b.get();
            int len = b.getInt();
            if (kind < SIGNAL_HELLO || kind > SIGNAL_BYE || len < 0 || len > MAX_SIGNAL_DATA || len != b.remaining()) {
                return null;
            }
            byte[] data = new byte[len];
            b.get(data);
            return new Signal(peer, kind, data);
        } catch (BufferUnderflowException e) {
            return null;
        }
    }

    static byte[] signal(UUID peer, int kind, byte[] data) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(data.length + 21);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            writeUuid(out, peer);
            out.writeByte(kind);
            out.writeInt(data.length);
            out.write(data);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    /** Parses the UUID carried as a control target, or returns null. */
    static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void writeUuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeShort(b.length);
        out.write(b);
    }
}
