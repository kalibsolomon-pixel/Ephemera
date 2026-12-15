package com.ephemera.render.culling;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedList;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import org.junit.jupiter.api.Test;

final class ShadowPiecesListPoolTest {
	@Test
	void borrowsRecyclesClearsAndDropsOversized() throws Exception {
		ShadowPiecesListPool.bindRenderThreadForTest(Thread.currentThread());
		ShadowPiecesListPool.resetForTest();
		try {
			ArrayList<EntityRenderState.ShadowPiece> list = ShadowPiecesListPool.borrow();
			list.add(null);
			assertTrue(ShadowPiecesListPool.recycle(list));
			assertTrue(list.isEmpty());
			assertEquals(1, ShadowPiecesListPool.pooledCount());

			ArrayList<EntityRenderState.ShadowPiece> reused = ShadowPiecesListPool.borrow();
			assertSame(list, reused);
			assertEquals(0, ShadowPiecesListPool.pooledCount());

			// Oversized list (>64) is cleared but not parked.
			ArrayList<EntityRenderState.ShadowPiece> huge = new ArrayList<>();
			for (int i = 0; i < 65; i++) {
				huge.add(null);
			}
			assertFalse(ShadowPiecesListPool.recycle(huge));
			assertTrue(huge.isEmpty());
			assertEquals(0, ShadowPiecesListPool.pooledCount());

			// Non-ArrayList rejected.
			assertFalse(ShadowPiecesListPool.recycle(new LinkedList<>()));

			// Off-thread calls fall back cleanly without touching pool.
			assertTrue(ShadowPiecesListPool.recycle(reused));
			Thread other = new Thread(() -> {
				assertNotSame(reused, ShadowPiecesListPool.borrow());
				assertFalse(ShadowPiecesListPool.recycle(new ArrayList<>()));
			});
			other.start();
			other.join();
			assertEquals(1, ShadowPiecesListPool.pooledCount());

			ShadowPiecesListPool.clear();
			assertEquals(0, ShadowPiecesListPool.pooledCount());

			// High-density crowd capacity: pools up to MAX_POOLED (2048) without dropping,
			// then clears and drops overflow past the cap.
			assertEquals(2048, ShadowPiecesListPool.MAX_POOLED);
			for (int i = 0; i < ShadowPiecesListPool.MAX_POOLED; i++) {
				assertTrue(ShadowPiecesListPool.recycle(new ArrayList<>()));
			}
			assertEquals(ShadowPiecesListPool.MAX_POOLED, ShadowPiecesListPool.pooledCount());
			ArrayList<EntityRenderState.ShadowPiece> overflow = new ArrayList<>();
			overflow.add(null);
			assertFalse(ShadowPiecesListPool.recycle(overflow));
			assertTrue(overflow.isEmpty());
			assertEquals(ShadowPiecesListPool.MAX_POOLED, ShadowPiecesListPool.pooledCount());
			ShadowPiecesListPool.clear();
			assertEquals(0, ShadowPiecesListPool.pooledCount());
			assertEquals(0, ShadowPiecesListPool.stagedCount());

			// Staging defers release until releaseStaged() (after submitFeatures -> prepareFrame).
			final class FakeReleasableState extends EntityRenderState implements ShadowPiecesListPool.Releasable {
				boolean pooled = true;
				final ArrayList<EntityRenderState.ShadowPiece> owned = ShadowPiecesListPool.borrow();
				@Override
				public void ephemera$releaseShadowPieces() {
					if (pooled) {
						pooled = false;
						ShadowPiecesListPool.recycle(owned);
					}
				}
			}
			FakeReleasableState s1 = new FakeReleasableState();
			FakeReleasableState s2 = new FakeReleasableState();
			java.util.List<EntityRenderState> frameStates = java.util.List.of(s1, s2);
			ShadowPiecesListPool.stageForRelease(frameStates);
			// Double-staging the same states must be idempotent (no duplicate pool entries).
			ShadowPiecesListPool.stageForRelease(frameStates);
			assertEquals(4, ShadowPiecesListPool.stagedCount());
			assertEquals(0, ShadowPiecesListPool.pooledCount());
			ShadowPiecesListPool.releaseStaged();
			assertEquals(0, ShadowPiecesListPool.stagedCount());
			assertEquals(2, ShadowPiecesListPool.pooledCount());
			assertSame(s2.owned, ShadowPiecesListPool.borrow());
			assertSame(s1.owned, ShadowPiecesListPool.borrow());
			assertEquals(0, ShadowPiecesListPool.pooledCount());
		} finally {
			ShadowPiecesListPool.resetForTest();
			ShadowPiecesListPool.bindRenderThreadForTest(null);
		}
	}
}
