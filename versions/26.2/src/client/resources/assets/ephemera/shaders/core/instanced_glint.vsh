#version 330

// Instanced twin of minecraft:core/glint.vsh. It reads the same records as instanced_entity.vsh and
// must compute gl_Position with the same expressions: the glint only shows where depth is EQUAL.

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:projection.glsl>

in vec3 Position;
in vec2 UV0;
in ivec2 PartFace;

layout(std140) uniform EphemeraInstanceInfo {
    ivec4 InstanceInfo;
};

uniform usamplerBuffer EphemeraInstances;

invariant gl_Position;

out float sphericalVertexDistance;
out float cylindricalVertexDistance;
out vec2 texCoord0;

void main() {
    int base = InstanceInfo.x + gl_InstanceID * InstanceInfo.y;
    int part = base + 2 + PartFace.x * 4;
    uvec4 normals = texelFetch(EphemeraInstances, part + 3);
    if (normals.w == 0u) {
        // Hidden part (invisible subtree or skipDraw): outside every clip plane.
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        return;
    }
    vec4 uvMap = uintBitsToFloat(texelFetch(EphemeraInstances, base + 1));
    vec4 row0 = uintBitsToFloat(texelFetch(EphemeraInstances, part));
    vec4 row1 = uintBitsToFloat(texelFetch(EphemeraInstances, part + 1));
    vec4 row2 = uintBitsToFloat(texelFetch(EphemeraInstances, part + 2));

    vec4 local = vec4(Position, 1.0);
    vec3 pos = vec3(dot(row0, local), dot(row1, local), dot(row2, local));
    vec2 uv = vec2(uvMap.x + uvMap.y * UV0.x, uvMap.z + uvMap.w * UV0.y);

    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

    sphericalVertexDistance = fog_spherical_distance(pos);
    cylindricalVertexDistance = fog_cylindrical_distance(pos);
    texCoord0 = (TextureMat * vec4(uv, 0.0, 1.0)).xy;
}
