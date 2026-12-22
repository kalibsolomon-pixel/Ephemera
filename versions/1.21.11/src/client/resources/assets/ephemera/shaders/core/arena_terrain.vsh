#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:globals.glsl>
#moj_import <minecraft:chunksection.glsl>
#moj_import <minecraft:projection.glsl>

layout(std140) uniform EphemeraPages {
    uvec4 Pages[256];
};

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV2;
in vec3 Normal;

uniform sampler2D Sampler2;

out float sphericalVertexDistance;
out float cylindricalVertexDistance;
out vec4 vertexColor;
out vec2 texCoord0;

vec4 minecraft_sample_lightmap(sampler2D lightMap, ivec2 uv) {
    return texture(lightMap, clamp((uv / 256.0) + 0.5 / 16.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0)));
}

void main() {
    // The section comes from the page the vertex is in. Its coordinates wrap, which the difference undoes.
    int page = gl_VertexID >> 10;
    uint entry = Pages[page >> 2][page & 3];
    ivec3 section = ivec3(entry & 1023u, entry >> 20, (entry >> 10) & 1023u);
    ivec3 distance = ((section - (CameraBlockPos >> 4)) << ivec3(22, 20, 22)) >> ivec3(22, 20, 22);
    vec3 pos = Position + vec3(distance * 16 - (CameraBlockPos & 15)) + CameraOffset;
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

    sphericalVertexDistance = fog_spherical_distance(pos);
    cylindricalVertexDistance = fog_cylindrical_distance(pos);
    vertexColor = Color * minecraft_sample_lightmap(Sampler2, UV2);
    texCoord0 = UV0;
}
