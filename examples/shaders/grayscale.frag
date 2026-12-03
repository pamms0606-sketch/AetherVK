#version 450

layout(set = 0, binding = 1) uniform sampler2D tex;
layout(location = 0) in vec3 fragColor;
layout(location = 1) in vec2 fragUV;
layout(location = 0) out vec4 outColor;

void main() {
    vec3 source = texture(tex, fragUV).rgb;
    float luminance = dot(source, vec3(0.2126, 0.7152, 0.0722));
    outColor = vec4(vec3(luminance), 1.0);
}
