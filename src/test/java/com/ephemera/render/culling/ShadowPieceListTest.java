package com.ephemera.render.culling;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.phys.shapes.Shapes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ShadowPieceListTest {
	@BeforeEach
	void setUp() {
		ShadowPiecesListPool.bindRenderThreadForTest(Thread.currentThread());
		ShadowPiecesListPool.resetForTest();
	}

	@AfterEach
	void tearDown() {
		ShadowPiecesListPool.resetForTest();
		ShadowPiecesListPool.bindRenderThreadForTest(null);
	}

	@Test
	void fastModeStoresExactPrimitivesAndMaterializesIdenticallyOnListAccess() {
		ShadowPieceList list = new ShadowPieceList();
		assertTrue(list.isFastMode());
		assertTrue(list.isEmpty());
		assertEquals(0, list.size());

		list.addFullCube(1.25f, -0.5f, 3.75f, 0.42f);
		list.addFullCube(-2.0f, 0.0f, 0.125f, 0.85f);
		assertTrue(list.isFastMode());
		assertEquals(2, list.size());
		assertEquals(2, list.fastSize());
		float[] raw = list.rawData();
		assertEquals(Float.floatToRawIntBits(1.25f), Float.floatToRawIntBits(raw[0]));
		assertEquals(Float.floatToRawIntBits(-0.5f), Float.floatToRawIntBits(raw[1]));
		assertEquals(Float.floatToRawIntBits(3.75f), Float.floatToRawIntBits(raw[2]));
		assertEquals(Float.floatToRawIntBits(0.42f), Float.floatToRawIntBits(raw[3]));
		assertEquals(Float.floatToRawIntBits(-2.0f), Float.floatToRawIntBits(raw[4]));
		assertEquals(Float.floatToRawIntBits(0.85f), Float.floatToRawIntBits(raw[7]));

		// Any standard List read materializes exact immutable ShadowPiece records.
		EntityRenderState.ShadowPiece p0 = list.get(0);
		assertFalse(list.isFastMode());
		assertEquals(2, list.size());
		assertEquals(1.25f, p0.relativeX());
		assertEquals(-0.5f, p0.relativeY());
		assertEquals(3.75f, p0.relativeZ());
		assertEquals(0.42f, p0.alpha());
		assertSame(Shapes.block(), p0.shapeBelow());

		EntityRenderState.ShadowPiece p1 = list.get(1);
		assertEquals(-2.0f, p1.relativeX());
		assertEquals(0.85f, p1.alpha());

		// Subsequent addFullCube after materialization appends to backing ArrayList cleanly.
		list.addFullCube(4.0f, 5.0f, 6.0f, 0.5f);
		assertEquals(3, list.size());
		assertEquals(4.0f, list.get(2).relativeX());

		// clear() restores fast mode cleanly.
		list.clear();
		assertTrue(list.isFastMode());
		assertTrue(list.isEmpty());
	}

	@Test
	void iteratorAndPoolRecyclePreserveFastModeAndTrimOversizedBuffers() {
		ArrayList<EntityRenderState.ShadowPiece> borrowed = ShadowPiecesListPool.borrow();
		assertInstanceOf(ShadowPieceList.class, borrowed);
		ShadowPieceList fast = (ShadowPieceList) borrowed;
		fast.ensureFastCapacity(128);
		for (int i = 0; i < 40; i++) {
			fast.addFullCube(i * 0.25f, -1.0f, -i * 0.5f, 0.25f);
		}
		assertTrue(fast.isFastMode());
		assertEquals(40, fast.size());

		// Recycle into pool while in fast mode -> retained, reset, and oversized buffer trimmed.
		assertTrue(ShadowPiecesListPool.recycle(fast));
		assertEquals(1, ShadowPiecesListPool.pooledCount());
		assertSame(fast, ShadowPiecesListPool.borrow());
		assertTrue(fast.isFastMode());
		assertEquals(0, fast.size());
		assertTrue(fast.rawData().length <= ShadowPiecesListPool.MAX_RETAINED_SIZE * ShadowPieceList.STRIDE);

		// Materializing via iterator yields exact records and still recycles back into fast mode.
		fast.addFullCube(0.5f, 0.25f, -0.75f, 0.6f);
		List<EntityRenderState.ShadowPiece> seen = new ArrayList<>();
		Iterator<EntityRenderState.ShadowPiece> it = fast.iterator();
		while (it.hasNext()) {
			seen.add(it.next());
		}
		assertFalse(fast.isFastMode());
		assertEquals(1, seen.size());
		assertEquals(0.5f, seen.get(0).relativeX());
		assertEquals(0.6f, seen.get(0).alpha());

		assertTrue(ShadowPiecesListPool.recycle(fast));
		assertSame(fast, ShadowPiecesListPool.borrow());
		assertTrue(fast.isFastMode());
		assertEquals(0, fast.size());
	}

	@Test
	void cloneHasIndependentPrimitiveStorageAndSequencedRemovalsMaterialize() {
		ShadowPieceList list = new ShadowPieceList();
		list.addFullCube(1.0f, 2.0f, 3.0f, 0.5f);
		list.addFullCube(4.0f, 5.0f, 6.0f, 0.75f);
		ShadowPieceList cloned = (ShadowPieceList) list.clone();
		assertNotSame(list.rawData(), cloned.rawData(), "Clone must not alias backing primitive array");
		list.clear();
		cloned.clear();
		list.addFullCube(9.0f, 8.0f, 7.0f, 0.25f);
		cloned.addFullCube(-1.0f, -2.0f, -3.0f, 0.9f);
		assertEquals(9.0f, list.get(0).relativeX());
		assertEquals(-1.0f, cloned.get(0).relativeX());

		ShadowPieceList seq = new ShadowPieceList();
		seq.addFullCube(10.0f, 0.0f, 0.0f, 0.4f);
		seq.addFullCube(20.0f, 0.0f, 0.0f, 0.5f);
		seq.addFullCube(30.0f, 0.0f, 0.0f, 0.6f);
		assertEquals(10.0f, seq.removeFirst().relativeX());
		assertEquals(30.0f, seq.removeLast().relativeX());
		assertEquals(1, seq.size());
		assertEquals(20.0f, seq.get(0).relativeX());
	}
}
