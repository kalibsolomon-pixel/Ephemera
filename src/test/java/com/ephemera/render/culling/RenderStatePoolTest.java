package com.ephemera.render.culling;

import java.util.List;
import net.minecraft.client.renderer.blockentity.state.BedRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.entity.state.ChickenRenderState;
import net.minecraft.client.renderer.entity.state.CowRenderState;
import net.minecraft.client.renderer.entity.state.CreeperRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.entity.state.PigRenderState;
import net.minecraft.client.renderer.entity.state.SheepRenderState;
import net.minecraft.client.renderer.entity.state.SquidRenderState;
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.DyeColor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RenderStatePoolTest {
	@AfterEach
	void tearDown() {
		RenderStatePool.resetForTest();
	}

	@Test
	void everyAllowlistedVanillaRenderStatePassesStrictFieldAudit() {
		for (Class<?> cls : List.of(
			PigRenderState.class,
			SquidRenderState.class,
			CowRenderState.class,
			SheepRenderState.class,
			ChickenRenderState.class,
			CreeperRenderState.class,
			LivingEntityRenderState.class,
			TextDisplayEntityRenderState.class,
			ChestRenderState.class,
			BedRenderState.class
		)) {
			assertTrue(RenderStatePool.verifyHierarchyFields(cls),
				"Unexpected or unreset field in " + cls.getName());
		}
	}

	@Test
	void rejectsUnknownSubclassesWithExtraFields() {
		class ModdedPigState extends PigRenderState {
			@SuppressWarnings("unused")
			int customModField;
		}
		assertEquals(-1, RenderStatePool.entitySlotForClass(ModdedPigState.class));
		assertFalse(RenderStatePool.verifyHierarchyFields(ModdedPigState.class));
	}

	@Test
	void resetEntityStateRestoresExactConstructorDefaults() {
		PigRenderState pig = new PigRenderState();
		pig.x = 123.5;
		pig.y = 64.25;
		pig.z = -99.0;
		pig.isInvisible = true;
		pig.outlineColor = 0xFF00FF;
		pig.lightCoords = 0;
		pig.scale = 2.5f;
		pig.ageScale = 0.5f;
		pig.isBaby = true;
		pig.pose = Pose.SLEEPING;
		pig.bedOrientation = Direction.EAST;
		pig.saddle = null;

		RenderStatePool.resetEntityState(RenderStatePool.SLOT_PIG, pig);

		assertEquals(0.0, pig.x);
		assertEquals(0.0, pig.y);
		assertEquals(0.0, pig.z);
		assertFalse(pig.isInvisible);
		assertEquals(0, pig.outlineColor);
		assertEquals(15728880, pig.lightCoords);
		assertEquals(1.0f, pig.scale);
		assertEquals(1.0f, pig.ageScale);
		assertFalse(pig.isBaby);
		assertEquals(Pose.STANDING, pig.pose);
		assertNull(pig.bedOrientation);
		assertNull(pig.variant);

		SheepRenderState sheep = new SheepRenderState();
		sheep.woolColor = DyeColor.RED;
		sheep.isSheared = true;
		sheep.isJebSheep = true;
		sheep.headEatPositionScale = 0.75f;
		RenderStatePool.resetEntityState(RenderStatePool.SLOT_SHEEP, sheep);
		assertEquals(DyeColor.WHITE, sheep.woolColor);
		assertFalse(sheep.isSheared);
		assertFalse(sheep.isJebSheep);
		assertEquals(0.0f, sheep.headEatPositionScale);
	}

	@Test
	void alternatingTextAndEmptyFramesResetEveryDisplayFieldInPlace() throws Exception {
		var renderer = Class.forName("net.minecraft.client.renderer.entity.DisplayRenderer$TextDisplayRenderer", false,
			getClass().getClassLoader());
		assertEquals(RenderStatePool.SLOT_TEXT_DISPLAY,
			RenderStatePool.resolveEntityPoolSlot(renderer, TextDisplayEntityRenderState.class));
		var state = new TextDisplayEntityRenderState();
		var shadows = state.shadowPieces;
		for (int frame = 0; frame < 4; frame++) {
			if (frame % 2 == 0) {
				state.textRenderState = new Display.TextDisplay.TextRenderState(null, 32, null, null, (byte) 0);
				state.cachedInfo = new Display.TextDisplay.CachedInfo(List.of(), 32);
				state.renderState = new Display.RenderState(null, null, 5, null, null, 7);
				assertTrue(state.hasSubState());
			}
			state.interpolationProgress = 0.5f;
			state.entityXRot = state.cameraXRot = 13;
			state.entityYRot = state.cameraYRot = -9;
			state.lightCoords = 0;
			state.x = 5;
			shadows.add(null);
			RenderStatePool.resetEntityState(RenderStatePool.SLOT_TEXT_DISPLAY, state);
			assertSame(shadows, state.shadowPieces);
			assertTrue(shadows.isEmpty());
			assertFalse(state.hasSubState());
			assertNull(state.textRenderState);
			assertNull(state.cachedInfo);
			assertNull(state.renderState);
			assertEquals(0, state.interpolationProgress);
			assertEquals(0, state.entityXRot);
			assertEquals(0, state.entityYRot);
			assertEquals(0, state.cameraXRot);
			assertEquals(0, state.cameraYRot);
			assertEquals(0, state.x);
			assertEquals(15728880, state.lightCoords);
		}
	}

	@Test
	void foreignDisplaysCannotEnterThePoolAndFabricDataIsCleared() {
		class Foreign extends TextDisplayEntityRenderState {
			boolean extra = true;
			@Override public void clearExtraData() { extra = false; }
		}
		assertEquals(-1, RenderStatePool.entitySlotForClass(Foreign.class));
		assertFalse(RenderStatePool.verifyHierarchyFields(Foreign.class));
		Foreign state = new Foreign();
		RenderStatePool.resetEntityState(RenderStatePool.SLOT_TEXT_DISPLAY, state);
		assertFalse(state.extra);
	}

	@Test
	void mixedStagedStatesUseIndependentBucketsAndReloadDropsBoth() throws Exception {
		// Unmixed unit tests lack the ownership interface. Seed the post-claim queue directly.
		RenderStatePool.bindRenderThreadForTest(Thread.currentThread());
		try {
			var states = RenderStatePool.class.getDeclaredField("STAGED_ENTITIES");
			var slots = RenderStatePool.class.getDeclaredField("STAGED_ENTITY_SLOTS");
			var count = RenderStatePool.class.getDeclaredField("stagedEntityCount");
			states.setAccessible(true);
			slots.setAccessible(true);
			count.setAccessible(true);
			var display = new TextDisplayEntityRenderState();
			var pig = new PigRenderState();
			((Object[]) states.get(null))[0] = display;
			((Object[]) states.get(null))[1] = pig;
			((byte[]) slots.get(null))[0] = RenderStatePool.SLOT_TEXT_DISPLAY;
			((byte[]) slots.get(null))[1] = RenderStatePool.SLOT_PIG;
			count.setInt(null, 2);
			RenderStatePool.releaseStaged();
			assertEquals(1, RenderStatePool.entityPooledCount(RenderStatePool.SLOT_TEXT_DISPLAY));
			assertEquals(1, RenderStatePool.entityPooledCount(RenderStatePool.SLOT_PIG));
			RenderStatePool.clear();
			assertEquals(0, RenderStatePool.entityPooledCount(RenderStatePool.SLOT_TEXT_DISPLAY));
			assertEquals(0, RenderStatePool.entityPooledCount(RenderStatePool.SLOT_PIG));
		} finally {
			RenderStatePool.clear();
			RenderStatePool.bindRenderThreadForTest(null);
		}
	}
}
