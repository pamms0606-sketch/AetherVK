package dev.aethervk.vulkan;

import org.joml.FrustumIntersection;
import org.joml.Matrix4f;

/**
 * P3 step 5: CPU frustum culling for the camera-mode grid, per 16x16-cube tile.
 *
 * grid.vert numbers instances tile by tile, so each tile is a contiguous range of TILE*TILE
 * instances. Every frame the tiles' bounding boxes are tested against the camera frustum (its far
 * plane included) and runs of consecutive visible tiles become one instanced draw each.
 * The layout, SPACING and heights here must match grid.vert.
 *
 * AETHERVK_NO_CULL=1 (run.sh --no-cull) draws every tile in a single draw, for comparison.
 */
final class GridCulling {
    static final int TILE = 16;
    static final int INSTANCES_PER_TILE = TILE * TILE;
    private static final float SPACING = 3.0f;
    private static final float CORNER_HEIGHT = 4.0f;
    private static final float HALF_CUBE = 0.5f;

    private final int grid;
    private final int tilesPerSide;
    private final int tileCount;
    private final boolean enabled;
    private final FrustumIntersection frustum = new FrustumIntersection();
    /** Draw ranges, in instances; at most one run per tile. */
    private final int[] firstInstance;
    private final int[] instanceCount;
    private int drawCount;
    private int visibleTiles;
    private long visibleCubes;

    GridCulling(int grid, boolean enabled) {
        this.grid = grid;
        this.tilesPerSide = (grid + TILE - 1) / TILE;
        this.tileCount = tilesPerSide * tilesPerSide;
        this.enabled = enabled;
        int maxRuns = enabled ? (tileCount + 1) / 2 + 1 : 1;
        this.firstInstance = new int[maxRuns];
        this.instanceCount = new int[maxRuns];
    }

    /** Recomputes the draw ranges for this view-projection matrix. */
    void update(Matrix4f viewProj) {
        drawCount = 0;
        visibleTiles = 0;
        visibleCubes = 0;
        if (!enabled) {
            firstInstance[0] = 0;
            instanceCount[0] = tileCount * INSTANCES_PER_TILE;
            drawCount = 1;
            visibleTiles = tileCount;
            visibleCubes = (long) grid * grid;
            return;
        }
        // JOML extracts the near plane for OpenGL's -w..w depth; with this 0..1 projection it lies
        // slightly behind the real one, which only keeps a few more tiles (never drops visible ones).
        frustum.set(viewProj, false);
        float center = (grid - 1) * 0.5f;
        int runStart = -1;
        for (int tile = 0; tile < tileCount; tile++) {
            int tx = tile % tilesPerSide;
            int tz = tile / tilesPerSide;
            int gx0 = tx * TILE;
            int gz0 = tz * TILE;
            int gx1 = Math.min(gx0 + TILE, grid) - 1;
            int gz1 = Math.min(gz0 + TILE, grid) - 1;
            boolean visible = frustum.testAab(
                    (gx0 - center) * SPACING - HALF_CUBE, 0.0f, (gz0 - center) * SPACING - HALF_CUBE,
                    (gx1 - center) * SPACING + HALF_CUBE, CORNER_HEIGHT, (gz1 - center) * SPACING + HALF_CUBE);
            if (visible) {
                visibleTiles++;
                visibleCubes += (long) (gx1 - gx0 + 1) * (gz1 - gz0 + 1);
                if (runStart < 0) {
                    runStart = tile;
                }
            }
            boolean runEnds = runStart >= 0 && (!visible || tile == tileCount - 1);
            if (runEnds) {
                int end = visible ? tile + 1 : tile;
                firstInstance[drawCount] = runStart * INSTANCES_PER_TILE;
                instanceCount[drawCount] = (end - runStart) * INSTANCES_PER_TILE;
                drawCount++;
                runStart = -1;
            }
        }
    }

    int drawCount() {
        return drawCount;
    }

    int[] firstInstances() {
        return firstInstance;
    }

    int[] instanceCounts() {
        return instanceCount;
    }

    String summary() {
        return String.format("culling %s: %d of %d tiles, %d of %d cubes, %d draws",
                enabled ? "on" : "off", visibleTiles, tileCount, visibleCubes, (long) grid * grid, drawCount);
    }
}
