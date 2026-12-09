package com.ephemera.mixin.client.backend;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.backend.ByteBufferBuilderResultAccess;
import com.ephemera.render.terrain.FastVertexSorting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Fuses the translucent re-sort in {@link StagedVertexBuffer#uploadDrawsToBuffers} so it no
 * longer allocates a {@link CompactVectorArray} ({@code float[3n]}) and a sorted {@code int[n]}
 * per sorted draw (JFR: ~276 MB + ~56 MB per 10 s on the render thread).
 *
 * <p>In MC 26.2 and 26.3 the method builds {@code new SortState(decodeSortingPoints(draw),
 * draw.indexType())}, positions the mapped staging buffer, and calls
 * {@code writeSortedIndexBuffer(mappedData, draw.quadSorting)}; the centroids never escape. When
 * the draw sorts with {@link FastVertexSorting} on the render thread, the decode redirect fills
 * a thread-local centroid array bit-identically to {@code MeshData.decodeQuadCentroids} and
 * returns a marker; the write redirect then radix-sorts into thread-local scratch and emits the
 * same index bytes and buffer position as {@code SortState}. Any other sorter, thread, slice
 * type, vertex layout or foreign mixin keeps the vanilla calls.
 *
 * <p>Draw fields and the vertex format are read through handles typed as {@code Object} because
 * 26.3 moved {@code VertexFormat} and {@code IndexType} to {@code com.mojang.renderpearl}.
 */
@Mixin(StagedVertexBuffer.class)
abstract class StagedVertexBufferSortFastMixin {
	@Unique private static final CompactVectorArray EPHEMERA$DEFERRED = new CompactVectorArray(0);
	@Unique private static final int EPHEMERA$LAYOUT_SLOTS = 4;
	@Unique private static final MethodHandle EPHEMERA$DRAW_FORMAT = ephemera$drawGetter("format");
	@Unique private static final MethodHandle EPHEMERA$DRAW_QUAD_SORTING = ephemera$drawGetter("quadSorting");
	@Unique private static final MethodHandle EPHEMERA$DRAW_SLICES = ephemera$drawGetter("vertexBufferSlices");
	@Unique private static final MethodHandle EPHEMERA$DRAW_VERTEX_COUNT = ephemera$drawGetter("vertexCount");
	@Unique private static final MethodHandle EPHEMERA$FORMAT_VERTEX_SIZE = ephemera$formatHandle(false);
	@Unique private static final MethodHandle EPHEMERA$FORMAT_ELEMENT = ephemera$formatHandle(true);
	@Unique private static final MethodHandle EPHEMERA$ELEMENT_OFFSET = ephemera$elementOffsetHandle();
	@Unique private static final MethodHandle EPHEMERA$STATE_INDEX_BYTES = ephemera$indexBytesHandle();
	@Unique private static int ephemera$sortGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins or missing members

	@Unique private final Object[] ephemera$layoutFormats = new Object[EPHEMERA$LAYOUT_SLOTS];
	@Unique private final int[] ephemera$layoutVertexSizes = new int[EPHEMERA$LAYOUT_SLOTS];
	@Unique private final int[] ephemera$layoutPositionOffsets = new int[EPHEMERA$LAYOUT_SLOTS];
	@Unique private int ephemera$layoutEvictCursor;
	@Unique private float[] ephemera$deferredCoords;
	@Unique private int ephemera$deferredQuads = -1;

	@Shadow
	private static CompactVectorArray decodeSortingPoints(StagedVertexBuffer.Draw draw) {
		throw new AssertionError();
	}

	@Unique
	private static boolean ephemera$sortAllowed() {
		int gate = ephemera$sortGate;
		if (gate < 0) {
			gate = EPHEMERA$DRAW_FORMAT != null && EPHEMERA$DRAW_QUAD_SORTING != null
				&& EPHEMERA$DRAW_SLICES != null && EPHEMERA$DRAW_VERTEX_COUNT != null
				&& EPHEMERA$FORMAT_VERTEX_SIZE != null && EPHEMERA$FORMAT_ELEMENT != null
				&& EPHEMERA$ELEMENT_OFFSET != null && EPHEMERA$STATE_INDEX_BYTES != null
				&& !ClientMixinIntrospection.hasForeignMixins(StagedVertexBuffer.class)
				&& !ClientMixinIntrospection.hasForeignMixins(StagedVertexBuffer.Draw.class)
				&& !ClientMixinIntrospection.hasForeignMixins(MeshData.class)
				&& !ClientMixinIntrospection.hasForeignMixins(MeshData.SortState.class)
				&& !ClientMixinIntrospection.hasForeignMixins(CompactVectorArray.class)
				&& !ClientMixinIntrospection.hasForeignMixins(ByteBufferBuilder.class)
				&& !ClientMixinIntrospection.hasForeignMixins(ByteBufferBuilder.Result.class) ? 1 : 0;
			ephemera$sortGate = gate;
		}
		return gate == 1;
	}

	@Redirect(
		method = "uploadDrawsToBuffers",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;decodeSortingPoints(Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;)Lcom/mojang/blaze3d/vertex/CompactVectorArray;"
		),
		require = 1
	)
	private CompactVectorArray ephemera$decodeIntoScratch(StagedVertexBuffer.Draw draw) {
		ephemera$deferredCoords = null;
		ephemera$deferredQuads = -1;
		if (RenderSystem.isOnRenderThread() && ephemera$sortAllowed() && ephemera$decodeDeferred(draw)) {
			return EPHEMERA$DEFERRED;
		}
		return decodeSortingPoints(draw);
	}

	@Redirect(
		method = "uploadDrawsToBuffers",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/blaze3d/vertex/MeshData$SortState;writeSortedIndexBuffer(Ljava/nio/ByteBuffer;Lcom/mojang/blaze3d/vertex/VertexSorting;)V"
		),
		require = 1
	)
	private void ephemera$writeSortedFromScratch(MeshData.SortState state, ByteBuffer mappedData, VertexSorting sorting) {
		if (state.centroids() != EPHEMERA$DEFERRED) {
			state.writeSortedIndexBuffer(mappedData, sorting);
			return;
		}
		float[] coords = ephemera$deferredCoords;
		int quads = ephemera$deferredQuads;
		ephemera$deferredCoords = null;
		ephemera$deferredQuads = -1;
		if (coords == null || quads < 0) {
			throw new IllegalStateException("Deferred sort centroids missing");
		}
		int indexBytes;
		try {
			indexBytes = (int) EPHEMERA$STATE_INDEX_BYTES.invokeExact(state);
		} catch (Throwable t) {
			throw ephemera$rethrow(t);
		}
		boolean intIndices = switch (indexBytes) {
			case 2 -> false;
			case 4 -> true;
			default -> throw new MatchException(null, null);
		};
		if (sorting instanceof FastVertexSorting fast) {
			FastVertexSorting.writeQuadIndices(mappedData, fast.sortToScratch(coords, quads), quads, intIndices);
		} else {
			// Unreachable while the decode checks the same field, kept exact for safety.
			CompactVectorArray centroids = new CompactVectorArray(quads);
			for (int i = 0, c = 0; i < quads; i++, c += 3) {
				centroids.set(i, coords[c], coords[c + 1], coords[c + 2]);
			}
			int[] order = sorting.sort(centroids);
			FastVertexSorting.writeQuadIndices(mappedData, order, order.length, intIndices);
		}
	}

	/**
	 * Decodes the draw's quad centroids into this thread's scratch exactly as vanilla's
	 * {@code decodeSortingPoints} fills its {@code CompactVectorArray}, or returns {@code false}
	 * (before touching any vertex memory) whenever vanilla's own path must run.
	 */
	@Unique
	@SuppressWarnings("unchecked")
	private boolean ephemera$decodeDeferred(StagedVertexBuffer.Draw draw) {
		Object format;
		int vertexCount;
		List<ByteBufferBuilder.Result> slices;
		try {
			if (!((VertexSorting) EPHEMERA$DRAW_QUAD_SORTING.invokeExact(draw) instanceof FastVertexSorting)) {
				return false;
			}
			format = (Object) EPHEMERA$DRAW_FORMAT.invokeExact(draw);
			vertexCount = (int) EPHEMERA$DRAW_VERTEX_COUNT.invokeExact(draw);
			slices = (List<ByteBufferBuilder.Result>) (List<?>) EPHEMERA$DRAW_SLICES.invokeExact(draw);
		} catch (Throwable t) {
			throw ephemera$rethrow(t);
		}
		int slot = ephemera$layoutSlot(format);
		if (slot < 0 || vertexCount < 0) {
			return false;
		}
		int vertexSize = ephemera$layoutVertexSizes[slot];
		int positionOffset = ephemera$layoutPositionOffsets[slot];
		int quadCount = vertexCount / 4;
		int sliceCount = slices.size();
		int decodedQuads = 0;
		for (int i = 0; i < sliceCount; i++) {
			ByteBufferBuilder.Result slice = slices.get(i);
			if (slice == null || slice.getClass() != ByteBufferBuilder.Result.class
					|| !(slice instanceof ByteBufferBuilderResultAccess) || slice.size() < 0) {
				return false;
			}
			decodedQuads += slice.size() / vertexSize / 4;
			if (decodedQuads > quadCount) {
				return false; // vanilla overruns its CompactVectorArray and throws
			}
		}
		float[] coords = FastVertexSorting.centroidScratch(quadCount);
		int firstQuad = 0;
		for (int i = 0; i < sliceCount; i++) {
			ByteBufferBuilder.Result slice = slices.get(i);
			long address = ((ByteBufferBuilderResultAccess) slice).ephemera$validatedAddress();
			int vertices = slice.size() / vertexSize;
			FastVertexSorting.decodeQuadCentroids(address, vertices, vertexSize, positionOffset, coords, firstQuad);
			firstQuad += vertices / 4;
		}
		// A fresh CompactVectorArray leaves centroids no slice covered at zero.
		Arrays.fill(coords, firstQuad * 3, quadCount * 3, 0.0f);
		ephemera$deferredCoords = coords;
		ephemera$deferredQuads = quadCount;
		return true;
	}

	/**
	 * Returns the cache slot holding {@code format}'s vertex size and position offset, or -1 when
	 * the format has no position element or its three position floats do not fit in one vertex
	 * (vanilla then throws or reads out of bounds itself). Formats are immutable, so the identity
	 * cache never goes stale.
	 */
	@Unique
	private int ephemera$layoutSlot(Object format) {
		Object[] formats = ephemera$layoutFormats;
		for (int i = 0; i < formats.length; i++) {
			if (formats[i] == format) {
				return ephemera$layoutPositionOffsets[i] < 0 ? -1 : i;
			}
		}
		int vertexSize;
		int positionOffset;
		try {
			vertexSize = (int) EPHEMERA$FORMAT_VERTEX_SIZE.invokeExact(format);
			Object position = (Object) EPHEMERA$FORMAT_ELEMENT.invokeExact(format, "Position");
			positionOffset = position == null ? -1 : (int) EPHEMERA$ELEMENT_OFFSET.invokeExact(position);
		} catch (Throwable t) {
			throw ephemera$rethrow(t);
		}
		if (vertexSize <= 0 || positionOffset < 0 || positionOffset > vertexSize - 12) {
			positionOffset = -1;
		}
		int slot = -1;
		for (int i = 0; i < formats.length; i++) {
			if (formats[i] == null) {
				slot = i;
				break;
			}
		}
		if (slot < 0) {
			slot = ephemera$layoutEvictCursor;
			ephemera$layoutEvictCursor = (slot + 1) % formats.length;
		}
		formats[slot] = format;
		ephemera$layoutVertexSizes[slot] = vertexSize;
		ephemera$layoutPositionOffsets[slot] = positionOffset;
		return positionOffset < 0 ? -1 : slot;
	}

	/**
	 * Getter for a private {@code Draw} field, exposing a version-moved field type as
	 * {@code Object}; {@code null} (keeping vanilla) if the field is missing.
	 */
	@Unique
	private static MethodHandle ephemera$drawGetter(String name) {
		try {
			Class<?> draw = StagedVertexBuffer.Draw.class;
			Class<?> type = draw.getDeclaredField(name).getType();
			Class<?> exposed = type.isPrimitive() || type == List.class || type == VertexSorting.class ? type : Object.class;
			return MethodHandles.privateLookupIn(draw, MethodHandles.lookup())
				.findGetter(draw, name, type)
				.asType(MethodType.methodType(exposed, draw));
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			return null;
		}
	}

	/** {@code VertexFormat.getElement(String)} as (Object, String)Object, or {@code getVertexSize()} as (Object)int. */
	@Unique
	private static MethodHandle ephemera$formatHandle(boolean element) {
		try {
			Class<?> formatType = StagedVertexBuffer.Draw.class.getDeclaredField("format").getType();
			if (element) {
				return MethodHandles.publicLookup().unreflect(formatType.getMethod("getElement", String.class))
					.asType(MethodType.methodType(Object.class, Object.class, String.class));
			}
			return MethodHandles.publicLookup().findVirtual(formatType, "getVertexSize", MethodType.methodType(int.class))
				.asType(MethodType.methodType(int.class, Object.class));
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			return null;
		}
	}

	/** {@code VertexFormatElement.offset()} as (Object)int. */
	@Unique
	private static MethodHandle ephemera$elementOffsetHandle() {
		try {
			Class<?> formatType = StagedVertexBuffer.Draw.class.getDeclaredField("format").getType();
			Class<?> elementType = formatType.getMethod("getElement", String.class).getReturnType();
			return MethodHandles.publicLookup().findVirtual(elementType, "offset", MethodType.methodType(int.class))
				.asType(MethodType.methodType(int.class, Object.class));
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			return null;
		}
	}

	/** {@code state.indexType().bytes} as (SortState)int. */
	@Unique
	private static MethodHandle ephemera$indexBytesHandle() {
		try {
			Method accessor = MeshData.SortState.class.getMethod("indexType");
			MethodHandles.Lookup lookup = MethodHandles.publicLookup();
			return MethodHandles.filterReturnValue(
				lookup.unreflect(accessor),
				lookup.findGetter(accessor.getReturnType(), "bytes", int.class));
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			return null;
		}
	}

	@Unique
	private static RuntimeException ephemera$rethrow(Throwable t) {
		if (t instanceof RuntimeException e) {
			throw e;
		}
		if (t instanceof Error e) {
			throw e;
		}
		return new IllegalStateException(t);
	}
}
