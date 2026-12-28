#version 330
#extension GL_ARB_separate_shader_objects : require

// Instanced twin of minecraft:core/entity.vsh (26.3+): the same includes, samplers, defines and outputs,
// so the vanilla entity.fsh runs unchanged. Geometry is the model's local cubes; each instance
// reads its tint, lightmap and overlay coordinates, UV mapping and per-part poses from a texel
// buffer bound whole, starting at EphemeraInstanceInfo.x (firstInstance is always 0).

#if defined(PER_FACE_LIGHTING) || !defined(NO_CARDINAL_LIGHTING)
#include <minecraft:light.glsl>
#endif
#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in ivec2 PartFace;

layout(std140) uniform EphemeraInstanceInfo {
    ivec4 InstanceInfo;
};

uniform usamplerBuffer EphemeraInstances;

#if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
uniform sampler2D Sampler1;
#endif

#if !defined(EMISSIVE) && !defined(OIT_ALPHA_ONLY)
uniform sampler2D Sampler2;
#endif

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;

#ifdef PER_FACE_LIGHTING
layout(location = 2) out vec4 vertexPerFaceColorBack;
layout(location = 3) out vec4 vertexPerFaceColorFront;
#else
layout(location = 2) out vec4 vertexColor;
#endif

#ifndef EMISSIVE
layout(location = 4) out vec4 lightMapColor;
#endif

#ifndef NO_OVERLAY
layout(location = 5) out vec4 overlayColor;
#endif

layout(location = 6) out vec2 texCoord0;
#ifdef GLINT
layout(location = 7) out vec2 texCoordGlint;
#endif

ivec2 ephemeraShorts(uint pairBits) {
    return ivec2(int(pairBits << 16u) >> 16, int(pairBits) >> 16);
}

void main() {
    int base = InstanceInfo.x + gl_InstanceIndex * InstanceInfo.y;
    uvec4 header = texelFetch(EphemeraInstances, base);
    vec4 uvMap = uintBitsToFloat(texelFetch(EphemeraInstances, base + 1));
    int part = base + 2 + PartFace.x * 4;
    vec4 row0 = uintBitsToFloat(texelFetch(EphemeraInstances, part));
    vec4 row1 = uintBitsToFloat(texelFetch(EphemeraInstances, part + 1));
    vec4 row2 = uintBitsToFloat(texelFetch(EphemeraInstances, part + 2));
    uvec4 normals = texelFetch(EphemeraInstances, part + 3);

    vec4 local = vec4(Position, 1.0);
    vec3 pos = vec3(dot(row0, local), dot(row1, local), dot(row2, local));
    // Vanilla's signed-byte normal of the face's axis; negative faces are its exact negation.
    uint packedNormal = normals[PartFace.y >> 1];
    ivec3 normalBytes = ivec3(int(packedNormal << 24u) >> 24, int(packedNormal << 16u) >> 24, int(packedNormal << 8u) >> 24);
    vec3 Normal = max(vec3(normalBytes) / 127.0, vec3(-1.0)) * ((PartFace.y & 1) != 0 ? -1.0 : 1.0);
    uint argb = header.x;
    vec4 Color = vec4(float((argb >> 16u) & 255u), float((argb >> 8u) & 255u), float(argb & 255u), float(argb >> 24u)) / 255.0;
    ivec2 UV2 = ephemeraShorts(header.y);
    ivec2 UV1 = ephemeraShorts(header.z);
    vec2 uv = vec2(uvMap.x + uvMap.y * UV0.x, uvMap.z + uvMap.w * UV0.y);

    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

    sphericalVertexDistance = fog_spherical_distance(pos);
    cylindricalVertexDistance = fog_cylindrical_distance(pos);

#ifdef PER_FACE_LIGHTING
    vec2 light = minecraft_compute_light(Light0_Direction, Light1_Direction, Normal);
    vertexPerFaceColorBack = minecraft_mix_light_separate(-light, Color);
    vertexPerFaceColorFront = minecraft_mix_light_separate(light, Color);
#elif defined(NO_CARDINAL_LIGHTING)
    vertexColor = Color;
#else
    vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color);
#endif

#if !defined(EMISSIVE) && !defined(OIT_ALPHA_ONLY)
    lightMapColor = sample_lightmap(Sampler2, UV2);
#endif

#if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
    overlayColor = texelFetch(Sampler1, UV1, 0);
#endif

    texCoord0 = uv;

#ifdef APPLY_TEXTURE_MATRIX
    texCoord0 = (TextureMat * vec4(uv, 0.0, 1.0)).xy;
#endif

#ifdef GLINT
    texCoordGlint = (TextureMat * vec4(uv, 0.0, 1.0)).xy;
#endif

    if (normals.w == 0u) {
        // Hidden part (invisible subtree or skipDraw): outside every clip plane.
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
    }
}
