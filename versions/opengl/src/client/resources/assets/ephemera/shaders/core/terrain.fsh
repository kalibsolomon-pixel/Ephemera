#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:chunksection.glsl>

// The game's terrain.fsh with the same result for less work. Each texture filtering setting gets a shader
// of its own, and the mip level is worked out here: old graphics chips read a texture much more slowly
// when they are handed gradients.

uniform sampler2D Sampler0;

in vec2 fogValues;
in vec4 vertexColor;
in vec2 texCoord0;

out vec4 fragColor;

// Sharp texels with smooth edges. dx and dy are how many texels one pixel covers.
vec4 sampleNearest(vec2 size, vec2 dx, vec2 dy) {
    vec2 texel = texCoord0 * size;
    vec2 center = round(texel) - 0.5;
    vec2 offset = clamp((texel - center - 0.5) * inversesqrt(dx * dx + dy * dy) + 0.5, 0.0, 1.0);
    vec2 uv = (center + offset) / size;
#ifdef ANISOTROPIC
    return textureGrad(Sampler0, uv, dx / size, dy / size);
#else
    return textureLod(Sampler0, uv, 0.5 * log2(max(dot(dx, dx), dot(dy, dy))));
#endif
}

#ifdef RGSS
// Rotated grid super-sampling. Close up it has no share in the result, so it is left out there.
vec4 sampleRgss(vec2 size, vec2 dx, vec2 dy) {
    vec2 pixelSize = 1.0 / size;
    float minPixelSize = min(pixelSize.x, pixelSize.y);
    vec2 du = dx * pixelSize;
    vec2 dv = dy * pixelSize;
    vec2 texelScreenSize = sqrt(du * du + dv * dv);
    float blend = smoothstep(minPixelSize, minPixelSize * 2.0, max(texelScreenSize.x, texelScreenSize.y));

    vec4 color = vec4(0.0);
    if (blend < 1.0) color = sampleNearest(size, dx, dy) * (1.0 - blend);
    if (blend > 0.0) {
        // sqrt(length(du) * length(dv)). The sampler blends between two mip levels by itself.
        float lod = max(0.0, 0.25 * log2(dot(du, du) * dot(dv, dv)) - log2(minPixelSize));
        vec4 sum = textureLod(Sampler0, texCoord0 + vec2(0.125, 0.375) * pixelSize, lod)
            + textureLod(Sampler0, texCoord0 + vec2(-0.125, -0.375) * pixelSize, lod)
            + textureLod(Sampler0, texCoord0 + vec2(0.375, -0.125) * pixelSize, lod)
            + textureLod(Sampler0, texCoord0 + vec2(-0.375, 0.125) * pixelSize, lod);
        color += sum * (0.25 * blend);
    }
    return color;
}
#endif

void main() {
    vec2 size = vec2(TextureSize);
    vec2 dx = dFdx(texCoord0) * size;
    vec2 dy = dFdy(texCoord0) * size;
#ifdef RGSS
    vec4 color = sampleRgss(size, dx, dy) * vertexColor;
#else
    vec4 color = sampleNearest(size, dx, dy) * vertexColor;
#endif
    color = mix(FogColor * vec4(1, 1, 1, color.a), color, ChunkVisibility);
#ifdef ALPHA_CUTOUT
    if (color.a < ALPHA_CUTOUT) {
        discard;
    }
#endif
    vec2 fog = clamp(fogValues, 0.0, 1.0);
    fragColor = vec4(mix(color.rgb, FogColor.rgb, max(fog.x, fog.y) * FogColor.a), color.a);
}
