package io.github.tdual.screenshare.paper.room;

import java.util.BitSet;

/** Where a room is. Positions are a player's feet; no Bukkit dependency so it can be unit tested. */
sealed interface Shape permits Shape.Sphere, Shape.Area {
    boolean contains(double x, double y, double z);

    /** In blocks; when rooms overlap, the smaller one wins. */
    long volume();

    /** Everything within {@code radius} blocks of a point. */
    record Sphere(double x, double y, double z, double radius) implements Shape {
        @Override
        public boolean contains(double px, double py, double pz) {
            double dx = px - x;
            double dy = py - y;
            double dz = pz - z;
            return dx * dx + dy * dy + dz * dz <= radius * radius;
        }

        @Override
        public long volume() {
            return Math.round(4 / 3.0 * Math.PI * radius * radius * radius);
        }
    }

    /** The blocks {@link FloodFill} found, one bit per block of their bounding box. */
    record Area(int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ, BitSet cells) implements Shape {
        boolean has(int x, int y, int z) {
            int dx = x - minX;
            int dy = y - minY;
            int dz = z - minZ;
            if (dx < 0 || dy < 0 || dz < 0 || dx >= sizeX || dy >= sizeY || dz >= sizeZ) {
                return false;
            }
            return cells.get(index(dx, dy, dz));
        }

        int index(int dx, int dy, int dz) {
            return (dy * sizeZ + dz) * sizeX + dx;
        }

        /** Feet or head inside: standing on a carpet or slab puts the feet in a block the fill did not enter. */
        @Override
        public boolean contains(double x, double y, double z) {
            int bx = (int) Math.floor(x);
            int by = (int) Math.floor(y);
            int bz = (int) Math.floor(z);
            return has(bx, by, bz) || has(bx, by + 1, bz);
        }

        @Override
        public long volume() {
            return cells.cardinality();
        }
    }
}
