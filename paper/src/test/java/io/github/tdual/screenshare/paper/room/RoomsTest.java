package io.github.tdual.screenshare.paper.room;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RoomsTest {
    /** Air with the given walls, under a roof everywhere unless {@code skyBelowX} says otherwise. */
    private static final class World implements FloodFill.Blocks {
        final Set<String> walls = new HashSet<>();
        /** Columns with x below this are open sky (outside). */
        int skyBelowX = Integer.MIN_VALUE;

        @Override
        public FloodFill.Cell at(int x, int y, int z) {
            if (walls.contains(x + "," + y + "," + z)) {
                return FloodFill.Cell.WALL;
            }
            return x < skyBelowX ? FloodFill.Cell.OUTSIDE : FloodFill.Cell.OPEN;
        }

        void wall(int x, int y, int z) {
            walls.add(x + "," + y + "," + z);
        }

        void open(int x, int y, int z) {
            walls.remove(x + "," + y + "," + z);
        }

        /** A hollow box: walls on the outer shell of [x0,x1]×[y0,y1]×[z0,z1], air inside. */
        void box(int x0, int y0, int z0, int x1, int y1, int z1) {
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        if (x == x0 || x == x1 || y == y0 || y == y1 || z == z0 || z == z1) {
                            wall(x, y, z);
                        }
                    }
                }
            }
        }
    }

    @Test
    void closedRoomIsFilled() throws Exception {
        World w = new World();
        w.box(0, 0, 0, 6, 4, 5); // inside: 5 × 3 × 4
        Shape.Area a = FloodFill.fill(w, 2, 1, 2, 1000, 48, 24);
        assertEquals(5 * 3 * 4, a.volume());
        assertTrue(a.contains(1.5, 1.0, 1.5));
        assertFalse(a.contains(7.5, 1.0, 2.5));
    }

    @Test
    void aDoorwayLeaksUnlessADoorFillsIt() throws Exception {
        World w = new World();
        w.box(0, 0, 0, 6, 4, 5);
        w.open(0, 1, 2); // doorway, two blocks high
        w.open(0, 2, 2);
        w.skyBelowX = 0; // outdoors beyond the doorway
        FloodFill.Failed leak = assertThrows(FloodFill.Failed.class, () -> FloodFill.fill(w, 2, 1, 2, 1000, 20, 10));
        assertEquals(FloodFill.Failure.NOT_CLOSED, leak.reason);
        w.skyBelowX = Integer.MIN_VALUE; // a roofed space beyond: stopped by the distance limit
        leak = assertThrows(FloodFill.Failed.class, () -> FloodFill.fill(w, 2, 1, 2, 1_000_000, 20, 10));
        assertEquals(FloodFill.Failure.NOT_CLOSED, leak.reason);
        w.wall(0, 1, 2); // the door (open or shut, it counts as a wall)
        w.wall(0, 2, 2);
        assertEquals(60, FloodFill.fill(w, 2, 1, 2, 1000, 20, 10).volume());
    }

    @Test
    void twoRoomsSplitByADoorAreSeparate() throws Exception {
        World w = new World();
        w.box(0, 0, 0, 10, 4, 5);
        for (int y = 1; y <= 3; y++) {
            for (int z = 1; z <= 4; z++) {
                w.wall(5, y, z); // partition with a door in it (the door is a wall too)
            }
        }
        Shape.Area left = FloodFill.fill(w, 2, 1, 2, 1000, 48, 24);
        assertEquals(4 * 3 * 4, left.volume());
        assertFalse(left.contains(7.5, 1.0, 2.5));
    }

    @Test
    void tooBigAndStartBlocked() {
        World w = new World();
        w.box(0, 0, 0, 30, 4, 30);
        assertEquals(FloodFill.Failure.TOO_BIG,
                assertThrows(FloodFill.Failed.class, () -> FloodFill.fill(w, 5, 1, 5, 100, 48, 24)).reason);
        w.wall(5, 1, 5);
        w.wall(5, 2, 5);
        assertEquals(FloodFill.Failure.START_BLOCKED,
                assertThrows(FloodFill.Failed.class, () -> FloodFill.fill(w, 5, 1, 5, 10_000, 48, 24)).reason);
    }

    @Test
    void feetInACarpetStartAtHeadHeight() throws Exception {
        World w = new World();
        w.box(0, 0, 0, 6, 4, 5);
        for (int x = 1; x <= 5; x++) {
            for (int z = 1; z <= 4; z++) {
                w.wall(x, 1, z); // carpet layer
            }
        }
        Shape.Area a = FloodFill.fill(w, 2, 1, 2, 1000, 48, 24);
        assertEquals(5 * 2 * 4, a.volume());
        assertTrue(a.contains(2.5, 1.0625, 2.5)); // standing on the carpet: feet in it, head inside the room
    }

    @Test
    void smallestRoomWinsAndNamesIgnoreCase() {
        Rooms rooms = new Rooms();
        rooms.add(new Rooms.Room("Hall", "world", new Shape.Sphere(0, 64, 0, 20)));
        rooms.add(new Rooms.Room("会議室", "world", new Shape.Sphere(5, 64, 0, 3)));
        assertFalse(rooms.add(new Rooms.Room("hall", "world", new Shape.Sphere(0, 0, 0, 1))));
        assertEquals("会議室", rooms.at("world", 5, 64, 1).name());
        assertEquals("Hall", rooms.at("world", -5, 64, 0).name());
        assertNull(rooms.at("world_nether", 5, 64, 1));
        assertNull(rooms.at("world", 50, 64, 0));
        assertEquals(Rooms.groupId("Hall"), Rooms.groupId("HALL"));
        assertTrue(Rooms.validName("会議室"));
        assertFalse(Rooms.validName("a.b"));
        assertFalse(Rooms.validName("a b"));
    }
}
