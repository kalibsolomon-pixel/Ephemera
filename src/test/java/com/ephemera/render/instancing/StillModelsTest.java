package com.ephemera.render.instancing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.client.renderer.blockentity.state.BannerRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.blockentity.state.DecoratedPotRenderState;
import net.minecraft.client.renderer.blockentity.state.SignRenderState;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

class StillModelsTest {
	private static long pair(float low, float high) {
		return Float.floatToRawIntBits(low) & 0xFFFFFFFFL | (long) Float.floatToRawIntBits(high) << 32;
	}

	@Test
	void copyMovesOnlyTheTranslationOfDrawnParts() {
		long[] data = new long[4 + 16];
		for (int i = 0; i < 4; i++) data[i] = 0x1111111111111111L * (i + 1);
		for (int row = 0; row < 3; row++) {
			data[4 + row * 2] = pair(row + 0.1f, row + 0.2f);
			data[5 + row * 2] = pair(row + 0.3f, 10f * (row + 1));
		}
		data[10] = 42L;
		data[11] = 7L | 1L << 32;
		long out = MemoryUtil.nmemAlloc(data.length * 8L);
		try {
			StillModels.copy(data, out, 1f, -2f, 0.5f);
			for (int i = 0; i < 4; i++) assertEquals(data[i], MemoryUtil.memGetLong(out + i * 8L));
			assertEquals(pair(0.3f, 11f), MemoryUtil.memGetLong(out + 40));
			assertEquals(pair(1.3f, 18f), MemoryUtil.memGetLong(out + 56));
			assertEquals(pair(2.3f, 30.5f), MemoryUtil.memGetLong(out + 72));
			assertEquals(data[4], MemoryUtil.memGetLong(out + 32));
			assertEquals(data[10], MemoryUtil.memGetLong(out + 80));
			assertEquals(data[11], MemoryUtil.memGetLong(out + 88));
			// The second part is hidden and stays all zero.
			for (int i = 12; i < 20; i++) assertEquals(0L, MemoryUtil.memGetLong(out + i * 8L));
		} finally {
			MemoryUtil.nmemFree(out);
		}
	}

	@Test
	void aLidThatMayJustHaveStartedIsNotStill() {
		ChestRenderState chest = new ChestRenderState();
		assertTrue(StillModels.standsStill(chest, 0.5f));
		assertFalse(StillModels.standsStill(chest, 0f));
		chest.open = 0.05f;
		assertFalse(StillModels.standsStill(chest, 0.5f));
	}

	@Test
	void aPotIsStillOnceItsWobbleIsOver() {
		DecoratedPotRenderState pot = new DecoratedPotRenderState();
		assertTrue(StillModels.standsStill(pot, 0.5f));
		pot.wobbleProgress = 0.4f;
		assertFalse(StillModels.standsStill(pot, 0.5f));
		pot.wobbleProgress = 1.1f;
		assertTrue(StillModels.standsStill(pot, 0.5f));
	}

	@Test
	void anythingThatShowsMakesAStateDifferent() {
		SignRenderState a = new SignRenderState(), b = new SignRenderState();
		assertTrue(StillModels.same(a, b));
		b.drawOutline = true;
		assertFalse(StillModels.same(a, b));
		b.drawOutline = false;
		b.lightCoords = a.lightCoords + 1;
		assertFalse(StillModels.same(a, b));
		assertFalse(StillModels.same(a, new BannerRenderState()));
		assertFalse(StillModels.same(null, a));
	}

	@Test
	void withoutTheRenderStateHookEverythingTakesTheOrdinaryWay() {
		StillModels.Frame frame = StillModels.frame(new Object());
		assertFalse(frame.takes(null));
		assertFalse(frame.keep(null, new SignRenderState(), null, null));
	}
}
