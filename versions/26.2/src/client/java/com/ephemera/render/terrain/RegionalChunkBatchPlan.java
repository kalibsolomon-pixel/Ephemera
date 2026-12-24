package com.ephemera.render.terrain;

import com.ephemera.core.terrain.IndirectCommandList;
import com.ephemera.render.backend.InternalRenderPass;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.terrain.gl.GlSingleMdiTerrain;
import com.ephemera.render.terrain.vulkan.VulkanMeshTerrainEngine;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicUniformStorage;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * One frame of terrain draws as multi-draw batches. A batch is every draw of a layer that
 * shares one {@code ChunkSection} uniform, vertex heap and index buffer; it executes as a
 * single multi-draw, or a plain {@code drawIndexed} when it holds one command. Two
 * execution modes, picked per device:
 *
 * <ul>
 *   <li><b>Direct</b> ({@code multiDrawDirectSeparate}, OpenGL): {@code multiDrawIndexed}
 *   ({@code glMultiDrawElementsBaseVertex}) reads byte offsets, index counts and base
 *   vertices from three reusable off-heap arrays. Nothing is uploaded to the GPU, so there
 *   is no indirect buffer to bind, orphan or synchronise.</li>
 *   <li><b>Indirect</b>: commands are written straight into the persistently mapped
 *   {@link IndirectBufferRing} buffer (OpenGL) or its staging buffer, uploaded once (Vulkan),
 *   and drawn with {@code drawIndexedIndirect}.</li>
 * </ul>
 *
 * <p>With OpenGL single multi-draw ({@link GlSingleMdiTerrain}) solid and cutout draws all use
 * uniform slot 0 and carry their region or fading section in {@code firstInstance}, so each
 * of those layers is one batch per vertex heap. Translucent draws may do the same, which lets
 * consecutive ones on the same heaps merge into one run.
 *
 * <p>Grouping:
 * <ul>
 *   <li>Sequentially indexed layers (solid, cutout) group freely: depth testing makes their
 *   order irrelevant, and batches keep first-seen (near-to-far) order. Common batches
 *   (small uniform slot, one of the first heaps, no own index buffer) are found through a
 *   flat table instead of a hash map.</li>
 *   <li>The translucent layer keeps vanilla's exact back-to-front order (visible order
 *   reversed); only consecutive draws with identical state are merged into one run.</li>
 * </ul>
 *
 * <p>Built by {@link ChunkRenderBatcher} during {@code prepareChunkRenders}, executed by the
 * {@code ChunkSectionsToRender.renderGroup} hook. A finished plan can be re-armed for a later
 * frame with {@link #reuse} when the batcher proves nothing it was built from changed.
 * Render thread only.
 */
public final class RegionalChunkBatchPlan {
	private static final InternalRenderPass.Label[] PASS_LABELS = Arrays.stream(ChunkSectionLayerGroup.values())
		.map(group -> (InternalRenderPass.Label) () -> "Section layers for " + group.label())
		.toArray(InternalRenderPass.Label[]::new);
	private static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();
	private static final int TRANSLUCENT = ChunkSectionLayer.TRANSLUCENT.ordinal();
	private static final GpuBufferSlice[] NO_SLICES = new GpuBufferSlice[0];
	/** Flat batch table: uniform slots {@code [0, FAST_UBOS)} times heaps {@code [0, FAST_HEAPS)}. */
	private static final int FAST_UBOS = 1024;
	private static final int FAST_HEAP_BITS = 2;
	private static final int FAST_HEAPS = 1 << FAST_HEAP_BITS;
	/** Pooled batches kept per layer between frames (covers worlds where most sections still fade in). */
	private static final int MAX_POOLED = 4096;
	private static final int MIN_DIRECT_COMMANDS = 1024;

	/** Mutable slots written in bulk by CountedUniformStorage into vanilla's mapped ring. */
	static final class SectionUniform implements DynamicUniformStorage.DynamicUniform {
		static final int SIZE = 96;
		private final Matrix4fc modelView;
		private int x;
		private int y;
		private int z;
		private float visibility;
		private int atlasWidth;
		private int atlasHeight;

		SectionUniform(Matrix4fc modelView) {
			this.modelView = modelView;
		}

		void set(int x, int y, int z, float visibility, int atlasWidth, int atlasHeight) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.visibility = visibility;
			this.atlasWidth = atlasWidth;
			this.atlasHeight = atlasHeight;
		}

		@Override
		public void write(ByteBuffer out) {
			// Match ChunkSectionInfo.write's std140 offsets and preserve the padding.
			int start = out.position();
			modelView.get(start, out);
			out.putFloat(start + 64, visibility);
			out.putInt(start + 72, atlasWidth);
			out.putInt(start + 76, atlasHeight);
			out.putInt(start + 80, x);
			out.putInt(start + 84, y);
			out.putInt(start + 88, z);
			out.position(start + SIZE);
		}
	}

	private SectionUniform[] sectionUniforms = new SectionUniform[64];

	void setSectionUniform(int slot, Matrix4fc modelView, int x, int y, int z,
						   float visibility, int atlasWidth, int atlasHeight) {
		if (slot >= sectionUniforms.length) {
			sectionUniforms = Arrays.copyOf(sectionUniforms, Math.max(slot + 1, sectionUniforms.length * 2));
		}
		SectionUniform uniform = sectionUniforms[slot];
		if (uniform == null) {
			sectionUniforms[slot] = uniform = new SectionUniform(modelView);
		}
		uniform.set(x, y, z, visibility, atlasWidth, atlasHeight);
	}

	void updateSectionVisibility(int slot, float visibility) {
		sectionUniforms[slot].visibility = visibility;
	}

	GpuBufferSlice[] uploadSectionUniforms(CountedUniformStorage storage, int count) {
		return count == 0 ? NO_SLICES : storage.ephemera$writeUniforms(sectionUniforms, count);
	}

	static final class Batch {
		static final int INDIRECT_SLICE_SLOTS = 4;
		int ubo;
		GpuBuffer vertexBuffer;
		GpuBufferSlice vertexSlice;
		@Nullable GpuBuffer indexBuffer;
		@Nullable IndexType indexType;
		final IndirectCommandList commands = new IndirectCommandList(8);
		int firstCommand;
		/**
		 * Ring-keyed cache of single-draw indirect slices across {@link IndirectBufferRing} buffers;
		 * retained across frames until {@link #clearIndirectCache} on plan release so steady-state
		 * draws avoid per-frame {@code GpuBufferSlice} churn.
		 */
		final GpuBufferSlice[] indirectSlices = new GpuBufferSlice[INDIRECT_SLICE_SLOTS];
		int indirectSliceNext;
		GpuBufferSlice @Nullable [] indirectChunks;
		int indirectChunkLimit;

		void drawIndirect(RenderPass pass, GpuBuffer buffer, int count, int limit) {
			int stride = IndirectCommandList.BYTES_PER_COMMAND;
			if (count <= limit) {
				long offset = (long) firstCommand * stride;
				long length = (long) count * stride;
				pass.drawIndexedIndirect(findOrCreateIndirectSlice(buffer, offset, length), count);
				return;
			}
			GpuBufferSlice[] chunks = indirectChunks;
			if (chunks == null || chunks[0].buffer() != buffer || indirectChunkLimit != limit) {
				chunks = new GpuBufferSlice[1 + (count - 1) / limit];
				for (int i = 0; i < chunks.length; i++) {
					int first = i * limit;
					int size = Math.min(count - first, limit);
					chunks[i] = buffer.slice(((long) firstCommand + first) * stride, (long) size * stride);
				}
				indirectChunks = chunks;
				indirectChunkLimit = limit;
			}
			int remaining = count;
			for (GpuBufferSlice chunk : chunks) {
				int size = Math.min(remaining, limit);
				pass.drawIndexedIndirect(chunk, size);
				remaining -= size;
			}
		}

		GpuBufferSlice findOrCreateIndirectSlice(GpuBuffer buffer, long offset, long length) {
			GpuBufferSlice[] ring = indirectSlices;
			int emptySlot = -1;
			for (int i = 0; i < INDIRECT_SLICE_SLOTS; i++) {
				GpuBufferSlice s = ring[i];
				if (s == null) {
					if (emptySlot < 0) {
						emptySlot = i;
					}
				} else if (s.buffer() == buffer) {
					if (s.offset() == offset && s.length() == length) {
						return s;
					}
					GpuBufferSlice created = buffer.slice(offset, length);
					ring[i] = created;
					return created;
				} else if (s.buffer().isClosed()) {
					ring[i] = null;
					if (emptySlot < 0) {
						emptySlot = i;
					}
				}
			}
			GpuBufferSlice created = buffer.slice(offset, length);
			int slot;
			if (emptySlot >= 0) {
				slot = emptySlot;
			} else {
				slot = indirectSliceNext;
				indirectSliceNext = (slot + 1) & (INDIRECT_SLICE_SLOTS - 1);
			}
			ring[slot] = created;
			return created;
		}

		void clearIndirectCache() {
			Arrays.fill(indirectSlices, null);
			indirectSliceNext = 0;
			indirectChunks = null;
			indirectChunkLimit = 0;
		}

		void reset(int ubo, GpuBuffer vertexBuffer, GpuBufferSlice vertexSlice,
				   @Nullable GpuBuffer indexBuffer, @Nullable IndexType indexType) {
			this.ubo = ubo;
			this.vertexBuffer = vertexBuffer;
			this.vertexSlice = vertexSlice;
			this.indexBuffer = indexBuffer;
			this.indexType = indexType;
			this.indirectChunks = null;
			commands.clear();
		}

		boolean sameState(int ubo, GpuBuffer vertexBuffer, @Nullable GpuBuffer indexBuffer, @Nullable IndexType indexType) {
			return this.ubo == ubo && this.vertexBuffer == vertexBuffer && this.indexBuffer == indexBuffer && this.indexType == indexType;
		}
	}

	private static final class Layer {
		final boolean ordered;
		final ObjectArrayList<Batch> batches = new ObjectArrayList<>();
		final ObjectArrayList<Batch> pool = new ObjectArrayList<>();
		int poolCursor;
		/** Batches keyed by {@code (ubo << FAST_HEAP_BITS) | heapId} for common states. */
		final Batch[] fast = new Batch[FAST_UBOS * FAST_HEAPS];
		int[] touched = new int[64];
		int touchedCount;
		/** Overflow for uniform slots, heaps or index buffers outside the flat table. */
		final Long2ObjectOpenHashMap<Batch> byKey = new Long2ObjectOpenHashMap<>();
		// Consecutive visible sections mostly share a region, so the last key usually hits.
		long lastKey = -1L;
		@Nullable Batch lastBatch;
		// Per-layer sequential memo: prevents SOLID/CUTOUT/TRANSLUCENT heap ping-pong in bufferId().
		int lastSeqUbo = -1;
		@Nullable GpuBuffer lastSeqVertex;
		@Nullable Batch lastSeqBatch;
		// Ordered layers stage draws in visible order and form runs once the frame is complete.
		final IndirectCommandList staged = new IndirectCommandList(64);
		int[] stagedUbo = new int[64];
		GpuBuffer[] stagedVertex = new GpuBuffer[64];
		GpuBuffer[] stagedIndex = new GpuBuffer[64];
		IndexType[] stagedType = new IndexType[64];

		Layer(boolean ordered) {
			this.ordered = ordered;
		}

		void clear() {
			for (int i = 0, n = batches.size(); i < n; i++) {
				Batch b = batches.get(i);
				b.vertexBuffer = null;
				b.vertexSlice = null;
				b.indexBuffer = null;
			}
			batches.clear();
			poolCursor = 0;
			for (int i = 0; i < touchedCount; i++) {
				fast[touched[i]] = null;
			}
			touchedCount = 0;
			if (!byKey.isEmpty()) {
				byKey.clear();
			}
			lastKey = -1L;
			lastBatch = null;
			lastSeqUbo = -1;
			lastSeqVertex = null;
			lastSeqBatch = null;
			int n = staged.size();
			java.util.Arrays.fill(stagedVertex, 0, n, null);
			java.util.Arrays.fill(stagedIndex, 0, n, null);
			staged.clear();
		}

		Batch newBatch(int ubo, GpuBuffer vertexBuffer, GpuBufferSlice vertexSlice,
					   @Nullable GpuBuffer indexBuffer, @Nullable IndexType indexType) {
			Batch b;
			int idx = poolCursor++;
			if (idx < pool.size()) {
				b = pool.get(idx);
			} else {
				b = new Batch();
				if (pool.size() < MAX_POOLED) {
					pool.add(b);
				}
			}
			b.reset(ubo, vertexBuffer, vertexSlice, indexBuffer, indexType);
			batches.add(b);
			return b;
		}

		void touch(int slot) {
			if (touchedCount == touched.length) {
				touched = java.util.Arrays.copyOf(touched, touchedCount * 2);
			}
			touched[touchedCount++] = slot;
		}
	}

	private final Layer[] layers = new Layer[LAYERS.length];
	private final IndirectBufferRing ring = new IndirectBufferRing();
	final TranslucentSources translucentSources = new TranslucentSources();
	private final IndirectBufferRing translucentRing = new IndirectBufferRing();
	private @Nullable GpuBuffer translucentIndirect;
	private static final int VERTEX_SLICE_CACHE_SLOTS = 16;
	/** Per-frame identity ids for heap buffers, used in batch keys. */
	private GpuBuffer[] bufferIds = new GpuBuffer[16];
	private GpuBufferSlice[] bufferSlices = new GpuBufferSlice[16];
	private final GpuBufferSlice[] cachedVertexSlices = new GpuBufferSlice[VERTEX_SLICE_CACHE_SLOTS];
	private int cachedVertexSliceNext;
	private int bufferIdCount;
	private @Nullable GpuBuffer lastBuffer;
	private int lastBufferId;

	// Direct mode: client-memory multi-draw parameters, valid until the next build.
	private @Nullable PointerBuffer directOffsets;
	private @Nullable IntBuffer directCounts;
	private @Nullable IntBuffer directBaseVertices;
	private boolean direct;

	private @Nullable ChunkSectionsToRender owner;
	private @Nullable GpuTextureView textureView;
	private GpuBufferSlice[] ubos = NO_SLICES;
	private @Nullable GpuBuffer indirect;
	private int maxIndicesRequired;
	private int lastCommands;
	private int lastBatches;
	private boolean built;
	private boolean glSingleMdi;

	RegionalChunkBatchPlan() {
		for (int l = 0; l < layers.length; l++) {
			layers[l] = new Layer(l == TRANSLUCENT);
		}
	}

	/** Draw commands issued last frame. */
	public int lastCommandCount() {
		return lastCommands;
	}

	/** Batches (pass binds + draw calls) issued last frame. */
	public int lastBatchCount() {
		return lastBatches;
	}

	/** True when the last built plan draws with direct (client-memory) multi-draw. */
	public boolean lastDirect() {
		return direct;
	}

	void begin() {
		owner = null;
		textureView = null;
		indirect = null;
		translucentIndirect = null;
		translucentSources.clear();
		ubos = NO_SLICES;
		maxIndicesRequired = 0;
		built = false;
		for (Layer layer : layers) {
			layer.clear();
		}
		java.util.Arrays.fill(bufferIds, 0, bufferIdCount, null);
		java.util.Arrays.fill(bufferSlices, 0, bufferIdCount, null);
		bufferIdCount = 0;
		lastBuffer = null;
	}

	/** Sequentially indexed spans ({@code [startQuad, endQuad)} pairs from {@code spanOffset}), each command carrying {@code firstInstance}. */
	void addQuadSpans(int layer, int ubo, GpuBuffer vertexBuffer, int baseVertex, int[] spans, int spanOffset, int spanCount,
					  int firstInstance) {
		if (spanCount == 0) {
			return;
		}
		Batch b = sequentialBatch(layers[layer], ubo, vertexBuffer);
		int largest = b.commands.addQuadSpans(baseVertex, spans, spanOffset, spanCount, firstInstance);
		if (largest > maxIndicesRequired) {
			maxIndicesRequired = largest;
		}
	}

	/** A whole sequentially indexed section layer carrying {@code firstInstance}. */
	void addSequential(int layer, int ubo, GpuBuffer vertexBuffer, int baseVertex, int indexCount, int firstInstance) {
		Layer target = layers[layer];
		if (target.ordered) {
			stageOrdered(target, ubo, vertexBuffer, null, null, 0, indexCount, baseVertex, firstInstance);
		} else {
			sequentialBatch(target, ubo, vertexBuffer).commands.add(indexCount, 1, 0, baseVertex, firstInstance);
		}
		if (indexCount > maxIndicesRequired) {
			maxIndicesRequired = indexCount;
		}
	}

	/** A section layer with its own (sorted) index buffer, carrying {@code firstInstance}. */
	void addIndexed(int layer, int ubo, GpuBuffer vertexBuffer, GpuBuffer indexBuffer, IndexType indexType,
					int firstIndex, int indexCount, int baseVertex, int firstInstance) {
		Layer target = layers[layer];
		if (!target.ordered) {
			groupedBatch(target, ubo, vertexBuffer, indexBuffer, indexType).commands.add(indexCount, 1, firstIndex, baseVertex, firstInstance);
			return;
		}
		stageOrdered(target, ubo, vertexBuffer, indexBuffer, indexType, firstIndex, indexCount, baseVertex, firstInstance);
	}

	private void stageOrdered(Layer target, int ubo, GpuBuffer vertexBuffer, @Nullable GpuBuffer indexBuffer,
							  @Nullable IndexType indexType, int firstIndex, int indexCount, int baseVertex,
							  int firstInstance) {
		int i = target.staged.size();
		if (i == target.stagedUbo.length) {
			int n = i * 2;
			target.stagedUbo = java.util.Arrays.copyOf(target.stagedUbo, n);
			target.stagedVertex = java.util.Arrays.copyOf(target.stagedVertex, n);
			target.stagedIndex = java.util.Arrays.copyOf(target.stagedIndex, n);
			target.stagedType = java.util.Arrays.copyOf(target.stagedType, n);
		}
		target.stagedUbo[i] = ubo;
		target.stagedVertex[i] = vertexBuffer;
		target.stagedIndex[i] = indexBuffer;
		target.stagedType[i] = indexType;
		target.staged.add(indexCount, 1, firstIndex, baseVertex, firstInstance);
	}

	/** Batch for sequential-index draws: per-layer 1-slot memo, then flat array read, no hashing. */
	private Batch sequentialBatch(Layer layer, int ubo, GpuBuffer vertexBuffer) {
		if (layer.lastSeqVertex == vertexBuffer && layer.lastSeqUbo == ubo && layer.lastSeqBatch != null) {
			return layer.lastSeqBatch;
		}
		int vertexId = bufferId(vertexBuffer);
		Batch b;
		if (ubo < FAST_UBOS && vertexId < FAST_HEAPS) {
			int slot = (ubo << FAST_HEAP_BITS) | vertexId;
			b = layer.fast[slot];
			if (b == null) {
				b = layer.newBatch(ubo, vertexBuffer, vertexSlice(vertexId, vertexBuffer), null, null);
				layer.fast[slot] = b;
				layer.touch(slot);
			}
		} else {
			b = keyedBatch(layer, ubo, vertexId, vertexBuffer, null, null);
		}
		layer.lastSeqUbo = ubo;
		layer.lastSeqVertex = vertexBuffer;
		layer.lastSeqBatch = b;
		return b;
	}

	private Batch groupedBatch(Layer layer, int ubo, GpuBuffer vertexBuffer,
							   @Nullable GpuBuffer indexBuffer, @Nullable IndexType indexType) {
		if (indexBuffer == null) {
			return sequentialBatch(layer, ubo, vertexBuffer);
		}
		return keyedBatch(layer, ubo, bufferId(vertexBuffer), vertexBuffer, indexBuffer, indexType);
	}

	private Batch keyedBatch(Layer layer, int ubo, int vertexId, GpuBuffer vertexBuffer,
							 @Nullable GpuBuffer indexBuffer, @Nullable IndexType indexType) {
		int indexId = indexBuffer == null ? 0 : bufferId(indexBuffer) + 1;
		int typeId = indexType == null ? 0 : indexType.ordinal() + 1;
		long key = ((long) ubo << 32) | ((long) vertexId << 16) | ((long) indexId << 2) | typeId;
		if (key == layer.lastKey && layer.lastBatch != null) {
			return layer.lastBatch;
		}
		Batch b = layer.byKey.get(key);
		if (b == null) {
			b = layer.newBatch(ubo, vertexBuffer, vertexSlice(vertexId, vertexBuffer), indexBuffer, indexType);
			layer.byKey.put(key, b);
		}
		layer.lastKey = key;
		layer.lastBatch = b;
		return b;
	}

	private int bufferId(GpuBuffer buffer) {
		if (buffer == lastBuffer) {
			return lastBufferId;
		}
		GpuBuffer[] ids = bufferIds;
		int id = -1;
		for (int i = 0; i < bufferIdCount; i++) {
			if (ids[i] == buffer) {
				id = i;
				break;
			}
		}
		if (id < 0) {
			if (bufferIdCount == ids.length) {
				bufferIds = ids = java.util.Arrays.copyOf(ids, ids.length * 2);
				bufferSlices = java.util.Arrays.copyOf(bufferSlices, ids.length);
			}
			ids[bufferIdCount] = buffer;
			bufferSlices[bufferIdCount] = null;
			id = bufferIdCount++;
		}
		lastBuffer = buffer;
		lastBufferId = id;
		return id;
	}

	private GpuBufferSlice vertexSlice(int vertexId, GpuBuffer buffer) {
		GpuBufferSlice slice = bufferSlices[vertexId];
		if (slice != null) {
			return slice;
		}
		int emptySlot = -1;
		for (int i = 0; i < VERTEX_SLICE_CACHE_SLOTS; i++) {
			GpuBufferSlice cached = cachedVertexSlices[i];
			if (cached == null) {
				if (emptySlot < 0) {
					emptySlot = i;
				}
			} else if (cached.buffer() == buffer) {
				bufferSlices[vertexId] = cached;
				return cached;
			} else if (cached.buffer().isClosed()) {
				cachedVertexSlices[i] = null;
				if (emptySlot < 0) {
					emptySlot = i;
				}
			}
		}
		slice = buffer.slice();
		int slot;
		if (emptySlot >= 0) {
			slot = emptySlot;
		} else {
			slot = cachedVertexSliceNext;
			cachedVertexSliceNext = (slot + 1) & (VERTEX_SLICE_CACHE_SLOTS - 1);
		}
		cachedVertexSlices[slot] = slice;
		bufferSlices[vertexId] = slice;
		return slice;
	}

	private void finishOrdered() {
		Layer translucent = layers[TRANSLUCENT];
		IndirectCommandList staged = translucent.staged;
		Batch run = null;
		for (int i = staged.size() - 1; i >= 0; i--) {
			int ubo = translucent.stagedUbo[i];
			GpuBuffer vertex = translucent.stagedVertex[i];
			GpuBuffer index = translucent.stagedIndex[i];
			IndexType type = translucent.stagedType[i];
			if (run == null || !run.sameState(ubo, vertex, index, type)) {
				run = translucent.newBatch(ubo, vertex, vertexSlice(bufferId(vertex), vertex), index, type);
			}
			run.commands.add(staged.indexCount(i), 1, staged.firstIndex(i), staged.baseVertex(i), staged.firstInstance(i));
		}
	}

	/** Replay only translucent draws. The original indirect ring remains pinned for all opaque layers. */
	boolean refreshTranslucent() {
		TranslucentSources sources = translucentSources;
		if (!built) return false;
		if (sources.count == 0) return true;
		Layer layer = layers[TRANSLUCENT];
		int oldBatches = layer.batches.size();
		if (oldBatches == 0) return false;
		int first = direct ? layer.batches.get(0).firstCommand : 0;
		layer.clear();
		int l = TRANSLUCENT;
		for (int i = 0; i < sources.count; i++) {
			SectionDrawState state = sources.states[i];
			if ((state.readyMask & (1 << l)) == 0) return false;
			if ((state.customIndexMask & (1 << l)) != 0) {
				addIndexed(l, sources.uniforms[i], state.vertexBuffers[l], state.indexBuffers[l], state.indexTypes[l],
					state.firstIndices[l], state.indexCounts[l], sources.bases[i], sources.instances[i]);
			} else {
				addSequential(l, sources.uniforms[i], state.vertexBuffers[l], sources.bases[i], state.indexCounts[l], sources.instances[i]);
			}
		}
		finishOrdered();
		int total = first;
		for (int i = 0; i < layer.batches.size(); i++) {
			Batch batch = layer.batches.get(i);
			batch.firstCommand = total;
			total += batch.commands.size();
		}
		if (total - first != sources.count) return false;
		lastBatches += layer.batches.size() - oldBatches;
		if (direct) {
			writeDirect(total, layer, first);
			return true;
		}
		translucentIndirect = writeIndirect(sources.count, translucentRing, layer);
		return translucentIndirect != null;
	}

	/**
	 * Forms translucent runs and lays every batch's commands out contiguously, either into
	 * the direct multi-draw arrays or into the indirect staging buffer (then uploaded).
	 * Must run before any render pass of the frame opens. {@code glSingleMdi} binds the batch
	 * block in every terrain pass.
	 */
	void finish(GpuTextureView textureView, GpuBufferSlice[] ubos, boolean direct, boolean glSingleMdi) {
		finishOrdered();

		int total = 0;
		int batchCount = 0;
		for (Layer layer : layers) {
			for (int i = 0, n = layer.batches.size(); i < n; i++) {
				Batch b = layer.batches.get(i);
				b.firstCommand = total;
				b.indirectChunks = null;
				total += b.commands.size();
			}
			batchCount += layer.batches.size();
		}

		this.direct = direct;
		this.glSingleMdi = glSingleMdi && !direct;
		if (direct) {
			writeDirect(total, null, 0);
			this.indirect = null;
		} else {
			this.indirect = writeIndirect(total, ring, null);
		}
		this.textureView = textureView;
		this.ubos = ubos;
		this.lastCommands = total;
		this.lastBatches = batchCount;
		this.built = true;
	}

	/** {@code (firstIndex * indexBytes, indexCount, baseVertex)} per command into the client-memory arrays. */
	private void writeDirect(int total, Layer only, int first) {
		ensureDirectCapacity(total);
		PointerBuffer offsets = directOffsets;
		IntBuffer counts = directCounts;
		IntBuffer bases = directBaseVertices;
		int k = first;
		for (Layer layer : layers) {
			if (only != null && only != layer) continue;
			for (int i = 0, n = layer.batches.size(); i < n; i++) {
				Batch b = layer.batches.get(i);
				IndirectCommandList c = b.commands;
				// Sequential draws always start at index 0, whatever the shared index buffer's type.
				long indexBytes = b.indexType != null ? b.indexType.bytes : 0L;
				for (int j = 0, m = c.size(); j < m; j++, k++) {
					offsets.put(k, c.firstIndex(j) * indexBytes);
					counts.put(k, c.indexCount(j));
					bases.put(k, c.baseVertex(j));
				}
			}
		}
	}

	private void ensureDirectCapacity(int commands) {
		PointerBuffer offsets = directOffsets;
		if (offsets != null && offsets.capacity() >= commands) {
			return;
		}
		int capacity = Math.max(MIN_DIRECT_COMMANDS, Integer.highestOneBit(Math.max(1, commands - 1)) << 1);
		freeDirect();
		directOffsets = MemoryUtil.memAllocPointer(capacity);
		directCounts = MemoryUtil.memAllocInt(capacity);
		directBaseVertices = MemoryUtil.memAllocInt(capacity);
	}

	private void freeDirect() {
		if (directOffsets != null) {
			MemoryUtil.memFree(directOffsets);
			directOffsets = null;
		}
		if (directCounts != null) {
			MemoryUtil.memFree(directCounts);
			directCounts = null;
		}
		if (directBaseVertices != null) {
			MemoryUtil.memFree(directBaseVertices);
			directBaseVertices = null;
		}
	}

	/**
	 * Every batch's commands straight into the ring's mapped buffer (OpenGL), or into its
	 * staging buffer followed by one upload.
	 */
	private @Nullable GpuBuffer writeIndirect(int total, IndirectBufferRing ring, Layer only) {
		int bytes = total * IndirectCommandList.BYTES_PER_COMMAND;
		if (bytes == 0) {
			return null;
		}
		if (ring.mapsDirectly()) {
			GpuBuffer buffer = ring.next(bytes);
			try (GpuBufferSlice.MappedView view = buffer.map(0L, bytes, false, true)) {
				ByteBuffer out = view.data();
				int p = 0;
				for (Layer layer : layers) {
					if (only != null && layer != only) continue;
					for (int i = 0, n = layer.batches.size(); i < n; i++) {
						p = layer.batches.get(i).commands.writeTo(out, p);
					}
				}
			}
			return buffer;
		}
		ByteBuffer staging = ring.staging(bytes);
		int p = 0;
		for (Layer layer : layers) {
			if (only != null && layer != only) continue;
			for (int i = 0, n = layer.batches.size(); i < n; i++) {
				p = layer.batches.get(i).commands.writeTo(staging, p);
			}
		}
		return ring.commit(bytes);
	}

	/**
	 * Re-arms the last built plan for a new frame with that frame's section uniforms. The
	 * direct arrays or uploaded indirect buffer are reused untouched.
	 *
	 * @return false when there is no plan to reuse (the caller must rebuild)
	 */
	boolean reuse(GpuTextureView textureView, GpuBufferSlice[] ubos) {
		if (!built || (!direct && lastCommands > 0 && (indirect == null || indirect.isClosed()))) {
			return false;
		}
		this.textureView = textureView;
		this.ubos = ubos;
		return true;
	}

	/** Whether the plan holds a complete frame that {@link #reuse} could re-arm. */
	boolean reusable() {
		return built && (translucentIndirect == null || !translucentIndirect.isClosed());
	}

	int maxIndicesRequired() {
		return maxIndicesRequired;
	}

	void bind(@Nullable ChunkSectionsToRender owner) {
		this.owner = owner;
	}

	boolean isFor(ChunkSectionsToRender candidate) {
		return owner == candidate;
	}

	/** Drops the frame and releases GPU buffers and client-memory draw arrays (dispatcher disposal). */
	void release() {
		begin();
		if (sectionUniforms.length > 256) {
			sectionUniforms = new SectionUniform[64];
		}
		for (Layer layer : layers) {
			for (int i = 0, n = layer.pool.size(); i < n; i++) {
				layer.pool.get(i).clearIndirectCache();
			}
			layer.pool.clear();
			layer.pool.trim();
			layer.poolCursor = 0;
			layer.byKey.trim(64);
			if (layer.stagedUbo.length > 256) {
				layer.stagedUbo = new int[64];
				layer.stagedVertex = new GpuBuffer[64];
				layer.stagedIndex = new GpuBuffer[64];
				layer.stagedType = new IndexType[64];
			}
		}
		Arrays.fill(cachedVertexSlices, null);
		cachedVertexSliceNext = 0;
		ring.close();
		translucentRing.close();
		freeDirect();
		direct = false;
		glSingleMdi = false;
	}

	/**
	 * Mirrors vanilla {@code ChunkSectionsToRender.renderGroup} (same render pass, default
	 * uniforms, samplers, wireframe switch and layer loop) with batched multi-draws.
	 *
	 * @return false when the plan could not run and vanilla should render instead
	 */
	public boolean render(ChunkSectionLayerGroup group, GpuSampler sampler) {
		GpuTextureView atlas = textureView;
		if (!built || atlas == null) {
			return false;
		}
		try {
			if (!renderPass(group, sampler, atlas)) {
				owner = null;
				built = false;
				return false;
			}
		} catch (Throwable t) {
			TerrainFeatures.disableMultiDraw(t);
			owner = null;
			built = false;
			return false;
		}
		return true;
	}

	private boolean renderPass(ChunkSectionLayerGroup group, GpuSampler sampler, GpuTextureView atlas) {
		RenderSystem.AutoStorageIndexBuffer sequential = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		GpuBuffer sequentialBuffer = maxIndicesRequired == 0 ? null : sequential.getBuffer(maxIndicesRequired);
		IndexType sequentialType = maxIndicesRequired == 0 ? null : sequential.type();
		ChunkSectionLayer[] groupLayers = group.layers();
		Minecraft minecraft = Minecraft.getInstance();
		boolean wireframe = SharedConstants.DEBUG_HOTKEYS && minecraft.wireframe;
		RenderTarget target = group.outputTarget();
		GpuBuffer commands = indirect;
		GpuBufferSlice[] sectionUbos = ubos;
		boolean directDraw = direct;
		int maxDrawCount = !directDraw && commands != null
			&& "Vulkan".equals(RenderSystem.getDevice().getDeviceInfo().backendName())
			? VulkanModernCapabilities.get().maxDrawIndirectCount() : Integer.MAX_VALUE;
		PointerBuffer offsets = directOffsets;
		IntBuffer counts = directCounts;
		IntBuffer bases = directBaseVertices;
		boolean bindBatch = glSingleMdi && !wireframe;

		try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
			PASS_LABELS[group.ordinal()],
			target.getColorTextureView(), Optional.empty(),
			target.getDepthTextureView(), OptionalDouble.empty())) {
			GpuTextureView lightmap = minecraft.gameRenderer.lightmap();
			GpuSampler lightmapSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
			RenderSystem.bindDefaultUniforms(pass);
			pass.bindTexture("Sampler0", atlas, sampler);
			pass.bindTexture("Sampler2", lightmap, lightmapSampler);
			VulkanMeshTerrainEngine meshEngine = wireframe ? null : VulkanMeshTerrainEngine.get();
			boolean meshDescriptorsPushed = false;
			if (bindBatch) {
				GlSingleMdiTerrain.get().bindBatchUbo();
			}

			for (ChunkSectionLayer chunkLayer : groupLayers) {
				if (meshEngine != null && meshEngine.hasLayerDraw(chunkLayer)) {
					if (!meshEngine.drawLayer(pass, chunkLayer, target, atlas, sampler, lightmap, lightmapSampler, meshDescriptorsPushed)) {
						return false;
					}
					meshDescriptorsPushed = true;
				}
				Layer layer = layers[chunkLayer.ordinal()];
				commands = chunkLayer.ordinal() == TRANSLUCENT && translucentIndirect != null ? translucentIndirect : indirect;
				if (layer.batches.isEmpty()) {
					continue;
				}
				meshDescriptorsPushed = false;
				pass.setPipeline(wireframe ? RenderPipelines.WIREFRAME : chunkLayer.pipeline());
				int boundUbo = -1;
				GpuBuffer boundVertex = null;
				GpuBuffer boundIndex = null;
				IndexType boundIndexType = null;
				for (int i = 0, n = layer.batches.size(); i < n; i++) {
					Batch b = layer.batches.get(i);
					IndirectCommandList c = b.commands;
					int count = c.size();
					if (count == 0) {
						continue;
					}
					GpuBuffer indexBuffer = b.indexBuffer != null ? b.indexBuffer : sequentialBuffer;
					IndexType indexType = b.indexBuffer != null ? b.indexType : sequentialType;
					if (indexBuffer != boundIndex || indexType != boundIndexType) {
						pass.setIndexBuffer(indexBuffer, indexType);
						boundIndex = indexBuffer;
						boundIndexType = indexType;
					}
					if (b.ubo != boundUbo) {
						pass.setUniform("ChunkSection", sectionUbos[b.ubo]);
						boundUbo = b.ubo;
					}
					if (b.vertexBuffer != boundVertex) {
						pass.setVertexBuffer(0, b.vertexSlice);
						boundVertex = b.vertexBuffer;
					}
					if (count == 1) {
						pass.drawIndexed(c.indexCount(0), 1, c.firstIndex(0), c.baseVertex(0), c.firstInstance(0));
					} else if (directDraw) {
						int first = b.firstCommand;
						offsets.position(first);
						counts.position(first);
						bases.position(first);
						pass.multiDrawIndexed(offsets, counts, bases, count);
					} else if (commands != null && maxDrawCount > 0) {
						b.drawIndirect(pass, commands, count, maxDrawCount);
					} else {
						for (int k = 0; k < count; k++) {
							pass.drawIndexed(c.indexCount(k), 1, c.firstIndex(k), c.baseVertex(k), c.firstInstance(k));
						}
					}
				}
			}
			if (bindBatch) {
				GlSingleMdiTerrain.get().markSlotSubmitted();
			}
			return true;
		}
	}
}
