package com.ephemera.render.terrain.vulkan;

import com.ephemera.core.visuals.ShaderSourcePatcher;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class TerrainSamplingTest {
	@Test
	void linearMipSamplerPreservesTheFourRotatedSamplesForBothLayers() {
		for (float cutout : new float[]{0f, 0.5f}) {
			String shader = VulkanMeshShaders.buildFragmentGlsl(cutout, null, true);
			assertTrue(shader.contains(ShaderSourcePatcher.RGSS_LINEAR_MIPS));
			assertTrue(shader.contains("textureLod(source, uv + offsets[i] * pixelSize, mipLevelExact)"));
			assertTrue(shader.contains("rgssColor *= 0.25;"));
			assertFalse(shader.contains("rgssColorHigh"));
			assertTrue(shader.indexOf("if (blendFactor <= 0.0)") < shader.indexOf("rgssColor +="));
			assertTrue(shader.indexOf("if (blendFactor >= 1.0)") > shader.indexOf("rgssColor +="));
			assertFalse(VulkanMeshShaders.buildFragmentGlsl(cutout, null, false).contains(ShaderSourcePatcher.RGSS_LINEAR_MIPS));
		}
	}

	@Test
	void currentMinecraftTerrainSamplerMatchesOnceAndKeepsGradients() throws IOException {
		String root = "/assets/minecraft/shaders/";
		String fragment = readShader(root + "core/terrain.fsh");
		String source = fragment.contains("minecraft:texture_sampling.glsl")
			? readShader(root + "include/texture_sampling.glsl") : fragment;
		String patched = ShaderSourcePatcher.patchTerrainSampling(source);
		String linear = ShaderSourcePatcher.patchTerrainSampling(source, true);
		assertTrue(linear.contains(ShaderSourcePatcher.RGSS_LINEAR_MIPS));
		assertFalse(linear.contains("rgssColorHigh"));
		String altered = source.replace("rgssColorLow *= 0.25;", "rgssColorLow *= customWeight;");
		assertFalse(ShaderSourcePatcher.patchTerrainSampling(altered, true).contains(ShaderSourcePatcher.RGSS_LINEAR_MIPS));
		assertNotSame(source, patched);
		assertTrue(patched.contains("clamp(texelScreenSize, pixelSize * 0.00001, pixelSize)"));
		assertTrue(patched.contains("return textureGrad(source, uv, du, dv);"));
		// The include cannot count on the uniform being declared; the expanded shader can.
		assertTrue(patched.contains("#ifdef MINECRAFT_GLOBALS_GLSL\n    if (UseRgss == " + ShaderSourcePatcher.PLAIN_FILTERING + ")"));
		String expanded = "layout(std140) uniform Globals {\n    int UseRgss;\n};\n" + source;
		assertFalse(ShaderSourcePatcher.patchTerrainSampling(expanded).contains("#ifdef MINECRAFT_GLOBALS_GLSL\n    if"));
		assertSame(patched, ShaderSourcePatcher.patchTerrainSampling(patched));
		String custom = source.replace("uvTexelCoords - texelCenter", "customOffset(uv)");
		assertSame(custom, ShaderSourcePatcher.patchTerrainSampling(custom));
		String customCenter = source.replace("round(uvTexelCoords)", "floor(uvTexelCoords)");
		assertSame(customCenter, ShaderSourcePatcher.patchTerrainSampling(customCenter));
		String duplicate = source + source;
		assertSame(duplicate, ShaderSourcePatcher.patchTerrainSampling(duplicate));
	}

	private static String readShader(String name) throws IOException {
		try (var in = TerrainSamplingTest.class.getResourceAsStream(name)) {
			assertNotNull(in, name);
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	@Test
	void rgssMeasuresInTexelsOnRectangularAtlasesAndSkipsUnusedSamples() throws IOException {
		String root = "/assets/minecraft/shaders/";
		String fragment = readShader(root + "core/terrain.fsh");
		String source = fragment.contains("minecraft:texture_sampling.glsl")
			? readShader(root + "include/texture_sampling.glsl") : fragment;
		for (String shader : new String[]{ShaderSourcePatcher.patchTerrainSampling(source),
			VulkanMeshShaders.buildFragmentGlsl(0f, null), VulkanMeshShaders.buildFragmentGlsl(0.5f, null)}) {
			assertTrue(shader.contains("vec2 footprint = texelScreenSize / pixelSize;"));
			assertTrue(shader.contains("vec2 dx = du / pixelSize;"));
			assertTrue(shader.contains("vec2 dy = dv / pixelSize;"));
			assertTrue(shader.contains("0.25 * log2(max(1.0, dot(dx, dx) * dot(dy, dy)))"));
			assertFalse(shader.contains("minPixelSize"));
			assertTrue(shader.indexOf("if (blendFactor <= 0.0)") > shader.indexOf("vec2 footprint ="));
			assertTrue(shader.indexOf("if (blendFactor <= 0.0)") < shader.indexOf("rgssColorLow += textureLod"));
			assertTrue(shader.indexOf("if (blendFactor >= 1.0)") > shader.indexOf("vec4 rgssColor = mix"));
		}
		String custom = source.replace("minPixelSize * 2.0", "minPixelSize * 3.0");
		String patched = ShaderSourcePatcher.patchTerrainSampling(custom);
		assertEquals(custom.substring(custom.indexOf("vec4 sampleRGSS")), patched.substring(patched.indexOf("vec4 sampleRGSS")));
	}

	@Test
	void bothMeshLayersKeepDistantSamplesContinuousAndAvoidUnusedTextureReads() {
		for (float cutout : new float[]{0f, 0.5f}) {
			String shader = VulkanMeshShaders.buildFragmentGlsl(cutout, null);
			assertTrue(shader.contains("vec2 width = clamp(texelScreenSize, pixelSize * 0.00001, pixelSize)"));
			assertTrue(shader.contains("texelOffset = (texelOffset - 0.5) * pixelSize / width + 0.5;"));
			assertTrue(shader.contains("textureGrad(source, uv, du, dv)"));
			int near = shader.indexOf("if (blendFactor <= 0.0)");
			int far = shader.indexOf("if (blendFactor >= 1.0)");
			assertTrue(shader.indexOf("float blendFactor = smoothstep") >= 0);
			assertTrue(near > shader.indexOf("float blendFactor = smoothstep"));
			assertTrue(near < shader.indexOf("rgssColorLow += textureLod"));
			assertTrue(shader.indexOf("vec4 rgssColor = mix") > near);
			assertTrue(far > shader.indexOf("vec4 rgssColor = mix"));
			assertTrue(far < shader.indexOf("vec4 nearestColor = sampleNearest"));
		}
	}
}
