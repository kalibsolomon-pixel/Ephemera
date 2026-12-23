#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:globals.glsl>
#moj_import <minecraft:chunksection.glsl>
#moj_import <minecraft:projection.glsl>

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV2;

uniform sampler2D Sampler2;

out vec2 fogValues;
out vec4 vertexColor;
out vec2 texCoord0;

void main() {
    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

    // Fog grows evenly with the distance, so the divisions can happen here. The fragment shader clamps.
    vec2 start = vec2(FogEnvironmentalStart, FogRenderDistanceStart);
    vec2 end = vec2(FogEnvironmentalEnd, FogRenderDistanceEnd);
    fogValues = (vec2(fog_spherical_distance(pos), fog_cylindrical_distance(pos)) - start) / max(end - start, vec2(0.001));
    vertexColor = Color * texture(Sampler2, clamp((UV2 / 256.0) + 0.5 / 16.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0)));
    texCoord0 = UV0;
}
