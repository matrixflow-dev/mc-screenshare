package io.github.tdual.screenshare.paper.room;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Finds the space enclosed by walls, floor, ceiling and doors around a starting block, by spreading through open
 * blocks in the six directions. If the spread gets too far from the start, the space is not closed (an open door
 * frame, a window gap, or no roof). No Bukkit dependency so it can be unit tested.
 */
final class FloodFill {
    enum Cell { OPEN, WALL, OUTSIDE }

    /** What is at a block: OPEN to spread through, WALL to stop at, OUTSIDE for open sky or what cannot be checked. */
    interface Blocks {
        Cell at(int x, int y, int z);
    }

    enum Failure {
        /** The player is standing inside walls (or the start could not be checked). */
        START_BLOCKED,
        /** The space leaks to the outside or reaches beyond the distance limits. */
        NOT_CLOSED,
        /** More blocks than allowed: a large room, or a leak into a large roofed space such as a cave. */
        TOO_BIG
    }

    static final class Failed extends Exception {
        final Failure reason;

        Failed(Failure reason) {
            super(reason.name());
            this.reason = reason;
        }
    }

    private static final int[][] DIRECTIONS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
    /** Offsets from the start are packed into one long, 21 bits each. */
    private static final int BIAS = 1 << 20;

    private FloodFill() {}

    /**
     * @param maxHorizontal how far, in x or z, the space may reach from the start
     * @param maxVertical how far up or down it may reach
     */
    static Shape.Area fill(Blocks blocks, int x, int y, int z, int maxBlocks, int maxHorizontal, int maxVertical)
            throws Failed {
        if (blocks.at(x, y, z) != Cell.OPEN) {
            y++; // feet in a carpet or slab: start at head height
            if (blocks.at(x, y, z) != Cell.OPEN) {
                throw new Failed(Failure.START_BLOCKED);
            }
        }
        Set<Long> seen = new HashSet<>(); // open blocks and the walls around them
        List<int[]> open = new ArrayList<>();
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        seen.add(pack(0, 0, 0));
        queue.add(new int[] {x, y, z});
        while (!queue.isEmpty()) {
            int[] p = queue.poll();
            open.add(p);
            if (open.size() > maxBlocks) {
                throw new Failed(Failure.TOO_BIG);
            }
            for (int[] d : DIRECTIONS) {
                int nx = p[0] + d[0];
                int ny = p[1] + d[1];
                int nz = p[2] + d[2];
                if (!seen.add(pack(nx - x, ny - y, nz - z))) {
                    continue;
                }
                Cell c = blocks.at(nx, ny, nz);
                if (c == Cell.WALL) {
                    continue;
                }
                if (c == Cell.OUTSIDE || Math.abs(nx - x) > maxHorizontal || Math.abs(nz - z) > maxHorizontal
                        || Math.abs(ny - y) > maxVertical) {
                    throw new Failed(Failure.NOT_CLOSED);
                }
                queue.add(new int[] {nx, ny, nz});
            }
        }
        int minX = x, minY = y, minZ = z, maxX = x, maxY = y, maxZ = z;
        for (int[] p : open) {
            minX = Math.min(minX, p[0]);
            minY = Math.min(minY, p[1]);
            minZ = Math.min(minZ, p[2]);
            maxX = Math.max(maxX, p[0]);
            maxY = Math.max(maxY, p[1]);
            maxZ = Math.max(maxZ, p[2]);
        }
        Shape.Area area = new Shape.Area(minX, minY, minZ, maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1, new BitSet());
        for (int[] p : open) {
            area.cells().set(area.index(p[0] - minX, p[1] - minY, p[2] - minZ));
        }
        return area;
    }

    private static long pack(int dx, int dy, int dz) {
        return ((long) (dx + BIAS) << 42) | ((long) (dy + BIAS) << 21) | (dz + BIAS);
    }
}
