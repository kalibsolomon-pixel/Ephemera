#version 330

// minecraft:core/glint.vsh with every vertex attribute taken from the instance data.

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:projection.glsl>
#moj_import <ephemera:instance.glsl>

out float sphericalVertexDistance;
out float cylindricalVertexDistance;
out vec2 texCoord0;

void main() {
    vec3 position = ephemeraPosition();
    vec2 uv = ephemeraUv();
    gl_Position = ProjMat * ModelViewMat * vec4(position, 1.0);

    sphericalVertexDistance = fog_spherical_distance(position);
    cylindricalVertexDistance = fog_cylindrical_distance(position);
    texCoord0 = (TextureMat * vec4(uv, 0.0, 1.0)).xy;
    if (ephemeraHidden()) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
    }
}
