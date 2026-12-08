package io.github.tdual.screenshare.net;

import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * Both directions: one step of setting up a direct WebRTC connection between a sharer and a watcher.
 * Sent to the server, {@code peer} is the recipient; from the server, it is the sender. {@code data} is an SDP or empty.
 */
public record SignalPayload(UUID peer, int kind, byte[] data) implements CustomPacketPayload {
    /** Watcher to sharer: I see your screen and can take it directly. */
    public static final int HELLO = 1;
    public static final int OFFER = 2;
    public static final int ANSWER = 3;
    /** Either side: the direct connection is over. */
    public static final int BYE = 4;
    /** Matches the plugin's limit; an SDP with all candidates is about 5 KB. */
    public static final int MAX_DATA = 16_000;

    public static final Type<SignalPayload> TYPE = new Type<>(Channels.SIGNAL);
    public static final StreamCodec<FriendlyByteBuf, SignalPayload> CODEC = StreamCodec.of(
            (buf, p) -> {
                Codecs.writeUuid(buf, p.peer);
                buf.writeByte(p.kind);
                Codecs.writeBytes(buf, p.data);
            },
            buf -> new SignalPayload(Codecs.readUuid(buf), buf.readByte(), Codecs.readBytes(buf, MAX_DATA)));

    @Override
    public Type<SignalPayload> type() {
        return TYPE;
    }
}
