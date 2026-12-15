package com.ephemera.core.visuals;

import com.ephemera.core.visuals.ShaderSourcePatcher.Options;
import com.ephemera.core.visuals.ShaderSourcePatcher.Result;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ShaderSourcePatcherTest {
	private static final Options ALL = new Options(true, true, 1.0f, true);
	private static final Options FOG_ONLY = new Options(true, false, 1.0f, false);
	private static final Options NONE = new Options(false, false, 1.0f, false);

	/** Mirrors the shape of a preprocessed vanilla fragment shader (imports already inlined). */
	private static final String SYNTHETIC = """
		#version 330

		layout(std140) uniform Fog {
		    vec4 FogColor;
		    float FogEnvironmentalStart;
		    float FogEnvironmentalEnd;
		    float FogRenderDistanceStart;
		    float FogRenderDistanceEnd;
		    float FogSkyEnd;
		    float FogCloudsEnd;
		};

		float linear_fog_value(float vertexDistance, float fogStart, float fogEnd) {
		    if (vertexDistance <= fogStart) {
		        return 0.0;
		    } else if (vertexDistance >= fogEnd) {
		        return 1.0;
		    }

		    return (vertexDistance - fogStart) / (fogEnd - fogStart);
		}

		vec4 apply_fog(vec4 inColor, float sphericalVertexDistance, float cylindricalVertexDistance, float environmentalStart, float environmantalEnd, float renderDistanceStart, float renderDistanceEnd, vec4 fogColor) {
		    float fogValue = max(linear_fog_value(sphericalVertexDistance, environmentalStart, environmantalEnd), linear_fog_value(cylindricalVertexDistance, renderDistanceStart, renderDistanceEnd));
		    return vec4(mix(inColor.rgb, fogColor.rgb, fogValue * fogColor.a), inColor.a);
		}

		in float sphericalVertexDistance;
		in float cylindricalVertexDistance;
		out vec4 fragColor;

		void main() {
		    fragColor = apply_fog(vec4(1.0), sphericalVertexDistance, cylindricalVertexDistance, 0.0, FogSkyEnd, FogSkyEnd, FogSkyEnd, FogColor);
		}
		""";

	/** Shape of the preprocessed vanilla {@code core/terrain.vsh} (imports abbreviated to the relevant blocks). */
	private static final String TERRAIN_VSH = """
		#version 330

		layout(std140) uniform ChunkSection {
		    mat4 ModelViewMat;
		    float ChunkVisibility;
		    ivec2 TextureSize;
		    ivec3 ChunkPosition;
		};

		in vec3 Position;
		in vec4 Color;

		out vec4 vertexColor;

		void main() {
		    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
		    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
		    vertexColor = Color;
		}
		""";

	/** Shape of the preprocessed vanilla {@code core/terrain.fsh}, fog include inlined. */
	private static final String TERRAIN_FSH = SYNTHETIC.replace(
		"""
		void main() {
		    fragColor = apply_fog(vec4(1.0), sphericalVertexDistance, cylindricalVertexDistance, 0.0, FogSkyEnd, FogSkyEnd, FogSkyEnd, FogColor);
		}
		""",
		"""
		void main() {
		    vec4 color = vec4(1.0);
		    color = mix(FogColor * vec4(1, 1, 1, color.a), color, ChunkVisibility);
		#ifdef ALPHA_CUTOUT
		    if (color.a < ALPHA_CUTOUT) {
		        discard;
		    }
		#endif
		    fragColor = apply_fog(color, sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
		}
		""");

	@Test
	void glSingleMdiVertexReadsBatchEntryOnlyForNonZeroBaseInstance() {
		String patched = ShaderSourcePatcher.patchGlSingleMdiVertex(TERRAIN_VSH, 4096);
		assertNotSame(TERRAIN_VSH, patched);
		String[] lines = patched.split("\n");
		assertEquals("#version 330", lines[0], "#version must stay on line 1");
		assertEquals("#extension GL_ARB_shader_draw_parameters : enable", lines[1]);
		assertTrue(patched.contains("uvec4 EphemeraBatchEntries[4096];"));
		assertTrue(patched.contains("flat out float ephemeraChunkVisibility;"));
		assertTrue(patched.indexOf("uniform EphemeraTerrainBatch") < patched.indexOf("void main()"));
		assertTrue(patched.contains("if (gl_BaseInstanceARB > 0) {"));
		assertTrue(patched.contains("EphemeraBatchEntries[gl_BaseInstanceARB - 1]"));
		assertTrue(patched.contains("ephemeraVis = uintBitsToFloat(ephemeraEntry.w);"));
		assertTrue(patched.contains("vec3 pos = Position + (ephemeraOrigin - CameraBlockPos) + CameraOffset;"));
		assertFalse(patched.contains("(ChunkPosition - CameraBlockPos)"));
		// Defaults are the vanilla uniforms, so base-instance-0 draws stay identical.
		assertTrue(patched.contains("ivec3 ephemeraOrigin = ChunkPosition;"));
		assertTrue(patched.contains("float ephemeraVis = ChunkVisibility;"));
		assertTrue(balanced(patched));
		assertEquals(1, count(patched, "#extension"));
		assertEquals(patched, ShaderSourcePatcher.patchGlSingleMdiVertex(patched, 4096), "idempotent");
		assertTrue(ShaderSourcePatcher.patchGlSingleMdiVertex(TERRAIN_VSH, 1024).contains("EphemeraBatchEntries[1024];"));
	}

	@Test
	void glSingleMdiVertexFailsSoftOnModifiedShader() {
		String moved = TERRAIN_VSH.replace(
			"vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;",
			"vec3 pos = Position + vec3(ChunkPosition - CameraBlockPos) + CameraOffset;");
		assertSame(moved, ShaderSourcePatcher.patchGlSingleMdiVertex(moved, 4096));
		String noVersion = TERRAIN_VSH.replace("#version 330\n", "");
		assertSame(noVersion, ShaderSourcePatcher.patchGlSingleMdiVertex(noVersion, 4096));
		String noMain = TERRAIN_VSH.replace("void main()", "void ephemeraMain()");
		assertSame(noMain, ShaderSourcePatcher.patchGlSingleMdiVertex(noMain, 4096));
		String plain = "#version 330\nvoid main() { gl_Position = vec4(0.0); }\n";
		assertSame(plain, ShaderSourcePatcher.patchGlSingleMdiVertex(plain, 4096));
		assertNull(ShaderSourcePatcher.patchGlSingleMdiVertex(null, 4096));
	}

	@Test
	void glSingleMdiFragmentUsesVaryingVisibility() {
		String patched = ShaderSourcePatcher.patchGlSingleMdiFragment(TERRAIN_FSH);
		assertNotSame(TERRAIN_FSH, patched);
		assertTrue(patched.startsWith("#version 330\n"));
		assertTrue(patched.contains("flat in float ephemeraChunkVisibility;"));
		assertTrue(patched.indexOf("flat in float ephemeraChunkVisibility;") < patched.indexOf("void main()"));
		assertTrue(patched.contains("color = mix(FogColor * vec4(1, 1, 1, color.a), color, ephemeraChunkVisibility);"));
		assertFalse(patched.contains(", ChunkVisibility);"));
		assertTrue(balanced(patched));
		assertEquals(patched, ShaderSourcePatcher.patchGlSingleMdiFragment(patched), "idempotent");

		String modified = TERRAIN_FSH.replace(", ChunkVisibility);", ", clamp(ChunkVisibility, 0.0, 1.0));");
		assertSame(modified, ShaderSourcePatcher.patchGlSingleMdiFragment(modified));
		assertNull(ShaderSourcePatcher.patchGlSingleMdiFragment(null));
	}

	@Test
	void glSingleMdiFragmentComposesWithFogAndDitherPatches() {
		String mdi = ShaderSourcePatcher.patchGlSingleMdiFragment(TERRAIN_FSH);
		Result r = ShaderSourcePatcher.patch(mdi, ALL);
		assertTrue(r.smoothFogApplied());
		assertTrue(r.applyFogRewritten());
		String both = r.source();
		assertTrue(both.contains("ephemeraChunkVisibility);"));
		assertTrue(both.contains("float ephemera_ign("));
		assertEquals(1, count(both, "flat in float ephemeraChunkVisibility;"));
		assertTrue(both.startsWith("#version 330\n"));
		assertTrue(balanced(both));
		assertEquals(both, ShaderSourcePatcher.patchGlSingleMdiFragment(both));
		assertEquals(both, ShaderSourcePatcher.patchFragment(both, ALL));
	}

	@Test
	void glSingleMdiDeclaresVaryingsBeforeWrappedMainHelpersAndCommentedMain() {
		String auroraWrapped = "#version 330\n"
			+ "// void main() wrapper comment\n"
			+ "uniform float ChunkVisibility;\n"
			+ "out vec4 fragColor;\n"
			+ "void aurora_orig_main() {\n"
			+ "    fragColor = mix(vec4(0.0), vec4(1.0), ChunkVisibility);\n"
			+ "}\n"
			+ "void main() {\n"
			+ "    aurora_orig_main();\n"
			+ "}\n";
		String patchedF = ShaderSourcePatcher.patchGlSingleMdiFragment(auroraWrapped);
		int declAt = patchedF.indexOf("flat in float ephemeraChunkVisibility;");
		int useAt = patchedF.indexOf(", ephemeraChunkVisibility);");
		assertTrue(declAt > 0 && useAt > declAt, "declaration must precede helper-function use");
		assertTrue(balanced(patchedF));

		String commentedV = "#version 330\n"
			+ "// void main() handles terrain lighting\n"
			+ "layout(std140) uniform ChunkSection { ivec3 ChunkPosition; float ChunkVisibility; };\n"
			+ "in vec3 Position;\n"
			+ "void main() {\n"
			+ "    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;\n"
			+ "}\n";
		String patchedV = ShaderSourcePatcher.patchGlSingleMdiVertex(commentedV, 1024);
		int uboAt = patchedV.indexOf("layout(std140) uniform EphemeraTerrainBatch");
		int commentAt = patchedV.indexOf("// void main() handles terrain lighting");
		assertTrue(uboAt > 0 && uboAt < commentAt, "UBO declaration must be placed cleanly after #version/#extension preamble");
		assertTrue(balanced(patchedV));
	}

	@Test
	void realVanillaTerrainShadersPatchForGlSingleMdi() throws IOException {
		Path dir = shaderDir();
		Assumptions.assumeTrue(dir != null, "MC 26.2 shader dump not present");
		String vsh = expandImports(dir, Files.readString(dir.resolve("core__terrain.vsh"), StandardCharsets.UTF_8));
		String patchedV = ShaderSourcePatcher.patchGlSingleMdiVertex(vsh, 4096);
		assertNotSame(vsh, patchedV, "vertex shape recognised");
		assertTrue(patchedV.startsWith("#version 330\n#extension GL_ARB_shader_draw_parameters : enable\n"));
		assertTrue(balanced(patchedV));
		assertEquals(patchedV, ShaderSourcePatcher.patchGlSingleMdiVertex(patchedV, 4096));

		String fsh = expandImports(dir, Files.readString(dir.resolve("core__terrain.fsh"), StandardCharsets.UTF_8));
		String patchedF = ShaderSourcePatcher.patchGlSingleMdiFragment(fsh);
		assertNotSame(fsh, patchedF, "fragment shape recognised");
		assertTrue(balanced(patchedF));
		Result r = ShaderSourcePatcher.patch(patchedF, ALL);
		assertTrue(r.smoothFogApplied() && r.applyFogRewritten());
		assertTrue(r.source().contains(", ephemeraChunkVisibility);"));
	}

	@Test
	void smoothFogReplacesLinearRampWithHermiteCurve() {
		Result r = ShaderSourcePatcher.patch(SYNTHETIC, FOG_ONLY);
		assertTrue(r.smoothFogApplied());
		assertFalse(r.applyFogRewritten());
		assertTrue(r.source().contains("ephemeraFogT * ephemeraFogT * (3.0 - 2.0 * ephemeraFogT)"));
		assertFalse(r.source().contains("return (vertexDistance - fogStart) / (fogEnd - fogStart);"));
		// endpoint guards stay intact so the curve spans exactly [fogStart, fogEnd]
		assertTrue(r.source().contains("if (vertexDistance <= fogStart)"));
		assertTrue(r.source().contains("else if (vertexDistance >= fogEnd)"));
		assertTrue(ShaderSourcePatcher.isPatched(r.source()));
	}

	@Test
	void patchingIsIdempotent() {
		String once = ShaderSourcePatcher.patchFragment(SYNTHETIC, ALL);
		String twice = ShaderSourcePatcher.patchFragment(once, ALL);
		assertEquals(once, twice);
		assertEquals(1, count(once, "float ephemera_ign("));
		assertEquals(1, count(once, "\nvec4 apply_fog("));
	}

	@Test
	void noOpWhenNothingEnabled() {
		assertSame(SYNTHETIC, ShaderSourcePatcher.patchFragment(SYNTHETIC, NONE));
		// dither requested but strength zero and nothing else on
		assertSame(SYNTHETIC, ShaderSourcePatcher.patchFragment(SYNTHETIC, new Options(false, true, 0.0f, false)));
	}

	@Test
	void sourcesWithoutFogAreUntouched() {
		String plain = "#version 330\nout vec4 fragColor;\nvoid main() { fragColor = vec4(1.0); }\n";
		assertSame(plain, ShaderSourcePatcher.patchFragment(plain, ALL));
		assertNull(ShaderSourcePatcher.patchFragment(null, ALL));
		assertEquals("", ShaderSourcePatcher.patchFragment("", ALL));
		assertFalse(ShaderSourcePatcher.definesFog(plain));
		assertTrue(ShaderSourcePatcher.definesFog(SYNTHETIC));
	}

	@Test
	void unrecognisedFogShapeFailsSoft() {
		String modified = SYNTHETIC.replace(
			"return (vertexDistance - fogStart) / (fogEnd - fogStart);",
			"return clamp((vertexDistance - fogStart) / (fogEnd - fogStart), 0.0, 1.0);");
		Result r = ShaderSourcePatcher.patch(modified, FOG_ONLY);
		assertFalse(r.smoothFogApplied());
		assertSame(modified, r.source());

		String renamedApply = SYNTHETIC.replace("vec4 apply_fog(", "vec4 apply_fog2(");
		Result r2 = ShaderSourcePatcher.patch(renamedApply, new Options(false, true, 1.0f, false));
		assertFalse(r2.changed());
		assertSame(renamedApply, r2.source());
	}

	@Test
	void ditherUsesInterleavedGradientNoiseScaledByStrength() {
		String patched = ShaderSourcePatcher.patchFragment(SYNTHETIC, new Options(false, true, 2.0f, false));
		assertTrue(patched.contains("fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))))"));
		assertTrue(patched.contains("gl_FragCoord.xy"));
		assertTrue(patched.contains(String.format(java.util.Locale.ROOT, "%.6f", 2.0f / 255.0f)));
		assertTrue(patched.contains("if (fogValue > 0.0 && fogValue < 1.0)"), "solid fog must not be dithered");
		assertTrue(patched.contains("float ephemeraDither = ephemera_tpdf(gl_FragCoord.xy) * "
			+ String.format(java.util.Locale.ROOT, "%.6f", 2.0f / 255.0f) + ";"), "triangular-PDF IGN scaled by strength");
		assertTrue(patched.contains("float n = ephemera_ign(p) * 2.0 - 1.0;\n    return sign(n) * (1.0 - sqrt(1.0 - abs(n)));"));
		assertFalse(patched.contains("ephemera_ign(gl_FragCoord.xy) - 0.5"), "uniform-PDF IGN must be gone");
		assertTrue(patched.contains("rgb = max(rgb + ephemeraDither, vec3(0.0));"), "dither must clamp at black");
		assertEquals(1, count(patched, "float ephemera_ign("));
		assertEquals(1, count(patched, "float ephemera_tpdf("));
		assertTrue(patched.indexOf("float ephemera_ign(") < patched.indexOf("float ephemera_tpdf("));
		assertFalse(patched.contains("0.040, 0.016"), "horizon tint must stay off");
		assertFalse(patched.contains("ephemeraFogT"), "smooth fog must stay off");
	}

	@Test
	void triangularIgnNoiseIsZeroMeanAndTriangular() {
		// CPU mirror of ephemera_tpdf: n = 2 * ign - 1, sign(n) * (1 - sqrt(1 - |n|)).
		double sum = 0.0;
		double min = 1.0;
		double max = -1.0;
		int inner = 0;
		int n = 0;
		for (int y = 0; y < 256; y++) {
			for (int x = 0; x < 256; x++) {
				double t = tpdf(x + 0.5, y + 0.5);
				sum += t;
				min = Math.min(min, t);
				max = Math.max(max, t);
				if (Math.abs(t) < 0.5) {
					inner++;
				}
				n++;
			}
		}
		assertEquals(0.0, sum / n, 0.01, "zero mean, so dithering never shifts average brightness");
		assertTrue(min > -1.0 && max < 1.0 && max - min > 1.9, "spans (-1, 1): 2 LSB peak to peak");
		// Triangular: P(|t| < 0.5) = 0.75 (uniform on (-1, 1) would give 0.5).
		assertEquals(0.75, (double) inner / n, 0.02);
	}

	@Test
	void differencingOffsetIgnSamplesIsNotTriangular() {
		// IGN is linear in the pixel position, so ign(p + o) is ign(p) shifted by a near-constant:
		// the difference collapses onto two values (a fixed bias), which is why ephemera_tpdf remaps
		// a single sample instead.
		int nearMode = 0;
		int n = 0;
		for (int y = 0; y < 128; y++) {
			for (int x = 0; x < 128; x++) {
				double d = ign(x + 0.5, y + 0.5) - ign(x + 113.5, y + 71.5);
				double wrapped = d - Math.floor(d + 0.5);
				if (Math.abs(wrapped - 0.11) < 0.03) {
					nearMode++;
				}
				n++;
			}
		}
		assertTrue(nearMode > n * 0.95, "offset difference is degenerate: " + nearMode + "/" + n);
	}

	@Test
	void ditherIsAlphaWeightedOnlyForOitAccumulation() {
		String patched = ShaderSourcePatcher.patchFragment(SYNTHETIC, new Options(false, true, 1.0f, false));
		String oit = "#ifdef OIT_ACCUMULATE\n        ephemeraDither *= inColor.a;\n#endif\n";
		assertEquals(1, count(patched, oit), "premultiplied OIT accumulation weights the noise by alpha");
		assertTrue(patched.indexOf("float ephemeraDither") < patched.indexOf(oit));
		assertTrue(patched.indexOf(oit) < patched.indexOf("rgb = max(rgb + ephemeraDither"));
		// Directives must start their own line for GLSL preprocessors.
		assertTrue(patched.contains("\n#ifdef OIT_ACCUMULATE\n") && patched.contains("\n#endif\n"));
		String noDitherWithHorizon = ShaderSourcePatcher.patchFragment(SYNTHETIC, new Options(true, false, 1.0f, true));
		assertFalse(noDitherWithHorizon.contains("ephemeraDither *= inColor.a;"));
		assertTrue(noDitherWithHorizon.contains("#ifdef OIT_ACCUMULATE\n    float ephemeraLuma = dot(FogColor.rgb, vec3(0.2126, 0.7152, 0.0722));"),
			"atmospheric horizon must compute luma from un-premultiplied FogColor under OIT_ACCUMULATE");
		String smoothOnly = ShaderSourcePatcher.patchFragment(SYNTHETIC, new Options(true, false, 1.0f, false));
		assertFalse(smoothOnly.contains("OIT_ACCUMULATE"));
	}

	/** Vanilla 26.2 {@code core/position_color.fsh} after {@code dynamictransforms.glsl} expansion. */
	private static final String POSITION_COLOR_262 = """
		#version 330

		layout(std140) uniform DynamicTransforms {
		    mat4 ModelViewMat;
		    vec4 ColorModulator;
		    vec3 ModelOffset;
		    mat4 TextureMat;
		};

		in vec4 vertexColor;

		out vec4 fragColor;

		void main() {
		    vec4 color = vertexColor;
		    if (color.a == 0.0) {
		        discard;
		    }
		    fragColor = color * ColorModulator;
		}
		""";

	/** Vanilla 26.3 {@code core/position_color.fsh} (includes resolved by shaderc). */
	private static final String POSITION_COLOR_263 = """
		#version 330
		#extension GL_ARB_separate_shader_objects : require

		#include <minecraft:dynamictransforms.glsl>
		#include <minecraft:oit.glsl>

		layout(location = 0) in vec4 vertexColor;

		#ifndef OIT_ALPHA_ONLY
		layout(location = 0) out vec4 fragColor;
		#endif

		vec4 calculateFinalColor(vec4 color) {
		    #ifdef OIT_ACCUMULATE
		    color = sampleColorForAccumulation(color);
		    #endif
		    return color;
		}

		void main() {
		    vec4 color = vertexColor;
		    if (color.a == 0.0) {
		        discard;
		    }

		    color *= ColorModulator;

		    #ifdef OIT_ALPHA_ONLY
		    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
		    #else
		    fragColor = calculateFinalColor(color);
		    #endif
		}
		""";

	@Test
	void positionColorGradientDitherOn262OnlyTouchesVaryingChannels() {
		String patched = ShaderSourcePatcher.patchGradientOnlyFragment(POSITION_COLOR_262, 1.0f);
		assertNotSame(POSITION_COLOR_262, patched);
		assertTrue(patched.startsWith("#version 330\n"));
		assertTrue(balanced(patched));
		// Mask comes from the interpolated input before vanilla's discard (derivatives stay defined).
		int mask = patched.indexOf("bvec4 ephemeraGradientVaries = greaterThan(fwidth(vertexColor), vec4(0.0));");
		assertTrue(mask > patched.indexOf("vec4 color = vertexColor;"));
		assertTrue(mask < patched.indexOf("discard;"));
		// Same modulation, then noise only on channels that vary (alpha included: sunrise fans fade alpha).
		assertTrue(patched.contains("color *= ColorModulator;\n    if (any(ephemeraGradientVaries)) {"));
		assertTrue(patched.contains("float ephemeraDither = ephemera_tpdf(gl_FragCoord.xy) * "
			+ String.format(java.util.Locale.ROOT, "%.6f", 1.0f / 255.0f) + ";"));
		assertTrue(patched.contains("color = clamp(color + ephemeraDither * vec4(ephemeraGradientVaries), 0.0, 1.0);"));
		assertTrue(patched.contains("    fragColor = color;\n}"));
		assertFalse(patched.contains("fragColor = color * ColorModulator;"));
		assertTrue(patched.indexOf("float ephemera_ign(") < patched.indexOf("float ephemera_tpdf("));
		assertTrue(patched.indexOf("float ephemera_tpdf(") < patched.indexOf("void main()"));
		assertTrue(patched.contains("// ephemera:gradient-dither"));
		assertEquals(patched, ShaderSourcePatcher.patchGradientOnlyFragment(patched, 1.0f), "idempotent");
	}

	@Test
	void positionColorGradientDitherOn263KeepsOitBranchesIntact() {
		String patched = ShaderSourcePatcher.patchGradientOnlyFragment(POSITION_COLOR_263, 2.0f);
		assertNotSame(POSITION_COLOR_263, patched);
		assertTrue(patched.startsWith("#version 330\n#extension GL_ARB_separate_shader_objects : require\n"));
		assertTrue(balanced(patched));
		int modulate = patched.indexOf("color *= ColorModulator;");
		int dither = patched.indexOf("if (any(ephemeraGradientVaries))");
		assertTrue(modulate >= 0 && dither > modulate);
		assertTrue(dither < patched.indexOf("#ifdef OIT_ALPHA_ONLY\n    executeAlphaOnlyPhase"));
		assertTrue(patched.contains("fragColor = calculateFinalColor(color);"));
		// The helper lands after the includes and the calculateFinalColor helper, before main.
		assertTrue(patched.indexOf("float ephemera_ign(") > patched.indexOf("vec4 calculateFinalColor("));
		assertTrue(patched.indexOf("float ephemera_ign(") < patched.indexOf("void main()"));
		assertEquals(patched, ShaderSourcePatcher.patchGradientOnlyFragment(patched, 2.0f), "idempotent");
	}

	@Test
	void positionColorGradientDitherFailsSoft() {
		assertSame(POSITION_COLOR_262, ShaderSourcePatcher.patchGradientOnlyFragment(POSITION_COLOR_262, 0.0f), "strength 0 is vanilla");
		assertSame(POSITION_COLOR_262, ShaderSourcePatcher.patchGradientOnlyFragment(POSITION_COLOR_262, Float.NaN));
		assertNull(ShaderSourcePatcher.patchGradientOnlyFragment(null, 1.0f));
		String reshaped = POSITION_COLOR_262.replace("fragColor = color * ColorModulator;", "fragColor = color * ColorModulator * 0.5;");
		assertSame(reshaped, ShaderSourcePatcher.patchGradientOnlyFragment(reshaped, 1.0f));
		String noInput = POSITION_COLOR_262.replace("vec4 color = vertexColor;", "vec4 color = vertexColor.bgra;");
		assertSame(noInput, ShaderSourcePatcher.patchGradientOnlyFragment(noInput, 1.0f));
		assertSame(SYNTHETIC, ShaderSourcePatcher.patchGradientOnlyFragment(SYNTHETIC, 1.0f), "other shaders untouched");
		assertSame(TERRAIN_FSH, ShaderSourcePatcher.patchGradientOnlyFragment(TERRAIN_FSH, 1.0f));
	}

	@Test
	void positionColorGradientDitherReusesExistingIgnHelper() {
		String withIgn = POSITION_COLOR_262.replace("in vec4 vertexColor;",
			"float ephemera_ign(vec2 p) {\n    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));\n}\n\nin vec4 vertexColor;");
		String patched = ShaderSourcePatcher.patchGradientOnlyFragment(withIgn, 1.0f);
		assertNotSame(withIgn, patched);
		assertEquals(1, count(patched, "float ephemera_ign("), "no duplicate helper definition");
		assertEquals(1, count(patched, "float ephemera_tpdf("));
	}

	@Test
	void nearChunkFadeKeepsCloseChunksOpaqueAndRampsTo32Blocks() {
		String patched = ShaderSourcePatcher.patchNearChunkFadeFragment(TERRAIN_FSH);
		assertNotSame(TERRAIN_FSH, patched);
		assertTrue(patched.startsWith("#version 330\n"));
		assertTrue(balanced(patched));
		assertTrue(patched.contains("return mix(fogged, color, mix(1.0, visibility, clamp((dist - 16.0) * 0.0625, 0.0, 1.0)));"));
		assertTrue(patched.contains(
			"color = ephemera_near_chunk_fade(sphericalVertexDistance, FogColor * vec4(1, 1, 1, color.a), color, ChunkVisibility);"));
		assertTrue(patched.indexOf("vec4 ephemera_near_chunk_fade(") < patched.indexOf("void main()"));
		assertFalse(ShaderSourcePatcher.isPatched(patched), "fog/dither rewrite must still run afterwards");
		assertFalse(patched.contains("color = mix(FogColor * vec4(1, 1, 1, color.a), color, ChunkVisibility);"));
		assertEquals(patched, ShaderSourcePatcher.patchNearChunkFadeFragment(patched), "idempotent");
		// Composes with the fog/dither rewrite.
		Result r = ShaderSourcePatcher.patch(patched, ALL);
		assertTrue(r.smoothFogApplied() && r.applyFogRewritten());
		assertTrue(r.source().contains("ephemera_near_chunk_fade(sphericalVertexDistance"));
	}

	@Test
	void nearChunkFadeRampMatchesVulkanMeshAndVanilla263() {
		// CPU mirror of mix(1.0, vis, clamp((d - 16) / 16, 0, 1)).
		assertEquals(1.0f, nearVisibility(0.0f, 0.0f));
		assertEquals(1.0f, nearVisibility(16.0f, 0.0f), "fully opaque inside 16 blocks");
		assertEquals(0.5f, nearVisibility(24.0f, 0.0f), 1.0e-6f);
		assertEquals(0.25f, nearVisibility(32.0f, 0.25f), 1.0e-6f, "vanilla fade from 32 blocks on");
		assertEquals(0.25f, nearVisibility(200.0f, 0.25f), 1.0e-6f);
		assertEquals(1.0f, nearVisibility(40.0f, 1.0f), "a settled section is never changed");
	}

	@Test
	void nearChunkFadeComposesWithSingleMdiInEitherOrder() {
		String mdiFirst = ShaderSourcePatcher.patchNearChunkFadeFragment(ShaderSourcePatcher.patchGlSingleMdiFragment(TERRAIN_FSH));
		String nearFirst = ShaderSourcePatcher.patchGlSingleMdiFragment(ShaderSourcePatcher.patchNearChunkFadeFragment(TERRAIN_FSH));
		String expected = "color = ephemera_near_chunk_fade(sphericalVertexDistance, FogColor * vec4(1, 1, 1, color.a), color, ephemeraChunkVisibility);";
		for (String s : new String[] {mdiFirst, nearFirst}) {
			assertTrue(s.contains(expected), s);
			assertEquals(1, count(s, "flat in float ephemeraChunkVisibility;"));
			assertEquals(1, count(s, "vec4 ephemera_near_chunk_fade("));
			assertFalse(s.contains(", ChunkVisibility);"));
			assertTrue(balanced(s));
			assertTrue(s.indexOf("flat in float ephemeraChunkVisibility;") < s.indexOf("void main()"));
		}
		// ShaderPatchService order (MDI, then near fade, then fog) stays stable on re-patching.
		String full = ShaderSourcePatcher.patchFragment(mdiFirst, ALL);
		assertEquals(full, ShaderSourcePatcher.patchFragment(ShaderSourcePatcher.patchNearChunkFadeFragment(
			ShaderSourcePatcher.patchGlSingleMdiFragment(full)), ALL));
	}

	@Test
	void nearChunkFadeLeaves263AndModifiedShadersAlone() {
		// 26.3 mixes with an already-ramped chunkVisibility varying.
		String vanilla263 = TERRAIN_FSH.replace(", ChunkVisibility);", ", chunkVisibility);");
		assertSame(vanilla263, ShaderSourcePatcher.patchNearChunkFadeFragment(vanilla263));
		String modified = TERRAIN_FSH.replace(", ChunkVisibility);", ", clamp(ChunkVisibility, 0.0, 1.0));");
		assertSame(modified, ShaderSourcePatcher.patchNearChunkFadeFragment(modified));
		assertSame(SYNTHETIC, ShaderSourcePatcher.patchNearChunkFadeFragment(SYNTHETIC));
		assertNull(ShaderSourcePatcher.patchNearChunkFadeFragment(null));
	}

	@Test
	void realVanillaTerrainAndPositionColorPatchFor262() throws IOException {
		Path dir = shaderDir();
		Assumptions.assumeTrue(dir != null, "MC 26.2 shader dump not present");
		String fsh = expandImports(dir, Files.readString(dir.resolve("core__terrain.fsh"), StandardCharsets.UTF_8));
		String near = ShaderSourcePatcher.patchNearChunkFadeFragment(ShaderSourcePatcher.patchGlSingleMdiFragment(fsh));
		assertTrue(near.contains("ephemera_near_chunk_fade(sphericalVertexDistance, FogColor * vec4(1, 1, 1, color.a), color, ephemeraChunkVisibility);"));
		assertTrue(balanced(near));
		Path pc = dir.resolve("core__position_color.fsh");
		Assumptions.assumeTrue(Files.exists(pc), "position_color dump not present");
		String pcSrc = expandImports(dir, Files.readString(pc, StandardCharsets.UTF_8));
		String patched = ShaderSourcePatcher.patchGradientOnlyFragment(pcSrc, 1.0f);
		assertNotSame(pcSrc, patched, "vanilla 26.2 position_color shape recognised");
		assertTrue(balanced(patched));
	}

	private static float nearVisibility(float dist, float vis) {
		float t = Math.max(0.0f, Math.min(1.0f, (dist - 16.0f) * 0.0625f));
		return 1.0f + (vis - 1.0f) * t;
	}

	private static double tpdf(double x, double y) {
		double n = ign(x, y) * 2.0 - 1.0;
		return Math.signum(n) * (1.0 - Math.sqrt(1.0 - Math.abs(n)));
	}

	private static double ign(double x, double y) {
		double inner = x * 0.06711056 + y * 0.00583715;
		inner -= Math.floor(inner);
		double v = 52.9829189 * inner;
		return v - Math.floor(v);
	}

	@Test
	void horizonTintOnlyWeightsRenderDistanceFog() {
		String patched = ShaderSourcePatcher.patchFragment(SYNTHETIC, new Options(false, false, 1.0f, true));
		// Seamless bell curve stays intact so rdFog == 0 and rdFog == 1 both carry zero tint.
		assertTrue(patched.contains("4.0 * rdFog * (1.0 - rdFog)"));
		assertTrue(patched.contains("(ephemeraLuma - envFog * ephemeraLuma)"));
		assertTrue(patched.contains("dot(fogColor.rgb, vec3(0.2126, 0.7152, 0.0722))"), "tint must scale with fog luminance");
		assertFalse(patched.contains("fma("), "GLSL 330 core shaders must not require GL_ARB_gpu_shader5 fma()");
		assertFalse(patched.contains("(rdFog * (1.0 - envFog))"), "linear ramp leaves a seam at rdFog == 1");
		assertTrue(patched.contains("fogRgb += fogRgb * (vec3(0.040, 0.016, -0.026) * ephemeraHaze);"));
		assertFalse(patched.contains("ephemera_ign"), "dither must stay off");
	}

	@Test
	void horizonBellVanishesAtBothFogEnds() {
		// Mirrors the emitted GLSL: fully fogged chunks must meet the exact fog/sky color.
		assertEquals(0.0, horizonHaze(0.0, 0.0, 1.0), 1e-9);
		assertEquals(0.0, horizonHaze(1.0, 0.0, 1.0), 1e-9);
		assertEquals(1.0, horizonHaze(0.5, 0.0, 1.0), 1e-9);
		assertEquals(0.0, horizonHaze(0.5, 1.0, 1.0), 1e-9, "environmental fog suppresses the tint");
		assertEquals(0.0, horizonHaze(0.5, 0.0, 0.0), 1e-9, "black night/End fog stays untinted");
	}

	private static double horizonHaze(double rdFog, double envFog, double fogLuminance) {
		return 4.0 * rdFog * (1.0 - rdFog) * (fogLuminance - envFog * fogLuminance);
	}

	@Test
	void vanillaApplyFogIsKeptUnderANewNameAndCallersStillResolve() {
		String patched = ShaderSourcePatcher.patchFragment(SYNTHETIC, ALL);
		assertTrue(patched.contains("vec4 ephemera_vanilla_apply_fog("));
		int vanillaAt = patched.indexOf("vec4 ephemera_vanilla_apply_fog(");
		int replacementAt = patched.indexOf("vec4 apply_fog(");
		int mainAt = patched.indexOf("void main()");
		assertTrue(vanillaAt < replacementAt && replacementAt < mainAt, "declaration order must precede use");
		assertTrue(balanced(patched));
	}

	@Test
	void heldWorldLightPatchesGlobalsAndTerrainVertexCleanlyAndComposesWithGlSingleMdiAndOit() {
		String expanded262 = """
			#version 330

			layout(std140) uniform Globals {
			    ivec3 CameraBlockPos;
			    vec3 CameraOffset;
			    vec2 ScreenSize;
			    float GlintAlpha;
			    float GameTime;
			    int MenuBlurRadius;
			    int UseRgss;
			};

			layout(std140) uniform ChunkSection {
			    mat4 ModelViewMat;
			    float ChunkVisibility;
			    ivec2 TextureSize;
			    ivec3 ChunkPosition;
			};

			in vec3 Position;
			in vec4 Color;
			in vec2 UV0;
			in ivec2 UV2;
			uniform sampler2D Sampler2;
			out vec4 vertexColor;

			void main() {
			    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
			    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
			    vertexColor = Color * sample_lightmap(Sampler2, UV2);
			}
			""";
		// Composes with OpenGL Single-MDI on 26.2
		String mdi = ShaderSourcePatcher.patchGlSingleMdiVertex(expanded262, 4096);
		String both = ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(mdi);
		assertNotSame(mdi, both);
		assertTrue(both.contains("vec4 EphemeraHeldLightPos;"));
		assertTrue(both.contains("vec4 EphemeraHeldLightParam;"));
		assertTrue(both.contains("ephemeraHeldLightUv"));
		assertTrue(both.contains("EphemeraBatchEntries[gl_BaseInstanceARB - 1]"));
		assertTrue(balanced(both));
		assertEquals(both, ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(both), "idempotent");

		// 26.3 separate globals.glsl include + terrain.vsh with OIT_ALPHA_ONLY guard
		String globals263 = """
			#ifndef MINECRAFT_GLOBALS_GLSL
			#define MINECRAFT_GLOBALS_GLSL

			layout(std140) uniform Globals {
			    ivec3 CameraBlockPos;
			    float GlintAlpha;
			    vec3 CameraOffset;
			    float GameTime;
			    vec2 ScreenSize;
			    int MenuBlurRadius;
			    int UseRgss;
			};

			#endif
			""";
		String patchedGlobals = ShaderSourcePatcher.patchGlobalsForHeldLight(globals263);
		assertNotSame(globals263, patchedGlobals);
		assertTrue(patchedGlobals.contains("vec4 EphemeraHeldLightPos;"));
		assertTrue(patchedGlobals.contains("vec4 EphemeraHeldLightParam;"));
		assertTrue(balanced(patchedGlobals));
		assertEquals(patchedGlobals, ShaderSourcePatcher.patchGlobalsForHeldLight(patchedGlobals), "idempotent");

		String terrain263 = """
			#version 330
			#include <minecraft:globals.glsl>
			void main() {
			    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
			    #ifndef OIT_ALPHA_ONLY
			    vertexColor = Color * sample_lightmap(Sampler2, UV2);
			    #else
			    vertexColor = Color;
			    #endif
			}
			""";
		String patched263 = ShaderSourcePatcher.patchTerrainHeldLightVertex(terrain263);
		assertNotSame(terrain263, patched263);
		assertTrue(patched263.contains("#ifndef OIT_ALPHA_ONLY"));
		assertTrue(patched263.contains("#else\n    vertexColor = Color;"));
		assertTrue(patched263.contains("ephemeraHeldLightUv"));
		assertTrue(balanced(patched263));
		assertEquals(patched263, ShaderSourcePatcher.patchTerrainHeldLightVertex(patched263), "idempotent");

		// Fails soft when Globals block or sample_lightmap anchor is absent
		String noGlobals = "#version 330\nvoid main() { vec3 pos = vec3(0.0); vertexColor = Color * sample_lightmap(Sampler2, UV2); }\n";
		assertSame(noGlobals, ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(noGlobals));
		String customLight = expanded262.replace("sample_lightmap(Sampler2, UV2)", "custom_lightmap(Sampler2, UV2)");
		assertSame(customLight, ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(customLight));
	}

	@Test
	void heldLightGlobalsBlocksMatchAcrossStages() {
		// GL links a program only when every uniform block is declared with identical members in
		// each stage that declares it, so the fragment Globals patch must append exactly what the
		// patched vertex Globals appends.
		String vs262 = """
			#version 330
			layout(std140) uniform Globals {
			    ivec3 CameraBlockPos;
			    float GlintAlpha;
			    vec3 CameraOffset;
			    float GameTime;
			    vec2 ScreenSize;
			    int MenuBlurRadius;
			    int UseRgss;
			};
			in vec3 Position;
			in vec4 Color;
			in ivec2 UV2;
			void main() {
			    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
			    vertexColor = Color * sample_lightmap(Sampler2, UV2);
			}
			""";
		String patchedVs = ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(vs262);
		String fs262 = """
			#version 330
			layout(std140) uniform Globals {
			    ivec3 CameraBlockPos;
			    float GlintAlpha;
			    vec3 CameraOffset;
			    float GameTime;
			    vec2 ScreenSize;
			    int MenuBlurRadius;
			    int UseRgss;
			};
			void main() {
			    vec4 color = texture(Sampler0, UV);
			}
			""";
		String patchedFs = ShaderSourcePatcher.patchGlobalsForHeldLight(fs262);
		assertNotSame(fs262, patchedFs);
		assertEquals(globalsBlock(patchedVs), globalsBlock(patchedFs),
			"Globals UBO must be identical across the terrain VS and FS for OpenGL linking");
		assertEquals(patchedFs, ShaderSourcePatcher.patchGlobalsForHeldLight(patchedFs), "idempotent");

		String globalsInclude263 = """
			#ifndef MINECRAFT_GLOBALS_GLSL
			#define MINECRAFT_GLOBALS_GLSL

			layout(std140) uniform Globals {
			    ivec3 CameraBlockPos;
			    float GlintAlpha;
			    vec3 CameraOffset;
			    float GameTime;
			    vec2 ScreenSize;
			    int MenuBlurRadius;
			    int UseRgss;
			};

			#endif
			""";
		String patchedGlobals263 = ShaderSourcePatcher.patchGlobalsForHeldLight(globalsInclude263);
		assertEquals(globalsBlock(patchedVs), globalsBlock(patchedGlobals263),
			"26.3 shared globals.glsl must match the 26.2 expanded vertex block");
	}

	/** 26.3 {@code core/terrain.vsh} / {@code core/terrain.fsh} (vanilla, includes unexpanded). */
	private static final String TERRAIN_VSH_263 = """
		#version 330
		#extension GL_ARB_separate_shader_objects : require

		#include <minecraft:globals.glsl>

		layout(location = 0) in vec3 Position;
		layout(location = 1) in vec4 Color;
		layout(location = 3) in ivec2 UV2;

		#ifndef OIT_ALPHA_ONLY
		uniform sampler2D Sampler2;
		#endif

		layout(location = 0) out float sphericalVertexDistance;
		layout(location = 1) out float cylindricalVertexDistance;
		layout(location = 2) out vec4 vertexColor;
		layout(location = 3) out vec2 texCoord0;
		layout(location = 4) out float chunkVisibility;

		void main() {
		    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
		    #ifndef OIT_ALPHA_ONLY
		    vertexColor = Color * sample_lightmap(Sampler2, UV2);
		    #else
		    vertexColor = Color;
		    #endif
		}
		""";

	private static final String TERRAIN_FSH_263 = """
		#version 330
		#extension GL_ARB_separate_shader_objects : require

		#include <minecraft:fog.glsl>
		#include <minecraft:globals.glsl>

		layout(location = 0) in float sphericalVertexDistance;
		layout(location = 1) in float cylindricalVertexDistance;
		layout(location = 2) in vec4 vertexColor;
		layout(location = 3) in vec2 texCoord0;
		layout(location = 4) in float chunkVisibility;

		#ifndef OIT_ALPHA_ONLY
		layout(location = 0) out vec4 fragColor;
		#endif

		void main() {
		    vec4 color = (UseRgss == 1 ? sampleRGSS(Sampler0, texCoord0, 1.0f / TextureSize) : sampleNearest(Sampler0, texCoord0, 1.0f / TextureSize)) * vertexColor;
		    #ifdef OIT_ALPHA_ONLY
		    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
		    #else
		    fragColor = color;
		    #endif
		}
		""";

	private static final String TERRAIN_FSH_262 = TERRAIN_FSH.replace("vec4 color = vec4(1.0);",
		"vec4 color = (UseRgss == 1 ? sampleRGSS(Sampler0, texCoord0, 1.0f / TextureSize) : sampleNearest(Sampler0, texCoord0, 1.0f / TextureSize)) * vertexColor;");

	@Test
	void heldLightGlobalsCarryTheVaryingsDefineOutsideTheBlock() {
		String globals = "#version 330\nlayout(std140) uniform Globals {\n    ivec3 CameraBlockPos;\n};\nvoid main() {}\n";
		String patched = ShaderSourcePatcher.patchGlobalsForHeldLight(globals);
		int blockEnd = patched.indexOf("};");
		assertTrue(patched.indexOf("vec4 EphemeraHeldLightParam;") < blockEnd);
		assertTrue(patched.indexOf("#define " + ShaderSourcePatcher.HELD_VARYINGS_DEFINE) > blockEnd, "define must follow the block, not sit inside it");
		assertEquals(1, count(patched, "#define " + ShaderSourcePatcher.HELD_VARYINGS_DEFINE));
	}

	@Test
	void heldLightVertexWritesFacingVaryingsOn262PlainAndSingleMdi() {
		String vs262 = """
			#version 330
			layout(std140) uniform Globals {
			    ivec3 CameraBlockPos;
			    vec3 CameraOffset;
			};
			in vec3 Position;
			in vec4 Color;
			in ivec2 UV2;
			uniform sampler2D Sampler2;
			out vec4 vertexColor;

			void main() {
			    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
			    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
			    vertexColor = Color * sample_lightmap(Sampler2, UV2);
			}
			""";
		for (String src : new String[] {vs262, ShaderSourcePatcher.patchGlSingleMdiVertex(vs262, 4096)}) {
			String patched = ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(src);
			assertNotSame(src, patched);
			// No explicit varying locations on 26.2: unqualified, matched by name (GL) / order (Vulkan).
			assertTrue(patched.contains("\nout vec4 ephemeraHeldBaseColor;\nout vec3 ephemeraHeldWorldPos;\n"));
			assertTrue(patched.indexOf("out vec3 ephemeraHeldWorldPos;") < patched.indexOf("void main()"));
			int posAt = patched.indexOf("vec3 pos = ");
			assertTrue(posAt < patched.indexOf("ephemeraHeldWorldPos = pos;"), "position written after it is computed");
			assertTrue(patched.contains("ephemeraHeldBaseColor = Color * sample_lightmap(Sampler2, UV2);"), "base keeps the vanilla lightmap color");
			assertTrue(patched.contains("vertexColor = Color * texture(Sampler2, clamp((ephemeraHeldLightUv"), "vertexColor stays the held-lit color");
			assertTrue(balanced(patched));
			assertEquals(patched, ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(patched), "idempotent");
		}
	}

	@Test
	void heldLightVertexOn263UsesNextFreeLocationsAndCoversOitAlphaOnly() {
		String patched = ShaderSourcePatcher.patchTerrainHeldLightVertex(TERRAIN_VSH_263);
		assertNotSame(TERRAIN_VSH_263, patched);
		assertTrue(patched.contains("layout(location = 5) out vec4 ephemeraHeldBaseColor;"));
		assertTrue(patched.contains("layout(location = 6) out vec3 ephemeraHeldWorldPos;"));
		// Written before the OIT_ALPHA_ONLY split, so the alpha-only variant (no Sampler2) defines them too.
		int baseInit = patched.indexOf("ephemeraHeldBaseColor = Color;");
		assertTrue(baseInit > 0 && baseInit < patched.indexOf("#ifndef OIT_ALPHA_ONLY\n    ephemeraHeldBaseColor = Color * sample_lightmap"));
		assertTrue(patched.contains("#else\n    vertexColor = Color;"));
		assertEquals(patched, ShaderSourcePatcher.patchTerrainHeldLightVertex(patched), "idempotent");

		String customLight = TERRAIN_VSH_263.replace("sample_lightmap(Sampler2, UV2)", "custom_lightmap(Sampler2, UV2)");
		assertSame(customLight, ShaderSourcePatcher.patchTerrainHeldLightVertex(customLight), "atomic: no varyings without the lightmap patch");
	}

	@Test
	void heldLightVaryingsFallbackZeroesVaryingsForRewrittenVertexShaders() {
		String vs = "#version 330\nout vec4 vertexColor;\nvoid main() {\n    vertexColor = vec4(1.0);\n}\n";
		String patched = ShaderSourcePatcher.patchTerrainHeldLightVaryingsFallback(vs);
		assertTrue(patched.contains("out vec3 ephemeraHeldWorldPos;"));
		assertTrue(patched.contains("void main() {\n    ephemeraHeldWorldPos = vec3(0.0);\n    ephemeraHeldBaseColor = vec4(0.0);"));
		assertEquals(patched, ShaderSourcePatcher.patchTerrainHeldLightVaryingsFallback(patched), "idempotent");
		assertSame(patched, ShaderSourcePatcher.patchTerrainHeldLightVaryingsFallback(patched));
		String noMain = "#version 330\nvoid ephemeraMain() {}\n";
		assertSame(noMain, ShaderSourcePatcher.patchTerrainHeldLightVaryingsFallback(noMain));
	}

	@Test
	void heldLightFragmentFadesByCameraOrientedFacingOn262And263() {
		String p262 = ShaderSourcePatcher.patchTerrainHeldLightFragment(TERRAIN_FSH_262);
		String p263 = ShaderSourcePatcher.patchTerrainHeldLightFragment(TERRAIN_FSH_263);
		for (String p : new String[] {p262, p263}) {
			assertTrue(p.contains("* ephemera_held_color(vertexColor);"));
			assertTrue(p.contains("cross(dFdx(ephemeraHeldWorldPos), dFdy(ephemeraHeldWorldPos))"));
			assertTrue(p.contains("if (dot(ephemeraN, ephemeraHeldWorldPos) > 0.0)"), "normal is oriented toward the camera");
			assertTrue(p.contains("mix(1.0, smoothstep(-0.20, 0.12, ephemeraNdotL), smoothstep(0.6, 1.6, ephemeraLightDist))"),
				"same facing curve as the Vulkan mesh path");
			assertTrue(p.contains("litColor.a);"), "alpha (cutout / OIT transmittance) is never changed");
			assertTrue(p.contains("#if defined(EPHEMERA_HELD_LIGHT_VARYINGS) && !defined(OIT_ALPHA_ONLY)"));
			// Varyings are guarded by the define the patched Globals carries, after the includes.
			int ifdef = p.indexOf("#ifdef EPHEMERA_HELD_LIGHT_VARYINGS");
			assertTrue(ifdef > p.lastIndexOf("Globals") || ifdef > p.indexOf("#include <minecraft:globals.glsl>"));
			assertTrue(p.indexOf("vec4 ephemera_held_color(") < p.indexOf("void main()"));
			assertTrue(balanced(p));
			assertEquals(p, ShaderSourcePatcher.patchTerrainHeldLightFragment(p), "idempotent");
		}
		assertTrue(p262.contains("\nin vec4 ephemeraHeldBaseColor;\nin vec3 ephemeraHeldWorldPos;\n"));
		assertTrue(p263.contains("layout(location = 5) in vec4 ephemeraHeldBaseColor;\nlayout(location = 6) in vec3 ephemeraHeldWorldPos;"));

		// Fails soft without the vanilla tint, and with the tint outside main().
		assertSame(TERRAIN_FSH, ShaderSourcePatcher.patchTerrainHeldLightFragment(TERRAIN_FSH));
		String wrapped = TERRAIN_FSH_262.replace("void main()", "void aurora_main()") + "void main() { aurora_main(); }\n";
		assertSame(wrapped, ShaderSourcePatcher.patchTerrainHeldLightFragment(wrapped));
	}

	@Test
	void heldLightFragmentComposesWithGlobalsSingleMdiNearFadeAndFog() {
		String globals = TERRAIN_FSH_262.replace("#version 330\n",
			"#version 330\nlayout(std140) uniform Globals {\n    ivec3 CameraBlockPos;\n    int UseRgss;\n};\n");
		String patched = ShaderSourcePatcher.patchFragment(ShaderSourcePatcher.patchNearChunkFadeFragment(
			ShaderSourcePatcher.patchTerrainHeldLightFragment(ShaderSourcePatcher.patchGlobalsForHeldLight(
				ShaderSourcePatcher.patchGlSingleMdiFragment(globals)))), ALL);
		assertTrue(patched.contains("ephemera_held_color(vertexColor)"));
		assertTrue(patched.contains("ephemera_near_chunk_fade(sphericalVertexDistance"));
		assertTrue(patched.contains("ephemeraChunkVisibility);"));
		assertTrue(patched.contains("vec4 ephemera_vanilla_apply_fog("));
		assertTrue(patched.indexOf("#define EPHEMERA_HELD_LIGHT_VARYINGS") < patched.indexOf("#ifdef EPHEMERA_HELD_LIGHT_VARYINGS"));
		assertTrue(balanced(patched));
	}

	@Test
	void cameraOrientedDerivativeNormalIsInvariantToBackendYFlipAndWinding() {
		java.util.Random rnd = new java.util.Random(11);
		for (int i = 0; i < 1000; i++) {
			double[] p = {rnd.nextDouble() * 40 - 20, rnd.nextDouble() * 40 - 20, rnd.nextDouble() * 40 - 20};
			double[] dx = {rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5};
			double[] dy = {rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5};
			double[] gl = orientedNormal(cross(dx, dy), p);
			// Vulkan's window-space Y runs the other way, negating dFdy; winding swaps dx/dy.
			double[] vk = orientedNormal(cross(dx, new double[] {-dy[0], -dy[1], -dy[2]}), p);
			double[] swapped = orientedNormal(cross(dy, dx), p);
			for (int k = 0; k < 3; k++) {
				assertEquals(gl[k], vk[k], 1e-12);
				assertEquals(gl[k], swapped[k], 1e-12);
			}
			assertTrue(gl[0] * -p[0] + gl[1] * -p[1] + gl[2] * -p[2] >= 0.0, "faces the camera");
		}
	}

	@Test
	void heldLightFacingDimsWallsLitFromBehindLikeTheVulkanMeshPath() {
		// Camera at the origin looking at a wall 3 blocks away (+Z); its camera-facing normal is -Z.
		double[] wallPos = {0.0, 0.0, 3.0};
		double[] n = orientedNormal(new double[] {0.0, 0.0, 1.0}, wallPos);
		assertEquals(-1.0, n[2], 1e-12);
		// Torch on the far side of the wall: no held light bleeds through...
		assertEquals(0.0, facing(n, wallPos, new double[] {0.0, 0.0, 5.0}), 1e-12);
		// ...while it is still blended in as it nears the surface, so it never pops.
		assertEquals(1.0 - smoothstep(0.6, 1.6, 1.0), facing(n, wallPos, new double[] {0.0, 0.0, 4.0}), 1e-12);
		// Torch in front of the wall, facing it: full held light.
		assertEquals(1.0, facing(n, wallPos, new double[] {0.0, 0.0, 0.5}), 1e-12);
		// Within 0.6 blocks of the light the facing term is disabled, like the mesh path.
		assertEquals(1.0, facing(n, wallPos, new double[] {0.0, 0.0, 3.5}), 1e-12);
	}

	private static double[] cross(double[] a, double[] b) {
		return new double[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
	}

	/** Mirrors the emitted GLSL: normalize, then flip toward the camera (origin). */
	private static double[] orientedNormal(double[] n, double[] pos) {
		double len = Math.sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]);
		double[] u = {n[0] / len, n[1] / len, n[2] / len};
		if (u[0] * pos[0] + u[1] * pos[1] + u[2] * pos[2] > 0.0) {
			u = new double[] {-u[0], -u[1], -u[2]};
		}
		return u;
	}

	private static double facing(double[] n, double[] pos, double[] light) {
		double[] l = {light[0] - pos[0], light[1] - pos[1], light[2] - pos[2]};
		double dist = Math.sqrt(l[0] * l[0] + l[1] * l[1] + l[2] * l[2]);
		double ndotl = (n[0] * l[0] + n[1] * l[1] + n[2] * l[2]) / dist;
		double t = smoothstep(0.6, 1.6, dist);
		return 1.0 + (smoothstep(-0.20, 0.12, ndotl) - 1.0) * t;
	}

	private static double smoothstep(double e0, double e1, double x) {
		double t = Math.max(0.0, Math.min(1.0, (x - e0) / (e1 - e0)));
		return t * t * (3.0 - 2.0 * t);
	}

	private static final String CLOUDS_FSH_262 = """
		#version 330

		#moj_import <minecraft:fog.glsl>


		in float vertexDistance;
		in vec4 vertexColor;

		out vec4 fragColor;

		void main() {
		    vec4 color = vertexColor;
		    color.a *= 1.0f - linear_fog_value(vertexDistance, 0, FogCloudsEnd);
		    fragColor = color;
		}
		""";

	private static final String CLOUDS_FSH_263 = """
		#version 330
		#extension GL_ARB_separate_shader_objects : require

		#include <minecraft:fog.glsl>
		#include <minecraft:oit.glsl>

		layout(location = 0) in float vertexDistance;
		layout(location = 1) in vec4 vertexColor;

		#ifndef OIT_ALPHA_ONLY
		layout(location = 0) out vec4 fragColor;
		#endif

		vec4 calculateFinalColor(vec4 color) {
		    #ifdef OIT_ACCUMULATE
		    color = sampleColorForAccumulation(color);
		    #endif
		    return color;
		}

		void main() {
		    vec4 color = vertexColor;
		    #ifndef OIT_DEPTH_BOUNDS
		    color.a *= 1.0f - linear_fog_value(vertexDistance, 0, FogCloudsEnd);
		    #endif

		    #ifdef OIT_ALPHA_ONLY
		    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
		    #else
		    fragColor = calculateFinalColor(color);
		    #endif
		}
		""";

	@Test
	void cloudFadeDitherOnlyTouchesThePartiallyFadedBandOn262And263() {
		for (String src : new String[] {CLOUDS_FSH_262, CLOUDS_FSH_263}) {
			String p = ShaderSourcePatcher.patchCloudFadeDither(src, 1.0f);
			assertNotSame(src, p);
			assertTrue(p.contains("float ephemeraCloudFade = 1.0f - linear_fog_value(vertexDistance, 0, FogCloudsEnd);\n    color.a *= ephemeraCloudFade;"));
			assertTrue(p.contains("if (ephemeraCloudFade > 0.0 && ephemeraCloudFade < 1.0)"), "opaque near and fully faded far clouds stay vanilla");
			assertTrue(p.contains("ephemera_cloud_tpdf(gl_FragCoord.xy) * 0.003922"));
			assertTrue(p.contains("clamp(color.a + "));
			assertTrue(p.indexOf("float ephemera_cloud_tpdf(") < p.indexOf("void main()"));
			assertFalse(p.contains(ShaderSourcePatcher.MARKER), "own marker so the fog patch still runs");
			assertTrue(balanced(p));
			assertEquals(p, ShaderSourcePatcher.patchCloudFadeDither(p, 1.0f), "idempotent");
		}
		assertTrue(ShaderSourcePatcher.patchCloudFadeDither(CLOUDS_FSH_263, 1.0f)
			.contains("#ifndef OIT_DEPTH_BOUNDS\n    float ephemeraCloudFade"), "stays inside the depth-bounds guard");
	}

	@Test
	void cloudFadeDitherFailsSoftAndComposesWithTheFogPatch() {
		assertSame(CLOUDS_FSH_262, ShaderSourcePatcher.patchCloudFadeDither(CLOUDS_FSH_262, 0.0f));
		assertSame(CLOUDS_FSH_262, ShaderSourcePatcher.patchCloudFadeDither(CLOUDS_FSH_262, Float.NaN));
		assertNull(ShaderSourcePatcher.patchCloudFadeDither(null, 1.0f));
		String custom = CLOUDS_FSH_262.replace("FogCloudsEnd", "CustomEnd");
		assertSame(custom, ShaderSourcePatcher.patchCloudFadeDither(custom, 1.0f));
		String twice = CLOUDS_FSH_262.replace("    fragColor = color;",
			"    color.a *= 1.0f - linear_fog_value(vertexDistance, 0, FogCloudsEnd);\n    fragColor = color;");
		assertSame(twice, ShaderSourcePatcher.patchCloudFadeDither(twice, 1.0f), "ambiguous shape");

		// 26.2 sources arrive with fog.glsl inlined; the fog/dither rewrite must still apply and the
		// cloud helper must not collide with the fog dither's ephemera_ign/ephemera_tpdf.
		String inlined = SYNTHETIC.replace("void main() {\n    fragColor = apply_fog(vec4(1.0), sphericalVertexDistance, cylindricalVertexDistance, 0.0, FogSkyEnd, FogSkyEnd, FogSkyEnd, FogColor);\n}",
			"in float vertexDistance;\nin vec4 vertexColor;\nvoid main() {\n    vec4 color = vertexColor;\n    color.a *= 1.0f - linear_fog_value(vertexDistance, 0, FogCloudsEnd);\n    fragColor = color;\n}");
		String both = ShaderSourcePatcher.patchFragment(ShaderSourcePatcher.patchCloudFadeDither(inlined, 1.0f), ALL);
		assertTrue(both.contains("ephemeraCloudFade"));
		assertTrue(both.contains(ShaderSourcePatcher.MARKER + " smooth-fog"));
		assertEquals(1, count(both, "float ephemera_cloud_tpdf("));
		assertEquals(1, count(both, "float ephemera_tpdf("));
		assertTrue(balanced(both));
	}

	@Test
	void realVanilla262TerrainAndCloudsPatchForHeldLightAndCloudDither() throws IOException {
		Path dir = shaderDir();
		Assumptions.assumeTrue(dir != null, "MC 26.2 shader dump not present");
		String vsh = expandImports(dir, Files.readString(dir.resolve("core__terrain.vsh"), StandardCharsets.UTF_8));
		String fsh = expandImports(dir, Files.readString(dir.resolve("core__terrain.fsh"), StandardCharsets.UTF_8));
		String vs = ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(vsh);
		String fs = ShaderSourcePatcher.patchTerrainHeldLightFragment(ShaderSourcePatcher.patchGlobalsForHeldLight(fsh));
		assertTrue(vs.contains("ephemeraHeldWorldPos = pos;"));
		assertTrue(fs.contains("ephemera_held_color(vertexColor)"));
		assertEquals(globalsBlock(vs), globalsBlock(fs), "Globals UBO identical across stages");
		String clouds = expandImports(dir, Files.readString(dir.resolve("core__rendertype_clouds.fsh"), StandardCharsets.UTF_8));
		String c = ShaderSourcePatcher.patchCloudFadeDither(clouds, 1.0f);
		assertNotSame(clouds, c, "vanilla 26.2 cloud fade recognised");
		assertTrue(balanced(c));
	}

	private static String globalsBlock(String source) {
		int decl = source.indexOf("uniform Globals {");
		assertTrue(decl >= 0, "Globals block missing");
		int open = source.indexOf('{', decl);
		return source.substring(decl, ShaderSourcePatcher.matchingBrace(source, open) + 1);
	}

	@Test
	void matchingBraceSkipsCommentsAndNesting() {
		String s = "{ a { b } // } \n /* } */ c }";
		assertEquals(s.length() - 1, ShaderSourcePatcher.matchingBrace(s, 0));
		assertEquals(-1, ShaderSourcePatcher.matchingBrace("{ { }", 0));
	}

	@Test
	void realVanillaShadersPatchCleanly() throws IOException {
		Path dir = shaderDir();
		Assumptions.assumeTrue(dir != null, "MC 26.2 shader dump not present");
		for (String name : new String[] {
			"core__sky.fsh", "core__terrain.fsh", "core__rendertype_clouds.fsh", "core__entity.fsh",
			"core__particle.fsh", "core__rendertype_lines.fsh"
		}) {
			String expanded = expandImports(dir, Files.readString(dir.resolve(name), StandardCharsets.UTF_8));
			assertTrue(ShaderSourcePatcher.definesFog(expanded), name + " should inline fog.glsl");
			Result r = ShaderSourcePatcher.patch(expanded, ALL);
			assertTrue(r.smoothFogApplied(), name + " smooth fog");
			assertTrue(r.applyFogRewritten(), name + " apply_fog rewrite");
			assertTrue(balanced(r.source()), name + " braces balanced");
			assertTrue(r.source().startsWith("#version 330"), name + " keeps #version first");
			assertEquals(1, count(r.source(), "\nvec4 apply_fog("), name);
			assertTrue(r.source().contains("void main()"), name + " main preserved");
			assertEquals(r.source(), ShaderSourcePatcher.patchFragment(r.source(), ALL), name + " idempotent");
		}
	}

	@Test
	void realFogIncludeAlonePatchesLinearFogValue() throws IOException {
		Path dir = shaderDir();
		Assumptions.assumeTrue(dir != null, "MC 26.2 shader dump not present");
		String fog = Files.readString(dir.resolve("include__fog.glsl"), StandardCharsets.UTF_8);
		Result r = ShaderSourcePatcher.patch(fog, ALL);
		assertTrue(r.smoothFogApplied());
		assertTrue(r.applyFogRewritten());
		// untouched helpers other shaders import
		assertTrue(r.source().contains("float fog_spherical_distance(vec3 pos)"));
		assertTrue(r.source().contains("float total_fog_value("));
	}

	private static Path shaderDir() {
		for (String candidate : new String[] {"build/mc262-specs/shaders", "../build/mc262-specs/shaders"}) {
			Path p = Path.of(candidate);
			if (Files.isDirectory(p) && Files.exists(p.resolve("include__fog.glsl"))) {
				return p;
			}
		}
		return null;
	}

	/** Minimal stand-in for GlslPreprocessor: inline {@code #moj_import <minecraft:x.glsl>} once, drop nested #version. */
	private static String expandImports(Path dir, String source) throws IOException {
		Pattern imp = Pattern.compile("#moj_import\\s*<minecraft:([\\w./]+)>");
		StringBuilder out = new StringBuilder();
		java.util.Set<String> seen = new java.util.HashSet<>();
		for (String line : source.split("\n", -1)) {
			Matcher m = imp.matcher(line);
			if (m.find()) {
				String file = m.group(1);
				if (seen.add(file)) {
					String body = Files.readString(dir.resolve("include__" + file), StandardCharsets.UTF_8);
					out.append(body.replaceFirst("(?m)^#version.*\\R", "")).append('\n');
				}
			} else {
				out.append(line).append('\n');
			}
		}
		return out.toString();
	}

	private static boolean balanced(String s) {
		int depth = 0;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '{') depth++;
			if (c == '}') depth--;
			if (depth < 0) return false;
		}
		return depth == 0;
	}

	private static int count(String haystack, String needle) {
		int n = 0;
		for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
			n++;
		}
		return n;
	}
}
