package com.ephemera.render.terrain;

import com.ephemera.core.terrain.DirectionalFaceMask;
import com.ephemera.core.terrain.QuadBuckets;
import com.ephemera.core.terrain.MeshletBaker;
import com.ephemera.render.terrain.vulkan.VulkanMeshTerrainEngine;
import com.ephemera.core.terrain.SectionVertexBaker;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

/** Sorts 26.4 face records by winding, keeping the shared baked-quad table and its indices intact. */
public final class RegionVertexBaking {
	private static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();
	private static final ThreadLocal<RegionVertexBaking> WORKERS = ThreadLocal.withInitial(RegionVertexBaking::new);
	private final float[] corners = new float[12];
	private final float[] planes = new float[DirectionalFaceMask.FACING_COUNT];
	private final int[] counts = new int[DirectionalFaceMask.BUCKET_COUNT];
	private byte[] buckets = new byte[0];
	private byte[] sorted = new byte[0];
	private final MeshletBaker meshlets = new MeshletBaker();
	private ByteBuffer expanded = ByteBuffer.allocate(0);

	public static void bake(SectionPos pos, SectionCompiler.Results results) {
		boolean directional = TerrainFeatures.bakeDirectionalBuckets();
		boolean meshShaders = VulkanMeshTerrainEngine.get().isMeshBakingEligible();
		if ((!directional && !meshShaders) || !((Object) results instanceof CompileResultsLayout holder)) {
			return;
		}
		RegionVertexBaking worker = WORKERS.get();
		if (meshShaders) worker.meshlets.beginSection();
		QuadBuckets[] layout = null;
		try {
			for (ChunkSectionLayer layer : LAYERS) {
				MeshData mesh = results.renderedLayers.get(layer);
				if (mesh == null || layer.translucent() || mesh.indexBuffer() != null
						|| mesh.drawState().primitiveTopology() != PrimitiveTopology.QUADS) {
					continue;
				}
				int count = mesh.drawState().vertexCount() / 4;
				ByteBuffer data = mesh.vertexBuffer();
				if (layer.vertexBufferFaceSize() != 32 || layer.vertexBufferBakedFaceSize() != 128) continue;
				QuadBuckets faces = directional ? worker.sort(data, count, 32, 128) : null;
				if (meshShaders) worker.pack(data, count, layer.ordinal(), faces, worker.meshlets);
				if (faces != null) {
					if (layout == null) layout = new QuadBuckets[LAYERS.length];
					layout[layer.ordinal()] = faces;
				}
			}
			var baked = meshShaders ? worker.meshlets.finishPooled(pos.minBlockX(), pos.minBlockY(), pos.minBlockZ()) : null;
			if (layout != null || baked != null) {
				holder.ephemera$setLayout(new SectionLayout(pos.minBlockX(), pos.minBlockY(), pos.minBlockZ(), false, layout, baked));
			}
		} catch (RuntimeException e) {
			// A fully sorted layer is still valid when drawn without culling.
			TerrainFeatures.disableBaking(e);
		}
	}

	// Convert only the opaque layers needed by the mesh shader. Keep the GPU upload in
	// Minecraft's original format so the indexed path can draw pending or unsupported layers.
	void pack(ByteBuffer data, int count, int layer, @Nullable QuadBuckets layout, MeshletBaker output) {
		if (count <= 0 || count > data.remaining() / 32) return;
		int table = data.position() + count * 32;
		int available = (data.limit() - table) / 128;
		if ((data.limit() - table) % 128 != 0) return;
		int size = count * 4 * MeshletBaker.BLOCK_STRIDE;
		if (expanded.capacity() < size) expanded = ByteBuffer.allocate(size + size / 2).order(ByteOrder.nativeOrder());
		ByteBuffer dst = expanded.clear();
		ByteBuffer src = data.duplicate().order(ByteOrder.nativeOrder());
		for (int i = 0, p = src.position(); i < count; i++, p += 32) {
			int index = src.getInt(p + 20);
			if (index < 0 || index >= available) return;
			int offset = src.getInt(p);
			int color = src.getInt(p + 4);
			int brightness = src.getInt(p + 8);
			for (int v = 0, q = table + index * 128; v < 4; v++, q += 32) {
				dst.putFloat(src.getFloat(q) + ((offset & 255) - 7) / 15f);
				dst.putFloat(src.getFloat(q + 4) + ((offset >>> 8 & 255) - 7) / 15f);
				dst.putFloat(src.getFloat(q + 8) + ((offset >>> 16 & 255) - 7) / 15f);
				int shade = brightness >>> (8 * v) & 255;
				int r = ((color >>> 8 & 255) * shade + 127) / 255;
				int g = ((color >>> 16 & 255) * shade + 127) / 255;
				int b = ((color >>> 24) * shade + 127) / 255;
				dst.putInt(0xff000000 | b << 16 | g << 8 | r);
				dst.putFloat(src.getFloat(q + 12)).putFloat(src.getFloat(q + 16));
				int light = src.getShort(p + 12 + v * 2) & 65535;
				dst.putInt((light & 255) | (light & 0xff00) << 8);
			}
		}
		output.bakeLayer(dst.flip(), count * 4, layout, layer, 0, 0, 0, null);
	}

	@Nullable QuadBuckets sort(ByteBuffer data, int faces, int faceSize, int bakedSize) {
		if (faces <= 0 || faceSize != 32 || bakedSize != 128 || faces > data.remaining() / faceSize) return null;
		int bytes = faces * faceSize;
		int start = data.position();
		int baked = start + bytes;
		int available = (data.limit() - baked) / bakedSize;
		if (available == 0 || (data.limit() - baked) % bakedSize != 0) return null;
		if (buckets.length < faces) buckets = new byte[Integer.highestOneBit(faces) * 2];
		Arrays.fill(counts, 0);
		for (int b = 0; b < planes.length; b++) {
			planes[b] = DirectionalFaceMask.isPositive(b) ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY;
		}

		// Match terrain.vsh. The packed block offset is shared by all four corners.
		ByteBuffer src = data.duplicate().order(ByteOrder.nativeOrder());
		for (int i = 0, p = start; i < faces; i++, p += faceSize) {
			int index = src.getInt(p + 20);
			if (index < 0 || index >= available) return null;
			int offset = src.getInt(p);
			for (int v = 0, q = baked + index * bakedSize; v < 12; v += 3, q += bakedSize / 4) {
				corners[v] = src.getFloat(q) + ((offset & 255) - 7) / 15f;
				corners[v + 1] = src.getFloat(q + 4) + ((offset >>> 8 & 255) - 7) / 15f;
				corners[v + 2] = src.getFloat(q + 8) + ((offset >>> 16 & 255) - 7) / 15f;
			}
			int b = SectionVertexBaker.classify(corners);
			buckets[i] = (byte) b;
			counts[b]++;
			if (b < planes.length) {
				boolean positive = DirectionalFaceMask.isPositive(b);
				for (int j = DirectionalFaceMask.axisOf(b); j < 12; j += 3) {
					planes[b] = positive ? Math.min(planes[b], corners[j]) : Math.max(planes[b], corners[j]);
				}
			}
		}
		if (counts[DirectionalFaceMask.UNASSIGNED] == faces) return null;
		QuadBuckets layout = QuadBuckets.of(counts, planes);
		for (int b = 0; b < counts.length; b++) counts[b] = layout.start(b) * faceSize;
		if (sorted.length < bytes) sorted = new byte[buckets.length * faceSize];
		for (int i = 0; i < faces; i++) {
			int bucket = buckets[i];
			src.get(start + i * faceSize, sorted, counts[bucket], faceSize);
			counts[bucket] += faceSize;
		}
		data.put(start, sorted, 0, bytes);
		return layout;
	}
}
