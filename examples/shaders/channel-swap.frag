#version 450

layout(set = 0, binding = 1) uniform sampler2D tex;
layout(location = 0) in vec3 fragColor;
layout(location = 1) in vec2 fragUV;
layout(location = 0) out vec4 outColor;

void main() {
    vec4 source = texture(tex, fragUV);
    outColor = vec4(source.b, source.g, source.r, source.a) * vec4(fragColor, 1.0);
}
