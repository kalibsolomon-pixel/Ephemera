package com.ephemera.core.visuals;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Idempotent, fail-soft patcher for Minecraft's preprocessed fragment shader sources
 * (after {@code #moj_import} expansion, so {@code fog.glsl} is inlined).
 *
 * <p>Output stays plain GLSL 330 with no extensions, so it compiles through both the
 * OpenGL driver and Blaze3D's GLSL-to-SPIR-V path. Each feature only applies when the
 * expected vanilla function shape is found; anything else is left byte-for-byte untouched.
 * The exception is the OpenGL-only single multi-draw terrain patch
 * ({@link #patchGlSingleMdiVertex}), which enables {@code GL_ARB_shader_draw_parameters}.
 */
public final class ShaderSourcePatcher {
	public static final String MARKER = "// ephemera:visuals-patched";
	private static final String VANILLA_APPLY_FOG = "ephemera_vanilla_apply_fog";
	/** Uniform block holding {@code (originX, originY, originZ, floatBits(visibility))} per single multi-draw entry. */
	public static final String GL_BATCH_BLOCK = "EphemeraTerrainBatch";
	private static final String GL_BATCH_VISIBILITY = "ephemeraChunkVisibility";
	private static final String MAIN_DECL = "void main()";
	private static final String VANILLA_TERRAIN_POS = "vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;";
	private static final String VANILLA_FADE_ARG = ", ChunkVisibility);";
	/** Prefix of the 26.2 {@code core/terrain.fsh} fade mix; its visibility argument may already be Single-MDI patched. */
	private static final String VANILLA_FADE_MIX = "color = mix(FogColor * vec4(1, 1, 1, color.a), color, ";
	private static final String NEAR_FADE_FN = "ephemera_near_chunk_fade";
	private static final String POSITION_COLOR_INPUT = "vec4 color = vertexColor;";
	/** 26.2 {@code core/position_color.fsh} output line. */
	private static final String POSITION_COLOR_OUT_262 = "fragColor = color * ColorModulator;";
	/** 26.3 {@code core/position_color.fsh} modulation (followed by the OIT / plain output branches). */
	private static final String POSITION_COLOR_MOD_263 = "color *= ColorModulator;";
	private static final String GRADIENT_MASK = "ephemeraGradientVaries";
	private static final String VANILLA_TERRAIN_LIGHTMAP = "vertexColor = Color * sample_lightmap(Sampler2, UV2);";
	public static final String HELD_LIGHT_POS_UNIFORM = "EphemeraHeldLightPos";
	public static final String HELD_LIGHT_PARAM_UNIFORM = "EphemeraHeldLightParam";
	private static final String HELD_LIGHT_LOCAL = "ephemeraHeldLightUv";
	/** Vanilla (held-light-free) lightmap color, so the fragment can fade the held light by surface facing. */
	private static final String HELD_BASE_VARYING = "ephemeraHeldBaseColor";
	/** Camera-relative position, whose screen-space derivatives give the geometric face normal. */
	private static final String HELD_POS_VARYING = "ephemeraHeldWorldPos";
	private static final String HELD_FACING_FN = "ephemera_held_color";
	private static final String HELD_FACING_MARKER = "// ephemera:held-light-facing";
	/**
	 * Defined by the 26.3 fragment {@code globals.glsl} include only when the vertex stage declares
	 * the held-light varyings; until then the fragment helper compiles to an identity.
	 */
	public static final String HELD_VARYINGS_DEFINE = "EPHEMERA_HELD_LIGHT_VARYINGS";
	/** Vanilla 26.2 / 26.3 {@code core/terrain.fsh} vertex color modulation of the albedo sample. */
	private static final String TERRAIN_FRAGMENT_TINT = "* vertexColor;";
	private static final Pattern GLOBALS_UBO_DECL = Pattern.compile("layout\\s*\\(\\s*std140\\s*\\)\\s*uniform\\s+Globals\\s*\\{");
	/** Camera-relative terrain vertex position; vanilla or rewritten by {@link #patchGlSingleMdiVertex}. */
	private static final Pattern TERRAIN_POS_DECL = Pattern.compile("\\bvec3\\s+pos\\s*=[^;]*;");
	private static final Pattern VARYING_LOCATION = Pattern.compile(
		"layout\\s*\\(\\s*location\\s*=\\s*(\\d+)\\s*\\)\\s*(?:(?:flat|smooth|noperspective|centroid)\\s+)*(in|out)\\b");
	private static final String CLOUD_MARKER = "// ephemera:cloud-fade-dither";
	private static final String CLOUD_FADE_LOCAL = "ephemeraCloudFade";
	/** Vanilla 26.2 {@code rendertype_clouds.fsh} / 26.3 {@code clouds.fsh} distance fade of the cloud alpha. */
	private static final Pattern CLOUD_FADE = Pattern.compile(
		"color\\.a\\s*\\*=\\s*(1\\.0f?\\s*-\\s*linear_fog_value\\s*\\(\\s*vertexDistance\\s*,[^;]*FogCloudsEnd\\s*\\))\\s*;");

	private static final Pattern LINEAR_FOG_DECL = Pattern.compile("\\bfloat\\s+linear_fog_value\\s*\\(");
	private static final Pattern LINEAR_FOG_RETURN = Pattern.compile(
		"return\\s*\\(\\s*vertexDistance\\s*-\\s*fogStart\\s*\\)\\s*/\\s*\\(\\s*fogEnd\\s*-\\s*fogStart\\s*\\)\\s*;");
	private static final Pattern APPLY_FOG_DECL = Pattern.compile(
		"\\bvec4\\s+apply_fog\\s*\\(\\s*vec4\\s+\\w+\\s*(?:,\\s*float\\s+\\w+\\s*){6},\\s*vec4\\s+\\w+\\s*\\)");

	private ShaderSourcePatcher() {}

	public record Options(boolean smoothFog, boolean gradientDither, float ditherStrength, boolean atmosphericHorizon) {
		public boolean ditherActive() {
			return gradientDither && ditherStrength > 0.0f;
		}

		public boolean any() {
			return smoothFog || ditherActive() || atmosphericHorizon;
		}
	}

	public record Result(String source, boolean smoothFogApplied, boolean applyFogRewritten) {
		public boolean changed() {
			return smoothFogApplied || applyFogRewritten;
		}
	}

	public static boolean isPatched(String source) {
		return source != null && source.contains(MARKER);
	}

	/** Cheap pre-check so callers can skip sources that do not define the fog helpers at all. */
	public static boolean definesFog(String source) {
		return source != null && LINEAR_FOG_DECL.matcher(source).find();
	}

	public static String patchFragment(String source, Options options) {
		return patch(source, options).source();
	}

	public static Result patch(String source, Options options) {
		if (source == null || source.isEmpty() || options == null || !options.any() || isPatched(source)
			|| !definesFog(source)) {
			return new Result(source, false, false);
		}

		String out = source;
		boolean smooth = false;
		if (options.smoothFog()) {
			Matcher m = LINEAR_FOG_RETURN.matcher(out);
			if (m.find()) {
				String replacement = MARKER + " smooth-fog\n"
					+ "    float ephemeraFogT = (vertexDistance - fogStart) / (fogEnd - fogStart);\n"
					+ "    return ephemeraFogT * ephemeraFogT * (3.0 - 2.0 * ephemeraFogT);";
				out = out.substring(0, m.start()) + replacement + out.substring(m.end());
				smooth = true;
			}
		}

		boolean rewritten = false;
		if (options.ditherActive() || options.atmosphericHorizon()) {
			Matcher m = APPLY_FOG_DECL.matcher(out);
			if (m.find()) {
				int bodyStart = out.indexOf('{', m.end());
				int bodyEnd = bodyStart < 0 ? -1 : matchingBrace(out, bodyStart);
				if (bodyEnd > 0) {
					String renamed = out.substring(m.start(), m.end()).replace("apply_fog", VANILLA_APPLY_FOG);
					String original = out.substring(0, m.start()) + renamed + out.substring(m.end(), bodyEnd + 1);
					out = original + "\n\n" + MARKER + " apply-fog\n" + buildApplyFog(options) + out.substring(bodyEnd + 1);
					rewritten = true;
				}
			}
		}

		if (!smooth && !rewritten) {
			return new Result(source, false, false);
		}
		return new Result(out, smooth, rewritten);
	}

	/** Interleaved gradient noise in [0, 1). */
	private static final String IGN_FN = "float ephemera_ign(vec2 p) {\n"
		+ "    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));\n"
		+ "}\n\n";

	/**
	 * Triangular-PDF IGN in (-1, 1), remapped from a single IGN sample so its spatial structure
	 * survives. Unlike uniform {@code ign - 0.5}, the error variance does not depend on the signal,
	 * so gradients show no residual banding or noise "pumping" between quantization steps. (Two IGN
	 * samples at an offset cannot be differenced instead: IGN is linear in the pixel position, so
	 * any offset only shifts it by a near-constant and the difference collapses to a fixed bias.)
	 */
	private static final String TPDF_FN = "float ephemera_tpdf(vec2 p) {\n"
		+ "    float n = ephemera_ign(p) * 2.0 - 1.0;\n"
		+ "    return sign(n) * (1.0 - sqrt(1.0 - abs(n)));\n"
		+ "}\n\n";
	private static final String TPDF_NOISE = "ephemera_tpdf(gl_FragCoord.xy)";
	private static final String NEAR_FADE_MARKER = "// ephemera:near-chunk-fade";
	private static final String GRADIENT_MARKER = "// ephemera:gradient-dither";

	private static String ditherScale(float ditherStrength) {
		return String.format(Locale.ROOT, "%.6f", ditherStrength / 255.0f);
	}

	private static String buildApplyFog(Options o) {
		StringBuilder sb = new StringBuilder(900);
		if (o.ditherActive()) {
			sb.append(IGN_FN).append(TPDF_FN);
		}
		sb.append("vec4 apply_fog(vec4 inColor, float sph, float cyl, float envStart, float envEnd, ")
			.append("float rdStart, float rdEnd, vec4 fogColor) {\n")
			.append("    float envFog = linear_fog_value(sph, envStart, envEnd);\n")
			.append("    float rdFog = linear_fog_value(cyl, rdStart, rdEnd);\n")
			.append("    float fogValue = max(envFog, rdFog);\n")
			.append("    vec3 fogRgb = fogColor.rgb;\n");
		if (o.atmosphericHorizon()) {
			// Warm the distance haze only mid-fade of render-distance fog (never underwater / in lava).
			// The bell 4t(1-t) is zero at rdFog = 1, so fully fogged chunks meet the exact sky color
			// with no seam. Under 26.3 OIT_ACCUMULATE, fogColor.rgb is already premultiplied by alpha,
			// so compute luminance from un-premultiplied FogColor.rgb to avoid alpha^2 attenuation.
			sb.append("#ifdef OIT_ACCUMULATE\n")
				.append("    float ephemeraLuma = dot(FogColor.rgb, vec3(0.2126, 0.7152, 0.0722));\n")
				.append("#else\n")
				.append("    float ephemeraLuma = dot(fogColor.rgb, vec3(0.2126, 0.7152, 0.0722));\n")
				.append("#endif\n")
				.append("    float ephemeraHaze = 4.0 * rdFog * (1.0 - rdFog) * (ephemeraLuma - envFog * ephemeraLuma);\n")
				.append("    fogRgb += fogRgb * (vec3(0.040, 0.016, -0.026) * ephemeraHaze);\n");
		}
		sb.append("    vec3 rgb = mix(inColor.rgb, fogRgb, fogValue * fogColor.a);\n");
		if (o.ditherActive()) {
			// Only dither the gradient itself: flat solid fog (fogValue == 1) stays noise-free. 26.3
			// OIT accumulation runs on premultiplied color, so the noise is weighted by alpha there or
			// low-alpha water and glass would accumulate visible brightening.
			sb.append("    if (fogValue > 0.0 && fogValue < 1.0) {\n")
				.append("        float ephemeraDither = ").append(TPDF_NOISE).append(" * ").append(ditherScale(o.ditherStrength())).append(";\n")
				.append("#ifdef OIT_ACCUMULATE\n")
				.append("        ephemeraDither *= inColor.a;\n")
				.append("#endif\n")
				.append("        rgb = max(rgb + ephemeraDither, vec3(0.0));\n")
				.append("    }\n");
		}
		sb.append("    return vec4(rgb, inColor.a);\n}");
		return sb.toString();
	}

	/**
	 * Gradient-only dithering for {@code core/position_color} (the sunrise/sunset fan, and any other
	 * interpolated-color geometry). Only channels whose interpolated value actually varies across the
	 * pixel quad receive triangular-PDF IGN noise, so flat UI and opaque quads stay bit-for-bit
	 * vanilla. Alpha counts too: the sunrise fan keeps its RGB constant and fades only alpha. The
	 * derivative is taken from {@code vertexColor} before vanilla's {@code discard}, where it is
	 * still defined for the whole quad. Accepts both the 26.2 and 26.3 shapes; returns {@code source}
	 * unchanged when neither is found, when {@code ditherStrength <= 0}, or when already patched.
	 */
	public static String patchGradientOnlyFragment(String source, float ditherStrength) {
		if (source == null || !(ditherStrength > 0.0f) || source.contains(GRADIENT_MASK) || !source.startsWith("#version")
			|| count(source, POSITION_COLOR_INPUT) != 1) {
			return source;
		}
		boolean shape263 = count(source, POSITION_COLOR_MOD_263) == 1;
		boolean shape262 = !shape263 && count(source, POSITION_COLOR_OUT_262) == 1;
		int mainAt = mainOutsideComments(source);
		if (!(shape263 || shape262) || mainAt < 0 || source.indexOf(POSITION_COLOR_INPUT) < mainAt) {
			return source;
		}
		String dither = "if (any(" + GRADIENT_MASK + ")) {\n"
			+ "        float ephemeraDither = " + TPDF_NOISE + " * " + ditherScale(ditherStrength) + ";\n"
			+ "        color = clamp(color + ephemeraDither * vec4(" + GRADIENT_MASK + "), 0.0, 1.0);\n"
			+ "    }";
		String out = source.replace(POSITION_COLOR_INPUT, POSITION_COLOR_INPUT + "\n"
			+ "    bvec4 " + GRADIENT_MASK + " = greaterThan(fwidth(vertexColor), vec4(0.0));");
		if (shape263) {
			out = out.replace(POSITION_COLOR_MOD_263, POSITION_COLOR_MOD_263 + "\n    " + dither);
		} else {
			out = out.replace(POSITION_COLOR_OUT_262, POSITION_COLOR_MOD_263 + "\n    " + dither + "\n    fragColor = color;");
		}
		String helper = (out.contains("float ephemera_ign(") ? "" : IGN_FN) + (out.contains("float ephemera_tpdf(") ? "" : TPDF_FN);
		int insertAt = mainOutsideComments(out);
		return out.substring(0, insertAt) + GRADIENT_MARKER + "\n" + helper + out.substring(insertAt);
	}

	/**
	 * Distance fade dithering for the cloud fragment shader (26.2 {@code core/rendertype_clouds},
	 * 26.3 {@code core/clouds}). Adds triangular-PDF IGN to the cloud alpha only while the distance
	 * fade is strictly between 0 and 1, so near opaque clouds and fully faded far clouds stay
	 * bit-for-bit vanilla while the long 8-bit alpha ramp in between stops banding into rings.
	 * The noise helper has its own name: on 26.3 the patched {@code fog.glsl} include may already
	 * define {@code ephemera_ign}/{@code ephemera_tpdf}, which this stage source cannot see.
	 * Returns {@code source} unchanged when the vanilla fade is not found, when
	 * {@code ditherStrength <= 0}, or when already patched.
	 */
	public static String patchCloudFadeDither(String source, float ditherStrength) {
		if (source == null || !(ditherStrength > 0.0f) || source.contains(CLOUD_MARKER) || !source.startsWith("#version")) {
			return source;
		}
		Matcher m = CLOUD_FADE.matcher(source);
		int mainAt = mainOutsideComments(source);
		if (mainAt < 0 || !m.find() || m.start() < mainAt) {
			return source;
		}
		int fadeStart = m.start();
		int fadeEnd = m.end();
		String fade = m.group(1);
		if (m.find()) {
			return source;
		}
		String replacement = "float " + CLOUD_FADE_LOCAL + " = " + fade + ";\n"
			+ "    color.a *= " + CLOUD_FADE_LOCAL + ";\n"
			+ "    if (" + CLOUD_FADE_LOCAL + " > 0.0 && " + CLOUD_FADE_LOCAL + " < 1.0) {\n"
			+ "        color.a = clamp(color.a + ephemera_cloud_tpdf(gl_FragCoord.xy) * " + ditherScale(ditherStrength) + ", 0.0, 1.0);\n"
			+ "    }";
		String helper = CLOUD_MARKER + "\n"
			+ "float ephemera_cloud_tpdf(vec2 p) {\n"
			+ "    float n = fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))) * 2.0 - 1.0;\n"
			+ "    return sign(n) * (1.0 - sqrt(1.0 - abs(n)));\n"
			+ "}\n\n";
		return source.substring(0, mainAt) + helper + source.substring(mainAt, fadeStart) + replacement + source.substring(fadeEnd);
	}

	/**
	 * Limit pixel snapping to magnified axes. With a wider footprint the offset would jump by
	 * 1 - 1/width texels whenever round() changes center, even for a tiny camera movement.
	 * Keep the original gradients for mip and anisotropy selection, including on grazing faces.
	 */
	public static String patchTerrainSampling(String source) {
		return patchTerrainSampling(source, false);
	}

	public static String patchTerrainSampling(String source, boolean linearMipSampler) {
		String signature = "vec4 sampleNearest(sampler2D source, vec2 uv, vec2 pixelSize, vec2 du, vec2 dv, vec2 texelScreenSize) {";
		String offset = "texelOffset = (texelOffset - 0.5f) * pixelSize / texelScreenSize + 0.5f;";
		if (source == null || count(source, signature) != 1) {
			return source;
		}
		int open = source.indexOf(signature) + signature.length() - 1;
		int close = matchingBrace(source, open);
		if (close < 0) {
			return source;
		}
		String body = source.substring(open, close);
		if (!body.contains("vec2 uvTexelCoords = uv / pixelSize;")
			|| !body.contains("vec2 texelCenter = round(uvTexelCoords) - 0.5f;")
			|| !body.contains("vec2 texelOffset = uvTexelCoords - texelCenter;")
			|| count(body, GRADIENT_SAMPLE) != 1 || count(body, offset) != 1) {
			return source;
		}
		String patched = body.replace(offset, offset.replace("texelScreenSize", "clamp(texelScreenSize, pixelSize * 0.00001, pixelSize)"))
			.replace(GRADIENT_SAMPLE, source.contains(FILTER_UNIFORM) ? PLAIN_SAMPLE + GRADIENT_SAMPLE
				// The 26.3 include does not declare the uniform itself.
				: "#ifdef MINECRAFT_GLOBALS_GLSL\n" + PLAIN_SAMPLE + "#endif\n" + GRADIENT_SAMPLE);
		return patchRgss(source.substring(0, open) + patched + source.substring(close), linearMipSampler);
	}

	/** Value of {@code UseRgss} for {@link #PLAIN_SAMPLE}. The game only tests for 1. */
	public static final int PLAIN_FILTERING = 2;
	private static final String FILTER_UNIFORM = "int UseRgss;";
	private static final String GRADIENT_SAMPLE = "    return textureGrad(source, uv, du, dv);";
	/**
	 * Without anisotropy the gradients only pick a mip level. Intel's integrated graphics take several steps to
	 * read a texture with gradients, so the level is worked out here for them. Modern cards are up to 5% faster
	 * with the gradients (measured on an RX 9070 XT), and the test itself costs them nothing.
	 */
	public static final String PLAIN_SAMPLE = """
		    if (UseRgss == 2) {
		        vec2 texelDx = du / pixelSize;
		        vec2 texelDy = dv / pixelSize;
		        return textureLod(source, uv, 0.5 * log2(max(dot(texelDx, texelDx), dot(texelDy, texelDy))));
		    }
		""";

	// Compare both axes in texels. A square footprint on a 2048 x 1024 atlas otherwise
	// enters RGSS a full level early on V. The geometric mean of derivative lengths in
	// log space is 1/4 log2 of the product of their squares, without three square roots.
	public static final String RGSS_FOOTPRINT = """
		    vec2 footprint = texelScreenSize / pixelSize;
		    float blendFactor = smoothstep(1.0, 2.0, max(footprint.x, footprint.y));
		    if (blendFactor <= 0.0) {
		        return sampleNearest(source, uv, pixelSize, du, dv, texelScreenSize);
		    }
		    vec2 dx = du / pixelSize;
		    vec2 dy = dv / pixelSize;
		    float mipLevelExact = 0.25 * log2(max(1.0, dot(dx, dx) * dot(dy, dy)));
		""";

	// Blending the same two mip levels commutes with the four-tap average. Keep the
	// footprint, rotation and nearest transition identical to the explicit LOD path.
	public static final String RGSS_LINEAR_MIPS = """
		    vec4 rgssColor = vec4(0.0);
		    for (int i = 0; i < 4; ++i) {
		        rgssColor += textureLod(source, uv + offsets[i] * pixelSize, mipLevelExact);
		    }
		    rgssColor *= 0.25;
		""";

	private static final String RGSS_EXPLICIT_MIPS = """
		    vec4 rgssColorLow = vec4(0.0);
		    vec4 rgssColorHigh = vec4(0.0);
		    for (int i = 0; i < 4; ++i) {
		        vec2 sampleUV = uv + offsets[i] * pixelSize;
		        rgssColorLow += textureLod(source, sampleUV, mipLevelLow);
		        rgssColorHigh += textureLod(source, sampleUV, mipLevelHigh);
		    }
		    rgssColorLow *= 0.25;
		    rgssColorHigh *= 0.25;

		    vec4 rgssColor = mix(rgssColorLow, rgssColorHigh, mipBlend);
		""";

	private static String patchRgss(String source, boolean linearMipSampler) {
		String signature = "vec4 sampleRGSS(sampler2D source, vec2 uv, vec2 pixelSize) {";
		if (count(source, signature) != 1) return source;
		int open = source.indexOf(signature) + signature.length() - 1;
		int close = matchingBrace(source, open);
		if (close < 0) return source;
		String body = source.substring(open, close).replace("\r\n", "\n");
		String original = """
			    float maxTexelSize = max(texelScreenSize.x, texelScreenSize.y);

			    float minPixelSize = min(pixelSize.x, pixelSize.y);

			    float transitionStart = minPixelSize * 1.0;
			    float transitionEnd = minPixelSize * 2.0;
			    float blendFactor = smoothstep(transitionStart, transitionEnd, maxTexelSize);

			    float duLength = length(du);
			    float dvLength = length(dv);
			    float minDerivative = min(duLength, dvLength);
			    float maxDerivative = max(duLength, dvLength);

			    float effectiveDerivative = sqrt(minDerivative * maxDerivative);

			    float mipLevelExact = max(0.0, log2(effectiveDerivative / minPixelSize));
			""";
		String nearest = "    vec4 nearestColor = sampleNearest(source, uv, pixelSize, du, dv, texelScreenSize);";
		if (count(body, original) != 1 || count(body, nearest) != 1
			|| !body.contains("vec4 rgssColor = mix(rgssColorLow, rgssColorHigh, mipBlend);")
			|| !body.endsWith("return mix(nearestColor, rgssColor, blendFactor);\n")) return source;
		if (linearMipSampler && count(body, RGSS_EXPLICIT_MIPS) == 1) {
			body = body.replace(RGSS_EXPLICIT_MIPS, RGSS_LINEAR_MIPS);
		}
		return source.substring(0, open) + body.replace(original, RGSS_FOOTPRINT)
			.replace(nearest, "    if (blendFactor >= 1.0) return rgssColor;\n" + nearest) + source.substring(close);
	}

	/**
	 * 26.2 {@code core/terrain.fsh}: keeps chunks within 16 blocks fully opaque and ramps the fade
	 * in between 16 and 32 blocks, matching 26.3's vertex-stage ramp and the Vulkan mesh path, so a
	 * section rebuilt right next to the camera never flashes fog-colored. The vanilla visibility
	 * argument stays last in the call, so this composes with {@link #patchGlSingleMdiFragment} in
	 * either order. Returns {@code source} unchanged when the vanilla fade mix is not found.
	 */
	public static String patchNearChunkFadeFragment(String source) {
		if (source == null || source.contains(NEAR_FADE_FN) || !source.startsWith("#version")
			|| !source.contains("sphericalVertexDistance") || count(source, VANILLA_FADE_MIX) != 1) {
			return source;
		}
		int mainAt = mainOutsideComments(source);
		int mixAt = source.indexOf(VANILLA_FADE_MIX);
		// Only the raw ChunkSection uniform (or its single multi-draw replacement); 26.3 passes an
		// already-ramped chunkVisibility varying here and needs nothing.
		String visibility = source.substring(mixAt + VANILLA_FADE_MIX.length());
		if (mainAt < 0 || mixAt < mainAt
			|| !(visibility.startsWith("ChunkVisibility);") || visibility.startsWith(GL_BATCH_VISIBILITY + ");"))) {
			return source;
		}
		// Own marker, not MARKER: the fog/dither rewrite still has to run on this source afterwards.
		String helper = NEAR_FADE_MARKER + "\n"
			+ "vec4 " + NEAR_FADE_FN + "(float dist, vec4 fogged, vec4 color, float visibility) {\n"
			+ "    return mix(fogged, color, mix(1.0, visibility, clamp((dist - 16.0) * 0.0625, 0.0, 1.0)));\n"
			+ "}\n\n";
		String out = source.substring(0, mainAt) + helper + source.substring(mainAt);
		return out.replace(VANILLA_FADE_MIX,
			"color = " + NEAR_FADE_FN + "(sphericalVertexDistance, FogColor * vec4(1, 1, 1, color.a), color, ");
	}

	/**
	 * OpenGL single multi-draw terrain: lets {@code core/terrain.vsh} take its section origin
	 * and fade visibility from {@code EphemeraBatchEntries[gl_BaseInstanceARB - 1]} when a draw
	 * has a non-zero base instance. Base instance 0 (vanilla, wireframe, translucent and
	 * fallback draws) keeps {@code ChunkPosition} and {@code ChunkVisibility} exactly. Returns
	 * {@code source} unchanged unless the vanilla shape is found.
	 */
	public static String patchGlSingleMdiVertex(String source, int maxEntries) {
		if (source == null || maxEntries <= 0 || source.contains(GL_BATCH_BLOCK) || !source.startsWith("#version")
			|| !source.contains("ChunkPosition") || !hasMainOutsideComments(source)
			|| !source.contains(VANILLA_TERRAIN_POS)) {
			return source;
		}
		int versionEnd = source.indexOf('\n');
		int insertAt = afterDirectivePreamble(source);
		if (versionEnd < 0 || insertAt <= versionEnd) {
			return source;
		}
		String declarations = "\nlayout(std140) uniform " + GL_BATCH_BLOCK + " {\n"
			+ "    uvec4 EphemeraBatchEntries[" + maxEntries + "];\n"
			+ "};\n"
			+ "flat out float " + GL_BATCH_VISIBILITY + ";\n\n";
		String out = source.substring(0, versionEnd + 1)
			+ "#extension GL_ARB_shader_draw_parameters : enable\n"
			+ source.substring(versionEnd + 1, insertAt)
			+ declarations
			+ source.substring(insertAt);
		return out.replace(VANILLA_TERRAIN_POS,
			"ivec3 ephemeraOrigin = ChunkPosition;\n"
				+ "    float ephemeraVis = ChunkVisibility;\n"
				+ "    if (gl_BaseInstanceARB > 0) {\n"
				+ "        uvec4 ephemeraEntry = EphemeraBatchEntries[gl_BaseInstanceARB - 1];\n"
				+ "        ephemeraOrigin = ivec3(ephemeraEntry.xyz);\n"
				+ "        ephemeraVis = uintBitsToFloat(ephemeraEntry.w);\n"
				+ "    }\n"
				+ "    " + GL_BATCH_VISIBILITY + " = ephemeraVis;\n"
				+ "    vec3 pos = Position + (ephemeraOrigin - CameraBlockPos) + CameraOffset;");
	}

	/**
	 * Fragment half of {@link #patchGlSingleMdiVertex}: the fade mix reads the visibility the
	 * vertex stage resolved instead of {@code ChunkVisibility}. Inserts the {@code flat in}
	 * declaration right after the {@code #version}/{@code #extension} preamble so mods that wrap
	 * {@code main()} into earlier helper functions (e.g. Aurora gradient dithering) or resource
	 * packs with {@code void main()} inside comments always see it declared in scope.
	 */
	public static String patchGlSingleMdiFragment(String source) {
		if (source == null || source.contains(GL_BATCH_VISIBILITY) || !source.startsWith("#version")
			|| !hasMainOutsideComments(source) || !source.contains(VANILLA_FADE_ARG)) {
			return source;
		}
		int insertAt = afterDirectivePreamble(source);
		if (insertAt < 0) {
			return source;
		}
		String out = source.substring(0, insertAt)
			+ "\nflat in float " + GL_BATCH_VISIBILITY + ";\n\n"
			+ source.substring(insertAt);
		return out.replace(VANILLA_FADE_ARG, ", " + GL_BATCH_VISIBILITY + ");");
	}

	/**
	 * Appends Ephemera's held-world-light uniforms to the end of {@code layout(std140) uniform Globals}.
	 * Safe for both 26.2 expanded terrain shaders and 26.3's {@code minecraft:globals.glsl} include;
	 * returns {@code source} unchanged if {@code Globals} is absent or already patched.
	 */
	public static String patchGlobalsForHeldLight(String source) {
		if (source == null || source.isEmpty() || source.contains(HELD_LIGHT_POS_UNIFORM)) {
			return source;
		}
		Matcher m = GLOBALS_UBO_DECL.matcher(source);
		if (!m.find()) {
			return source;
		}
		int openBrace = m.end() - 1;
		int closeBrace = matchingBrace(source, openBrace);
		if (closeBrace <= openBrace) {
			return source;
		}
		int blockEnd = source.indexOf(';', closeBrace);
		if (blockEnd < 0) {
			return source;
		}
		// The define travels with the members: a fragment stage only reads the held-light varyings
		// when its Globals carries them, which is exactly when the vertex stage writes them.
		return source.substring(0, closeBrace)
			+ "    vec4 " + HELD_LIGHT_POS_UNIFORM + ";\n"
			+ "    vec4 " + HELD_LIGHT_PARAM_UNIFORM + ";\n"
			+ source.substring(closeBrace, blockEnd + 1)
			+ "\n#define " + HELD_VARYINGS_DEFINE + "\n"
			+ source.substring(blockEnd + 1);
	}

	/**
	 * Patches {@code core/terrain.vsh} to blend the single interpolated held-item light into the
	 * block-light channel before sampling {@code Sampler2}, and to hand the fragment stage the
	 * vanilla lightmap color plus the camera-relative position for {@link #patchTerrainHeldLightFragment}.
	 * Keeps {@code OIT_ALPHA_ONLY} and {@code GlSingleMdiTerrain} untouched and stays plain GLSL 330
	 * across OpenGL and Vulkan.
	 *
	 * <p>Expects {@link #patchGlobalsForHeldLight} to have been applied to {@code Globals} (either
	 * inline on 26.2 or via the {@code minecraft:globals.glsl} include on 26.3). Returns {@code source}
	 * unchanged when the vanilla lightmap line is not found.
	 */
	public static String patchTerrainHeldLightVertex(String source) {
		if (source == null || source.isEmpty() || source.contains(HELD_LIGHT_LOCAL) || source.contains(HELD_POS_VARYING)
			|| count(source, VANILLA_TERRAIN_LIGHTMAP) != 1) {
			return source;
		}
		int mainAt = mainOutsideComments(source);
		Matcher pos = TERRAIN_POS_DECL.matcher(source);
		if (mainAt < 0 || !pos.find(mainAt) || source.indexOf(VANILLA_TERRAIN_LIGHTMAP) < pos.end()) {
			return source;
		}
		// Written right after `pos` so every variant (including OIT_ALPHA_ONLY, which skips the
		// lightmap) defines both varyings; the lightmap branch then overwrites the base color.
		String out = source.substring(0, pos.end())
			+ "\n    " + HELD_POS_VARYING + " = pos;\n"
			+ "    " + HELD_BASE_VARYING + " = Color;"
			+ source.substring(pos.end());
		String replacement =
			HELD_BASE_VARYING + " = Color * sample_lightmap(Sampler2, UV2);\n"
				+ "    vertexColor = " + HELD_BASE_VARYING + ";\n"
				+ "    if (" + HELD_LIGHT_PARAM_UNIFORM + ".x > 0.001) {\n"
				+ "        float ephemeraHeldDist = length(pos - " + HELD_LIGHT_POS_UNIFORM + ".xyz);\n"
				+ "        float ephemeraHeldT = 1.0 - ephemeraHeldDist * " + HELD_LIGHT_POS_UNIFORM + ".w;\n"
				+ "        if (ephemeraHeldT > 0.0) {\n"
				+ "            float ephemeraHeldDyn = min(240.0, " + HELD_LIGHT_PARAM_UNIFORM + ".x * ephemeraHeldT * ephemeraHeldT);\n"
				+ "            if (ephemeraHeldDyn > float(UV2.x)) {\n"
				+ "                vec2 " + HELD_LIGHT_LOCAL + " = vec2(ephemeraHeldDyn, float(UV2.y));\n"
				+ "                vertexColor = Color * texture(Sampler2, clamp((" + HELD_LIGHT_LOCAL + " / 256.0) + 0.5 / 16.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0)));\n"
				+ "            }\n"
				+ "        }\n"
				+ "    }";
		out = out.replace(VANILLA_TERRAIN_LIGHTMAP, replacement);
		return insertBeforeMain(out, heldVaryingDecls(out, "out"));
	}

	/**
	 * Fail-soft companion of {@link #patchTerrainHeldLightVertex} for a vertex shader whose lightmap
	 * expression was rewritten (e.g. by a resource pack): still declares the held-light varyings and
	 * zeroes them at the top of {@code main()}, so a patched fragment stage keeps linking. A zero
	 * position has no derivatives, so the fragment falls back to the plain vertex color. Returns
	 * {@code source} unchanged when the varyings already exist or {@code main()} is not found.
	 */
	public static String patchTerrainHeldLightVaryingsFallback(String source) {
		if (source == null || source.contains(HELD_POS_VARYING) || !source.startsWith("#version")) {
			return source;
		}
		int mainAt = mainOutsideComments(source);
		int bodyAt = mainAt < 0 ? -1 : source.indexOf('{', mainAt);
		if (bodyAt < 0) {
			return source;
		}
		String out = source.substring(0, bodyAt + 1)
			+ "\n    " + HELD_POS_VARYING + " = vec3(0.0);\n"
			+ "    " + HELD_BASE_VARYING + " = vec4(0.0);"
			+ source.substring(bodyAt + 1);
		return insertBeforeMain(out, heldVaryingDecls(out, "out"));
	}

	/**
	 * Fragment half of the held world light: fades the held light by how directly the surface faces
	 * it, matching the Vulkan mesh path's {@code mix(1, smoothstep(-0.20, 0.25, N.L), smoothstep(0.6,
	 * 1.6, dist))}, so walls lit from behind (the torch on the far side of a 1-block wall) no longer
	 * glow. The flat geometric normal comes from {@code cross(dFdx(pos), dFdy(pos))} and is then
	 * flipped to face the camera, which removes every dependence on the backend's window-space Y
	 * direction (OpenGL vs Vulkan) and on triangle winding (double-sided foliage).
	 *
	 * <p>The varyings and the facing term are compiled in only when {@code Globals} carries
	 * {@link #HELD_VARYINGS_DEFINE} (see {@link #patchGlobalsForHeldLight}); without it the helper is
	 * an identity, so the stage interface never references outputs the vertex stage lacks. Returns
	 * {@code source} unchanged unless the vanilla {@code * vertexColor;} tint is found once in
	 * {@code main()}.
	 */
	public static String patchTerrainHeldLightFragment(String source) {
		if (source == null || source.contains(HELD_FACING_FN) || !source.startsWith("#version")
			|| count(source, TERRAIN_FRAGMENT_TINT) != 1) {
			return source;
		}
		int mainAt = mainOutsideComments(source);
		if (mainAt < 0 || source.indexOf(TERRAIN_FRAGMENT_TINT) < mainAt) {
			return source;
		}
		String helper = HELD_FACING_MARKER + "\n"
			+ "#ifdef " + HELD_VARYINGS_DEFINE + "\n"
			+ heldVaryingDecls(source, "in")
			+ "#endif\n\n"
			+ "vec4 " + HELD_FACING_FN + "(vec4 litColor) {\n"
			+ "#if defined(" + HELD_VARYINGS_DEFINE + ") && !defined(OIT_ALPHA_ONLY)\n"
			// EphemeraHeldLightParam.x is a draw-uniform guard: keeping derivatives inside this
			// uniform branch stays 100% quad-coherent while skipping dFdx/dFdy/cross on every
			// terrain fragment when no held light is active.
			+ "    if (" + HELD_LIGHT_PARAM_UNIFORM + ".x > 0.001) {\n"
			+ "        vec3 ephemeraN = cross(dFdx(" + HELD_POS_VARYING + "), dFdy(" + HELD_POS_VARYING + "));\n"
			+ "        float ephemeraNLenSq = dot(ephemeraN, ephemeraN);\n"
			+ "        vec3 ephemeraToLight = " + HELD_LIGHT_POS_UNIFORM + ".xyz - " + HELD_POS_VARYING + ";\n"
			+ "        float ephemeraLightDist = length(ephemeraToLight);\n"
			+ "        if (ephemeraNLenSq > 1e-30 && ephemeraLightDist > 1e-4) {\n"
			+ "            ephemeraN *= inversesqrt(ephemeraNLenSq);\n"
			+ "            if (dot(ephemeraN, " + HELD_POS_VARYING + ") > 0.0) {\n"
			+ "                ephemeraN = -ephemeraN;\n"
			+ "            }\n"
			+ "            float ephemeraNdotL = dot(ephemeraN, ephemeraToLight) / ephemeraLightDist;\n"
			+ "            float ephemeraFacing = mix(1.0, smoothstep(-0.20, 0.12, ephemeraNdotL), smoothstep(0.6, 1.6, ephemeraLightDist));\n"
			+ "            return vec4(mix(" + HELD_BASE_VARYING + ".rgb, litColor.rgb, ephemeraFacing), litColor.a);\n"
			+ "        }\n"
			+ "    }\n"
			+ "#endif\n"
			+ "    return litColor;\n"
			+ "}\n\n";
		String out = source.replace(TERRAIN_FRAGMENT_TINT, "* " + HELD_FACING_FN + "(vertexColor);");
		return insertBeforeMain(out, helper);
	}

	/**
	 * Declarations for the two held-light varyings. Shaders with explicit varying locations (26.3)
	 * get the next two free locations, which line up across stages because vanilla's vertex outputs
	 * and fragment inputs share one location map; shaders without (26.2) stay unqualified and are
	 * matched by name on OpenGL and by declaration order (both appended last) on Vulkan.
	 */
	private static String heldVaryingDecls(String source, String qualifier) {
		int next = -1;
		Matcher m = VARYING_LOCATION.matcher(source);
		while (m.find()) {
			if (qualifier.equals(m.group(2))) {
				next = Math.max(next, Integer.parseInt(m.group(1)) + 1);
			}
		}
		String base = next >= 0 ? "layout(location = " + next + ") " : "";
		String pos = next >= 0 ? "layout(location = " + (next + 1) + ") " : "";
		return base + qualifier + " vec4 " + HELD_BASE_VARYING + ";\n"
			+ pos + qualifier + " vec3 " + HELD_POS_VARYING + ";\n";
	}

	private static String insertBeforeMain(String source, String text) {
		int mainAt = mainOutsideComments(source);
		return source.substring(0, mainAt) + text + "\n" + source.substring(mainAt);
	}

	/**
	 * Atomic 26.2 convenience helper for already-expanded {@code core/terrain.vsh}: patches both
	 * {@code uniform Globals} and the lightmap sample, or returns {@code source} unchanged if either
	 * anchor is missing.
	 */
	public static String patchExpandedTerrainHeldLightVertex(String source) {
		if (source == null || source.isEmpty() || source.contains(HELD_LIGHT_LOCAL)) {
			return source;
		}
		String withGlobals = patchGlobalsForHeldLight(source);
		if (withGlobals == source && !source.contains(HELD_LIGHT_POS_UNIFORM)) {
			return source;
		}
		String withBody = patchTerrainHeldLightVertex(withGlobals);
		return withBody == withGlobals ? source : withBody;
	}

	/**
	 * Returns the character index immediately after the leading {@code #version}, {@code #extension},
	 * blank lines, and comments — the earliest legal GLSL global-declaration insertion point.
	 */
	private static int afterDirectivePreamble(String s) {
		int n = s.length();
		int i = 0;
		int lastDirectiveEnd = -1;
		while (i < n) {
			// Skip leading horizontal whitespace and newlines
			while (i < n && (s.charAt(i) == ' ' || s.charAt(i) == '\t' || s.charAt(i) == '\r' || s.charAt(i) == '\n')) {
				i++;
			}
			if (i >= n) {
				break;
			}
			// Skip line comments
			if (s.charAt(i) == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
				int eol = s.indexOf('\n', i);
				if (eol < 0) {
					break;
				}
				i = eol + 1;
				continue;
			}
			// Skip block comments
			if (s.charAt(i) == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
				int end = s.indexOf("*/", i + 2);
				if (end < 0) {
					return -1;
				}
				i = end + 2;
				continue;
			}
			if (s.startsWith("#version", i) || s.startsWith("#extension", i)) {
				int eol = s.indexOf('\n', i);
				if (eol < 0) {
					return -1;
				}
				lastDirectiveEnd = eol + 1;
				i = eol + 1;
				continue;
			}
			break;
		}
		return lastDirectiveEnd;
	}

	/** True when a real {@code void main()} declaration exists outside GLSL comments. */
	private static boolean hasMainOutsideComments(String s) {
		return mainOutsideComments(s) >= 0;
	}

	private static int count(String haystack, String needle) {
		int n = 0;
		for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
			n++;
		}
		return n;
	}

	/** Index of the first real {@code void main()} declaration outside GLSL comments, or -1. */
	private static int mainOutsideComments(String s) {
		int n = s.length();
		for (int i = 0; i < n; i++) {
			char c = s.charAt(i);
			if (c == '/' && i + 1 < n) {
				char d = s.charAt(i + 1);
				if (d == '/') {
					int eol = s.indexOf('\n', i);
					if (eol < 0) {
						return -1;
					}
					i = eol;
					continue;
				}
				if (d == '*') {
					int end = s.indexOf("*/", i + 2);
					if (end < 0) {
						return -1;
					}
					i = end + 1;
					continue;
				}
			}
			if (c == 'v' && s.startsWith(MAIN_DECL, i)) {
				return i;
			}
		}
		return -1;
	}

	/** Index of the brace closing the one at {@code open}, skipping comments; -1 if unbalanced. */
	static int matchingBrace(String s, int open) {
		int depth = 0;
		int n = s.length();
		for (int i = open; i < n; i++) {
			char c = s.charAt(i);
			if (c == '/' && i + 1 < n) {
				char d = s.charAt(i + 1);
				if (d == '/') {
					int eol = s.indexOf('\n', i);
					if (eol < 0) {
						return -1;
					}
					i = eol;
					continue;
				}
				if (d == '*') {
					int end = s.indexOf("*/", i + 2);
					if (end < 0) {
						return -1;
					}
					i = end + 1;
					continue;
				}
			}
			if (c == '{') {
				depth++;
			} else if (c == '}') {
				depth--;
				if (depth == 0) {
					return i;
				}
			}
		}
		return -1;
	}
}
