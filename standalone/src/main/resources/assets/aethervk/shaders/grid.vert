#version 450
// P3 camera mode: one instanced draw places the cube on a GRID x GRID floor.
// GRID is a specialization constant (run.sh --grid N); 16 when none is given.
// The uniform holds projection * view (no per-cube model matrix needed).
layout(set = 0, binding = 0) uniform Camera { mat4 viewProj; } ubo;
layout(location = 0) in vec3 inPosition;
layout(location = 1) in vec3 inColor;
layout(location = 2) in vec2 inUV;
layout(location = 0) out vec3 fragColor;
layout(location = 1) out vec2 fragUV;

layout(constant_id = 0) const int GRID = 16;
const float SPACING = 3.0;
const float CORNER_HEIGHT = 4.0;

void main() {
    int gx = gl_InstanceIndex % GRID;
    int gz = gl_InstanceIndex / GRID;
    bool corner = (gx == 0 || gx == GRID - 1) && (gz == 0 || gz == GRID - 1);
    float height = corner ? CORNER_HEIGHT : 1.0;
    // Unit cube spans [-0.5, 0.5]: stand it on y = 0 and stretch the corner columns upward.
    vec3 local = vec3(inPosition.x, (inPosition.y + 0.5) * height, inPosition.z);
    vec3 offset = vec3((float(gx) - float(GRID - 1) * 0.5) * SPACING, 0.0,
                       (float(gz) - float(GRID - 1) * 0.5) * SPACING);
    gl_Position = ubo.viewProj * vec4(local + offset, 1.0);
    fragColor = inColor;
    fragUV = inUV;
}
