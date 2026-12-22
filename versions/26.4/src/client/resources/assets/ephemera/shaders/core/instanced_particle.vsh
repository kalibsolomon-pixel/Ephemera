#version 330
#extension GL_ARB_separate_shader_objects : require

// Instanced twin of minecraft:core/particle.vsh (26.4) for tick-snapshotted particles; the vanilla
// particle.fsh runs unchanged. Each instance is a direct or indexed layer record;
// the record holds previous/current anchor-relative positions and rolls, UVs, color, light and
// size. Corners and UVs follow FastParticleQuadWriter: (+,-),(+,+),(-,+),(-,-) with
// (u1,v1),(u1,v0),(u0,v0),(u0,v1), rotating by the interpolated roll only when roll != 0.

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(std140) uniform EphemeraParticleInfo {
    vec4 ParticleAnchorOffset;
    vec4 ParticleCameraRotation;
    ivec4 ParticleBases;
    vec4 ParticleDepth; // camera forward, far depth
};

uniform usamplerBuffer EphemeraParticleRecords;
uniform usamplerBuffer EphemeraParticleIndices;
#ifndef OIT_ALPHA_ONLY
uniform sampler2D Sampler2;
#endif

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
layout(location = 2) out vec2 texCoord0;
layout(location = 3) out vec4 vertexColor;

void main() {
    int index = ParticleBases.x + gl_InstanceIndex;
    bool direct = ParticleBases.y != 0;
    int record = (direct ? index : int(texelFetch(EphemeraParticleIndices, index).r)) * 4;
    vec4 previous = uintBitsToFloat(texelFetch(EphemeraParticleRecords, record));
    vec4 current = uintBitsToFloat(texelFetch(EphemeraParticleRecords, record + 1));
    vec4 uv = uintBitsToFloat(texelFetch(EphemeraParticleRecords, record + 2));
    uvec4 extra = texelFetch(EphemeraParticleRecords, record + 3);
    float t = ParticleAnchorOffset.w;

    float size = uintBitsToFloat(extra.z);
    uint light = extra.y;
    uint terms = extra.w;
    if ((terms & 3u) != 0u) {
        // FlameParticle: size curve and smooth block-light emission from f = (age + t) / lifetime.
        float f = (float((terms >> 2u) & 32767u) + t) / float(terms >> 17u);
        if ((terms & 1u) != 0u) {
            size = size * (1.0 - f * f * 0.5);
        }
        if ((terms & 2u) != 0u) {
            int block = min(int(light & 255u) + int(clamp(f, 0.0, 1.0) * 240.0), 240);
            light = uint(block & 255) | (((light >> 16u) & 255u) << 16u);
        }
    }

    vec3 center = previous.xyz + (current.xyz - previous.xyz) * t + ParticleAnchorOffset.xyz;
    if (direct) {
        float radius = abs(size) * 1.415 + 0.125;
        float depth = dot(center, ParticleDepth.xyz);
        if (depth < -radius || depth > ParticleDepth.w + radius * 3.0 + 16.0) {
            gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
            return;
        }
    }
    vec4 q = ParticleCameraRotation;
    if (current.w != 0.0) {
        float half_angle = (previous.w + (current.w - previous.w) * t) * 0.5;
        float s = sin(half_angle);
        float c = cos(half_angle);
        q = vec4(q.x * c + q.y * s, q.y * c - q.x * s, q.w * s + q.z * c, q.w * c - q.z * s);
    }
    float xx = q.x * q.x, yy = q.y * q.y, zz = q.z * q.z, ww = q.w * q.w;
    float xy = q.x * q.y, xz = q.x * q.z, yz = q.y * q.z;
    float xw = q.x * q.w, yw = q.y * q.w, zw = q.z * q.w;
    float scale = size / (xx + yy + zz + ww);
    float scale2 = 2.0 * scale;
    vec3 right = vec3((xx - yy - zz + ww) * scale, (xy + zw) * scale2, (xz - yw) * scale2);
    vec3 up = vec3((xy - zw) * scale2, (yy - xx - zz + ww) * scale, (yz + xw) * scale2);

    int corner = gl_VertexIndex & 3;
    float sx = corner < 2 ? 1.0 : -1.0;
    float sy = (corner == 1 || corner == 2) ? 1.0 : -1.0;
    vec3 Position = center + sx * right + sy * up;
    vec2 UV0 = vec2(sx > 0.0 ? uv.y : uv.x, sy > 0.0 ? uv.z : uv.w);
    uint argb = extra.x;
    vec4 Color = vec4(float((argb >> 16u) & 255u), float((argb >> 8u) & 255u), float(argb & 255u), float(argb >> 24u)) / 255.0;
    ivec2 UV2 = ivec2(int(light << 16u) >> 16, int(light) >> 16);

    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

    sphericalVertexDistance = fog_spherical_distance(Position);
    cylindricalVertexDistance = fog_cylindrical_distance(Position);
    texCoord0 = UV0;
#ifndef OIT_ALPHA_ONLY
    vertexColor = Color * sample_lightmap(Sampler2, UV2);
#else
    vertexColor = Color;
#endif
}
