package io.github.tdual.screenshare.client.rtc;

import java.util.UUID;

/** Sends a WebRTC signal to another player through the server. Callable from any thread. */
@FunctionalInterface
public interface SignalSink {
    void send(UUID peer, int kind, byte[] data);
}
