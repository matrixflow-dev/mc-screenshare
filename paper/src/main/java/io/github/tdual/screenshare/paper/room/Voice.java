package io.github.tdual.screenshare.paper.room;

import java.util.UUID;

/**
 * What rooms do to voice chat. Kept free of Simple Voice Chat types, so rooms still load (without voice) on a server
 * that does not have it; only {@link RoomVoice} touches its API.
 */
interface Voice {
    Voice NONE = new Voice() {
        @Override
        public void apply(UUID player, Rooms.Room room) {}

        @Override
        public void removed(Rooms.Room room) {}

        @Override
        public boolean active() {
            return false;
        }
    };

    /** Main thread. Puts the player in {@code room}'s voice group, or out of every room's group when null. */
    void apply(UUID player, Rooms.Room room);

    /** Main thread. The room was deleted; its group goes, and its members go back to proximity chat. */
    void removed(Rooms.Room room);

    boolean active();
}
