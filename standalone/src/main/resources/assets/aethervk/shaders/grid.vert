#version 450
// P3 camera mode: instanced draws place the cube on a GRID x GRID floor.
// GRID is a specialization constant (run.sh --grid N); 16 when none is given.
// The uniform holds projection * view (no per-cube model matrix needed).
//
// Instances are numbered tile by tile (P3 step 5, culling): tile t holds instances
// t*TILE*TILE .. t*TILE*TILE + TILE*TILE - 1, row-major inside the tile, and tiles are row-major
// over the grid. That keeps every tile a contiguous instance range, so the CPU can draw only the
// tiles in view (GridCulling.java must use the same layout, SPACING and heights).
// gl_InstanceIndex includes the draw's firstInstance.
layout(set = 0, binding = 0) uniform Camera { mat4 viewProj; } ubo;
layout(location = 0) in vec3 inPosition;
layout(location = 1) in vec3 inColor;
layout(location = 2) in vec2 inUV;
layout(location = 0) out vec3 fragColor;
layout(location = 1) out vec2 fragUV;

layout(constant_id = 0) const int GRID = 16;
const int TILE = 16;
const float SPACING = 3.0;
const float CORNER_HEIGHT = 4.0;

void main() {
    fragColor = inColor;
    fragUV = inUV;
    int tiles = (GRID + TILE - 1) / TILE;
    int tile = gl_InstanceIndex / (TILE * TILE);
    int inTile = gl_InstanceIndex % (TILE * TILE);
    int gx = (tile % tiles) * TILE + inTile % TILE;
    int gz = (tile / tiles) * TILE + inTile / TILE;
    if (gx >= GRID || gz >= GRID) {
        // Padding slot of a partial edge tile (GRID not a multiple of TILE): outside the clip volume.
        gl_Position = vec4(0.0, 0.0, 2.0, 1.0);
        return;
    }
    bool corner = (gx == 0 || gx == GRID - 1) && (gz == 0 || gz == GRID - 1);
    float height = corner ? CORNER_HEIGHT : 1.0;
    // Unit cube spans [-0.5, 0.5]: stand it on y = 0 and stretch the corner columns upward.
    vec3 local = vec3(inPosition.x, (inPosition.y + 0.5) * height, inPosition.z);
    vec3 offset = vec3((float(gx) - float(GRID - 1) * 0.5) * SPACING, 0.0,
                       (float(gz) - float(GRID - 1) * 0.5) * SPACING);
    gl_Position = ubo.viewProj * vec4(local + offset, 1.0);
}
