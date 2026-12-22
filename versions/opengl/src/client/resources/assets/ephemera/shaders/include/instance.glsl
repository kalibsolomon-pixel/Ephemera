#version 330

// One model instance: tint, light, overlay and texture mapping, then the pose of every part.
// The layout is InstanceRecordLayout. Data[0].x is the number of texels per instance.
in vec3 Position;
in vec2 UV0;
in ivec2 PartFace;

layout(std140) uniform EphemeraInstances {
    uvec4 Data[EPHEMERA_TEXELS];
};

// The glint draws over its surface with depth EQUAL, from another program.
invariant gl_Position;

int ephemeraInstance() {
    return 1 + gl_InstanceID * int(Data[0].x);
}

int ephemeraPart() {
    return ephemeraInstance() + 2 + PartFace.x * 4;
}

vec3 ephemeraPosition() {
    int part = ephemeraPart();
    vec4 local = vec4(Position, 1.0);
    return vec3(dot(uintBitsToFloat(Data[part]), local), dot(uintBitsToFloat(Data[part + 1]), local),
        dot(uintBitsToFloat(Data[part + 2]), local));
}

// Hidden parts end up outside every clip plane.
bool ephemeraHidden() {
    return Data[ephemeraPart() + 3].w == 0u;
}

vec3 ephemeraNormal() {
    uint axis = Data[ephemeraPart() + 3][PartFace.y >> 1];
    ivec3 bytes = ivec3(int(axis << 24u) >> 24, int(axis << 16u) >> 24, int(axis << 8u) >> 24);
    return max(vec3(bytes) / 127.0, vec3(-1.0)) * ((PartFace.y & 1) != 0 ? -1.0 : 1.0);
}

vec4 ephemeraColor() {
    uint argb = Data[ephemeraInstance()].x;
    return vec4(float((argb >> 16u) & 255u), float((argb >> 8u) & 255u), float(argb & 255u), float(argb >> 24u)) / 255.0;
}

ivec2 ephemeraLight() {
    uint light = Data[ephemeraInstance()].y;
    return ivec2(int(light << 16u) >> 16, int(light) >> 16);
}

ivec2 ephemeraOverlay() {
    uint overlay = Data[ephemeraInstance()].z;
    return ivec2(int(overlay << 16u) >> 16, int(overlay) >> 16);
}

vec2 ephemeraUv() {
    vec4 map = uintBitsToFloat(Data[ephemeraInstance() + 1]);
    return vec2(map.x + map.y * UV0.x, map.z + map.w * UV0.y);
}
