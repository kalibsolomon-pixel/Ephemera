package com.ephemera.render.terrain;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.terrain.QuadBuckets;
import com.ephemera.core.terrain.SectionVertexBaker;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.regex.Pattern;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

/** Minecraft 1.21.11. Only the render thread queries the device. Builders see the result. */
public record IvyBridgeTerrain(@Nullable QuadBuckets solid, @Nullable QuadBuckets cutout) {
	public interface Mesh {
		@Nullable IvyBridgeTerrain ephemera$faces();
	}

	// The broader Gen7 driver workaround also matches unnamed Intel GPUs. Require a model here.
	private static final Pattern MODEL = Pattern.compile("\\bHD Graphics (?:4000|2500)\\b", Pattern.CASE_INSENSITIVE);
	private static final ThreadLocal<SectionVertexBaker> BAKER = ThreadLocal.withInitial(SectionVertexBaker::new);
	/** Keep faces close to the camera through view bobbing and float rounding. */
	private static final double MARGIN = 1.0;
	private static volatile boolean cull;

	static boolean matches(String renderer, String vendor) {
		return vendor != null && vendor.regionMatches(true, 0, "Intel", 0, 5)
			&& renderer != null && MODEL.matcher(renderer).find();
	}

	public static int configure(String renderer, String vendor, int requested, int processors, EphemeraConfig config) {
		cull = false;
		if (!config.terrainEngineEnabled || !matches(renderer, vendor)) return requested;

		// Each in-flight build holds a pack until its upload finishes. Leave room for one
		// pending upload and one build on dual-core laptops, without changing the shared executor.
		int packs = processors <= 4 && config.chunkBuilderThreads == 0 ? Math.min(requested, 2) : requested;
		cull = config.terrainMultiDraw && config.terrainDirectionalFaceCulling;
		LoggerFactory.getLogger("Ephemera/Terrain").info("Ivy Bridge terrain on {} (builder pack limit {}, directional culling requested {})",
			renderer, packs, cull);
		return packs;
	}

	public static boolean enabled() {
		return cull && ArenaTerrain.standardVertexShader();
	}

	/** Runs on the section builder before the mesh is handed to the render thread. */
	public static @Nullable IvyBridgeTerrain bake(SectionCompiler.Results result) {
		QuadBuckets solid = bakeLayer(result.renderedLayers.get(ChunkSectionLayer.SOLID), ChunkSectionLayer.SOLID);
		QuadBuckets cutout = bakeLayer(result.renderedLayers.get(ChunkSectionLayer.CUTOUT), ChunkSectionLayer.CUTOUT);
		return solid == null && cutout == null ? null : new IvyBridgeTerrain(solid, cutout);
	}

	private static @Nullable QuadBuckets bakeLayer(@Nullable MeshData mesh, ChunkSectionLayer layer) {
		if (mesh == null || mesh.indexBuffer() != null || !layer.pipeline().isCull()) return null;
		var state = mesh.drawState();
		if (state.mode() != VertexFormat.Mode.QUADS || state.format() != DefaultVertexFormat.BLOCK
				|| state.format() != layer.pipeline().getVertexFormat() || state.indexCount() != state.vertexCount() / 4 * 6) return null;
		var data = mesh.vertexBuffer();
		int stride = state.format().getVertexSize();
		if (data.isReadOnly() || data.remaining() != (long) state.vertexCount() * stride) return null;
		return BAKER.get().bake(data, state.vertexCount(), stride, 0, 0, 0, true);
	}

	/** Emit (first vertex, index count) pairs, with the camera relative to the section origin. */
	static int ranges(QuadBuckets layout, double x, double y, double z, int[] out) {
		int spans = layout.spans(layout.visibleMask(x, y, z, MARGIN), out);
		for (int i = 0; i < spans * 2; i += 2) {
			out[i + 1] = (out[i + 1] - out[i]) * 6;
			out[i] *= 4;
		}
		return spans;
	}

	/** A single [first index, end index) for drivers that cannot batch disjoint ranges. */
	long indices(ChunkSectionLayer layer, int count, double x, double y, double z) {
		QuadBuckets layout = layer == ChunkSectionLayer.SOLID ? solid : layer == ChunkSectionLayer.CUTOUT ? cutout : null;
		if (layout == null || layout.quadCount() * 6 != count) return count;
		long span = layout.coveringSpan(layout.visibleMask(x, y, z, MARGIN));
		return span * 6; // Both packed quad offsets fit in 32 bits after conversion to indices.
	}
}
