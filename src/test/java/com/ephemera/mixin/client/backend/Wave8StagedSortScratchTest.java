package com.ephemera.mixin.client.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ephemera.render.terrain.FastVertexSorting;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Covers the Wave 8B fused translucent sort used by {@code StagedVertexBufferSortFastMixin}:
 * centroid decoding, sort order (including ties) and SHORT/INT index output must be bit-identical
 * to vanilla's {@code decodeQuadCentroids} + {@code SortState.writeSortedIndexBuffer}, and the
 * per-thread scratch must grow and be reused without per-call allocation.
 *
 * <p>{@code VertexFormat} and {@code IndexType} are reached reflectively because MC 26.3 moved
 * both to {@code com.mojang.renderpearl}; no Mixin is applied here, so
 * {@link VertexSorting#byDistance(float, float, float)} is vanilla's own sorter.
 */
final class Wave8StagedSortScratchTest {
	private static final float OX = 3.25f;
	private static final float OY = -17.5f;
	private static final float OZ = 120.125f;

	@Test
	void decodesCentroidsBitIdenticallyForEveryDefaultFormat() throws Exception {
		Method vanillaDecode = vanillaDecode();
		Random random = new Random(0x5EED_8B01L);
		int checked = 0;
		for (Object format : defaultFormats()) {
			Object position = format.getClass().getMethod("getElement", String.class).invoke(format, "Position");
			if (position == null) {
				continue;
			}
			int vertexSize = (int) format.getClass().getMethod("getVertexSize").invoke(format);
			int positionOffset = (int) position.getClass().getMethod("offset").invoke(position);
			// Includes a vertex count that is not a multiple of 4, like vanilla's per-slice floor.
			for (int vertices : new int[] {0, 4, 8, 37, 400}) {
				int bytes = vertices * vertexSize;
				long address = MemoryUtil.nmemAlloc(Math.max(bytes, 1));
				try {
					ByteBuffer slice = MemoryUtil.memByteBuffer(address, bytes);
					for (int i = 0; i + 4 <= bytes; i += 4) {
						slice.putFloat(i, randomCoordinate(random));
					}
					int firstQuad = 3;
					int quads = vertices / 4;
					CompactVectorArray expected = new CompactVectorArray(firstQuad + quads + 2);
					vanillaDecode.invoke(null, slice, vertices, format, expected, firstQuad);

					float[] coords = new float[expected.size() * 3];
					FastVertexSorting.decodeQuadCentroids(address, vertices, vertexSize, positionOffset, coords, firstQuad);
					assertArrayEquals(rawBits(expected), rawBits(coords), "format " + format + " vertices " + vertices);
				} finally {
					MemoryUtil.nmemFree(address);
				}
			}
			checked++;
		}
		assertTrue(checked >= 5, "expected several position formats, saw " + checked);
	}

	@Test
	void sortToScratchMatchesVanillaAndFastSortIncludingTies() {
		Random random = new Random(0x5EED_8B02L);
		for (int quads : new int[] {0, 1, 2, 17, 256, 3000}) {
			float[] coords = new float[quads * 3];
			for (int i = 0; i < coords.length; i++) {
				// Snap to a coarse grid so many quads share identical distances.
				coords[i] = Math.round(random.nextFloat() * 8.0f) * 0.5f - 2.0f;
			}
			CompactVectorArray centroids = toArray(coords, quads);
			FastVertexSorting fast = new FastVertexSorting(OX, OY, OZ);
			int[] vanilla = VertexSorting.byDistance(OX, OY, OZ).sort(centroids);
			int[] viaArray = fast.sort(centroids);
			int[] scratch = fast.sortToScratch(coords, quads);
			assertTrue(scratch.length >= quads);
			assertArrayEquals(vanilla, viaArray);
			assertArrayEquals(vanilla, Arrays.copyOf(scratch, quads));
		}
	}

	@Test
	void writesShortAndIntIndicesIdenticallyToSortState() throws Exception {
		Random random = new Random(0x5EED_8B03L);
		for (String indexTypeName : new String[] {"SHORT", "INT"}) {
			for (ByteOrder order : new ByteOrder[] {ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
				// 20000 quads make 80000 vertex ids, so SHORT output also exercises the narrowing cast.
				for (int quads : new int[] {0, 1, 5, 20000}) {
					float[] coords = new float[quads * 3];
					for (int i = 0; i < coords.length; i++) {
						coords[i] = randomCoordinate(random);
					}
					int bytes = quads * 6 * ("INT".equals(indexTypeName) ? 4 : 2);
					int start = 12;
					ByteBuffer expected = ByteBuffer.allocateDirect(start + bytes + 8).order(order);
					ByteBuffer actual = ByteBuffer.allocateDirect(start + bytes + 8).order(order);
					expected.position(start);
					actual.position(start);

					FastVertexSorting fast = new FastVertexSorting(OX, OY, OZ);
					newSortState(toArray(coords, quads), indexTypeName).writeSortedIndexBuffer(expected, fast);
					FastVertexSorting.writeQuadIndices(actual, fast.sortToScratch(coords, quads), quads, "INT".equals(indexTypeName));

					assertEquals(expected.position(), actual.position());
					assertEquals(start + bytes, actual.position());
					assertEquals(expected.clear(), actual.clear(), indexTypeName + " " + order + " quads " + quads);
				}
			}
		}
	}

	@Test
	void scratchGrowsGeometricallyAndIsReused() {
		float[] small = FastVertexSorting.centroidScratch(10);
		assertTrue(small.length >= 30);
		assertSame(small, FastVertexSorting.centroidScratch(5));
		float[] grown = FastVertexSorting.centroidScratch(small.length);
		assertTrue(grown.length >= small.length * 3);
		assertSame(grown, FastVertexSorting.centroidScratch(10));

		FastVertexSorting fast = new FastVertexSorting(0.0f, 0.0f, 0.0f);
		float[] coords = new float[3 * 64];
		int[] order = fast.sortToScratch(coords, 64);
		assertSame(order, fast.sortToScratch(coords, 8));
		assertSame(order, FastVertexSorting.forCurrentThread(1.0f, 2.0f, 3.0f).sortToScratch(coords, 32));
		// All-equal keys keep ascending index order, as vanilla's stable sort does.
		int[] ascending = new int[64];
		Arrays.setAll(ascending, i -> i);
		assertArrayEquals(ascending, Arrays.copyOf(fast.sortToScratch(coords, 64), 64));

		assertThrows(IllegalArgumentException.class, () -> fast.sortToScratch(coords, 65));
		assertThrows(IllegalArgumentException.class, () -> fast.sortToScratch(coords, -1));
	}

	@Test
	void scratchIsPerThread() throws Exception {
		float[] mine = FastVertexSorting.centroidScratch(4);
		float[][] theirs = new float[1][];
		Thread worker = new Thread(() -> theirs[0] = FastVertexSorting.centroidScratch(4));
		worker.start();
		worker.join();
		assertNotNull(theirs[0]);
		assertFalse(mine == theirs[0]);
	}

	@AfterEach
	void resetGate() throws Exception {
		mixinField("ephemera$sortGate").setInt(null, -1);
	}

	@Test
	void versionNeutralHandlesResolveAndGateOpensWithoutForeignMixins() throws Throwable {
		new StagedVertexBufferSortFastMixin() {};
		for (String name : new String[] {
			"EPHEMERA$DRAW_FORMAT", "EPHEMERA$DRAW_QUAD_SORTING", "EPHEMERA$DRAW_SLICES", "EPHEMERA$DRAW_VERTEX_COUNT",
			"EPHEMERA$FORMAT_VERTEX_SIZE", "EPHEMERA$FORMAT_ELEMENT", "EPHEMERA$ELEMENT_OFFSET", "EPHEMERA$STATE_INDEX_BYTES"
		}) {
			assertNotNull(mixinField(name).get(null), name);
		}
		MethodHandle indexBytes = (MethodHandle) mixinField("EPHEMERA$STATE_INDEX_BYTES").get(null);
		assertEquals(2, (int) indexBytes.invoke(newSortState(new CompactVectorArray(0), "SHORT")));
		assertEquals(4, (int) indexBytes.invoke(newSortState(new CompactVectorArray(0), "INT")));
		// Plain (un-mixed) classes carry no foreign merged methods, so the gate opens.
		assertTrue((boolean) mixinMethod("ephemera$sortAllowed").invoke(null));
	}

	@Test
	void layoutCacheMatchesFormatsAndEvictsRoundRobin() throws Exception {
		StagedVertexBufferSortFastMixin mixin = new StagedVertexBufferSortFastMixin() {};
		Method layoutSlot = mixinMethod("ephemera$layoutSlot", Object.class);
		int[] sizes = (int[]) mixinField("ephemera$layoutVertexSizes").get(mixin);
		int[] offsets = (int[]) mixinField("ephemera$layoutPositionOffsets").get(mixin);
		Object[] cached = (Object[]) mixinField("ephemera$layoutFormats").get(mixin);
		int seen = 0;
		for (Object format : defaultFormats()) {
			Object position = format.getClass().getMethod("getElement", String.class).invoke(format, "Position");
			if (position == null) {
				continue;
			}
			int slot = (int) layoutSlot.invoke(mixin, format);
			assertTrue(slot >= 0);
			assertSame(format, cached[slot]);
			assertEquals((int) format.getClass().getMethod("getVertexSize").invoke(format), sizes[slot]);
			assertEquals((int) position.getClass().getMethod("offset").invoke(position), offsets[slot]);
			assertEquals(slot, (int) layoutSlot.invoke(mixin, format));
			seen++;
		}
		assertTrue(seen > cached.length, "eviction path not exercised");
	}

	@Test
	void deferredDecodeAndWriteMatchVanillaUpload() throws Exception {
		for (String indexTypeName : new String[] {"SHORT", "INT"}) {
			StagedVertexBufferSortFastMixin mixin = new StagedVertexBufferSortFastMixin() {};
			FastVertexSorting sorting = new FastVertexSorting(OX, OY, OZ);
			// 10 vertices without slices: vanilla sorts two all-zero centroids (zero-filled array).
			StagedVertexBuffer.Draw draw = newDraw(sorting, 10);
			Arrays.fill(FastVertexSorting.centroidScratch(2), 42.0f);

			assertTrue((boolean) mixinMethod("ephemera$decodeDeferred", StagedVertexBuffer.Draw.class).invoke(mixin, draw));
			assertEquals(2, mixinField("ephemera$deferredQuads").getInt(mixin));

			CompactVectorArray deferred = (CompactVectorArray) mixinField("EPHEMERA$DEFERRED").get(null);
			ByteBuffer actual = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
			actual.position(6);
			mixinMethod("ephemera$writeSortedFromScratch", MeshData.SortState.class, ByteBuffer.class, VertexSorting.class)
				.invoke(mixin, newSortState(deferred, indexTypeName), actual, sorting);
			assertEquals(-1, mixinField("ephemera$deferredQuads").getInt(mixin));
			assertEquals(null, mixinField("ephemera$deferredCoords").get(mixin));

			Method vanillaDecode = StagedVertexBuffer.class.getDeclaredMethod("decodeSortingPoints", StagedVertexBuffer.Draw.class);
			vanillaDecode.setAccessible(true);
			ByteBuffer expected = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
			expected.position(6);
			newSortState((CompactVectorArray) vanillaDecode.invoke(null, draw), indexTypeName).writeSortedIndexBuffer(expected, sorting);

			assertEquals(expected.position(), actual.position());
			assertEquals(expected.clear(), actual.clear(), indexTypeName);
		}
	}

	@Test
	void nonDeferredStatesAndUnsupportedDrawsKeepVanilla() throws Exception {
		StagedVertexBufferSortFastMixin mixin = new StagedVertexBufferSortFastMixin() {};
		Method decodeDeferred = mixinMethod("ephemera$decodeDeferred", StagedVertexBuffer.Draw.class);
		assertFalse((boolean) decodeDeferred.invoke(mixin, newDraw(VertexSorting.byDistance(OX, OY, OZ), 8)));
		assertFalse((boolean) decodeDeferred.invoke(mixin, newDraw(VertexSorting.ORTHOGRAPHIC_Z, 8)));

		// Without Mixin, Result lacks ByteBufferBuilderResultAccess: the fast path must decline.
		try (ByteBufferBuilder builder = new ByteBufferBuilder(256)) {
			Object format = DefaultVertexFormat.class.getField("POSITION_COLOR").get(null);
			int vertexSize = (int) format.getClass().getMethod("getVertexSize").invoke(format);
			builder.reserve(vertexSize * 4);
			StagedVertexBuffer.Draw draw = newDraw(new FastVertexSorting(OX, OY, OZ), 4);
			drawSlices(draw).add(builder.build());
			assertFalse((boolean) decodeDeferred.invoke(mixin, draw));
		}

		float[] coords = {1.0f, 2.0f, 3.0f, -4.0f, 5.0f, 6.0f, 0.0f, 0.0f, 0.0f};
		FastVertexSorting sorting = new FastVertexSorting(OX, OY, OZ);
		ByteBuffer expected = ByteBuffer.allocate(64);
		ByteBuffer actual = ByteBuffer.allocate(64);
		newSortState(toArray(coords, 3), "SHORT").writeSortedIndexBuffer(expected, sorting);
		mixinMethod("ephemera$writeSortedFromScratch", MeshData.SortState.class, ByteBuffer.class, VertexSorting.class)
			.invoke(mixin, newSortState(toArray(coords, 3), "SHORT"), actual, sorting);
		assertEquals(expected.position(), actual.position());
		assertEquals(expected.clear(), actual.clear());
	}

	private static StagedVertexBuffer.Draw newDraw(VertexSorting sorting, int vertexCount) throws Exception {
		Constructor<?> ctor = StagedVertexBuffer.Draw.class.getDeclaredConstructors()[0];
		ctor.setAccessible(true);
		Object format = DefaultVertexFormat.class.getField("POSITION_COLOR").get(null);
		Object quads = null;
		for (Object constant : ctor.getParameterTypes()[1].getEnumConstants()) {
			if (((Enum<?>) constant).name().equals("QUADS")) {
				quads = constant;
			}
		}
		StagedVertexBuffer.Draw draw = (StagedVertexBuffer.Draw) ctor.newInstance(format, quads, sorting);
		Field count = StagedVertexBuffer.Draw.class.getDeclaredField("vertexCount");
		count.setAccessible(true);
		count.setInt(draw, vertexCount);
		return draw;
	}

	@SuppressWarnings("unchecked")
	private static List<ByteBufferBuilder.Result> drawSlices(StagedVertexBuffer.Draw draw) throws Exception {
		Field slices = StagedVertexBuffer.Draw.class.getDeclaredField("vertexBufferSlices");
		slices.setAccessible(true);
		return (List<ByteBufferBuilder.Result>) slices.get(draw);
	}

	private static Field mixinField(String name) throws Exception {
		Field f = StagedVertexBufferSortFastMixin.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private static Method mixinMethod(String name, Class<?>... types) throws Exception {
		Method m = StagedVertexBufferSortFastMixin.class.getDeclaredMethod(name, types);
		m.setAccessible(true);
		return m;
	}

	private static float randomCoordinate(Random random) {
		return switch (random.nextInt(8)) {
			case 0 -> -0.0f;
			case 1 -> 0.0f;
			case 2 -> random.nextInt(64) - 32.0f;
			default -> (random.nextFloat() - 0.5f) * 4096.0f;
		};
	}

	private static CompactVectorArray toArray(float[] coords, int quads) {
		CompactVectorArray array = new CompactVectorArray(quads);
		for (int i = 0; i < quads; i++) {
			array.set(i, coords[i * 3], coords[i * 3 + 1], coords[i * 3 + 2]);
		}
		return array;
	}

	private static int[] rawBits(CompactVectorArray array) {
		org.joml.Vector3f v = new org.joml.Vector3f();
		int[] bits = new int[array.size() * 3];
		for (int i = 0; i < array.size(); i++) {
			array.get(i, v);
			bits[i * 3] = Float.floatToIntBits(v.x);
			bits[i * 3 + 1] = Float.floatToIntBits(v.y);
			bits[i * 3 + 2] = Float.floatToIntBits(v.z);
		}
		return bits;
	}

	private static int[] rawBits(float[] coords) {
		int[] bits = new int[coords.length];
		for (int i = 0; i < coords.length; i++) {
			bits[i] = Float.floatToIntBits(coords[i]);
		}
		return bits;
	}

	private static List<Object> defaultFormats() throws IllegalAccessException {
		List<Object> formats = new ArrayList<>();
		for (Field field : DefaultVertexFormat.class.getFields()) {
			if (Modifier.isStatic(field.getModifiers()) && field.getType().getSimpleName().equals("VertexFormat")) {
				formats.add(field.get(null));
			}
		}
		return formats;
	}

	private static Method vanillaDecode() {
		for (Method method : MeshData.class.getMethods()) {
			if (method.getName().equals("decodeQuadCentroids") && method.getParameterCount() == 5) {
				return method;
			}
		}
		throw new AssertionError("MeshData.decodeQuadCentroids(ByteBuffer, int, VertexFormat, CompactVectorArray, int) missing");
	}

	private static MeshData.SortState newSortState(CompactVectorArray centroids, String indexTypeName) throws Exception {
		Constructor<?> ctor = MeshData.SortState.class.getConstructors()[0];
		Class<?> indexType = ctor.getParameterTypes()[1];
		for (Object constant : indexType.getEnumConstants()) {
			if (((Enum<?>) constant).name().equals(indexTypeName)) {
				return (MeshData.SortState) ctor.newInstance(centroids, constant);
			}
		}
		throw new AssertionError(indexType + " has no " + indexTypeName);
	}
}
