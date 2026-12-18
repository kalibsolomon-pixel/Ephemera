uniform sampler2D InSampler;

layout(std140) uniform SamplerInfo {
    vec2 OutSize;
    vec2 InSize;
};

layout(std140) uniform BlurConfig {
    vec2 BlurDir;
};

// Separable Gaussian truncated at three standard deviations. Combine adjacent
// taps into a single bilinear read at their weighted midpoint on each side.
void main() {
    vec2 stepUV = BlurDir / InSize;
    float sigma = max(1.0, float(MenuBlurRadius));
    float falloff = -0.5 / (sigma * sigma);
    vec4 sum = texture(InSampler, texCoord);
    float total = 1.0;
    for (float i = 1.0; i <= 3.0 * sigma; i += 2.0) {
        float a = exp(falloff * i * i);
        float b = exp(falloff * (i + 1.0) * (i + 1.0));
        float weight = a + b;
        vec2 offset = (i + b / weight) * stepUV;
        sum += weight * (texture(InSampler, texCoord - offset) + texture(InSampler, texCoord + offset));
        total += 2.0 * weight;
    }
    fragColor = sum / total;
}
