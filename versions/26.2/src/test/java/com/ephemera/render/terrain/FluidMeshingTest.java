package com.ephemera.render.terrain;

import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderingRegistry;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FluidMeshingTest {
	@BeforeAll
	static void bootstrap() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@Test
	@SuppressWarnings("unchecked")
	void customHandlerTakesEffectEvenAfterCompilingVanillaWater() throws ReflectiveOperationException {
		assertTrue(FastSectionCompiler.isDefaultFluidHandler(Fluids.WATER));

		// The public API has no unregister. Restore the exact previous state after the test.
		var field = Class.forName("net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingRegistryImpl")
			.getDeclaredField("HANDLERS");
		field.setAccessible(true);
		var handlers = (Map<Fluid, FluidRenderHandler>) field.get(null);
		var custom = new FluidRenderHandler() {};
		var previous = handlers.put(Fluids.WATER, custom);
		try {
			assertSame(custom, FluidRenderingRegistry.getOverride(Fluids.WATER));
			assertFalse(FastSectionCompiler.isDefaultFluidHandler(Fluids.WATER));
			assertTrue(FastSectionCompiler.isDefaultFluidHandler(Fluids.LAVA));
		} finally {
			if (previous == null) handlers.remove(Fluids.WATER);
			else handlers.put(Fluids.WATER, previous);
		}
		assertTrue(FastSectionCompiler.isDefaultFluidHandler(Fluids.WATER));
	}

	@Test
	void skipsFullWallsAndFloorsButKeepsSurfaceAndPartialFaces() {
		var stone = Blocks.STONE.defaultBlockState();
		assertTrue(FastSectionCompiler.hidesFluidFace(Fluids.LAVA, stone, Direction.DOWN));
		assertTrue(FastSectionCompiler.hidesFluidFace(Fluids.WATER, stone, Direction.WEST));
		assertFalse(FastSectionCompiler.hidesFluidFace(Fluids.WATER, stone, Direction.UP));
		assertFalse(FastSectionCompiler.hidesFluidFace(Fluids.WATER, Blocks.GLASS.defaultBlockState(), Direction.SOUTH));
		assertFalse(FastSectionCompiler.hidesFluidFace(Fluids.WATER, Blocks.STONE_SLAB.defaultBlockState(), Direction.EAST));
		assertFalse(FastSectionCompiler.hidesFluidFace(Fluids.LAVA, Blocks.WATER.defaultBlockState(), Direction.WEST));
		assertTrue(FastSectionCompiler.hidesFluidFace(Fluids.FLOWING_WATER, Blocks.WATER.defaultBlockState(), Direction.UP));
	}

	@Test
	void cornerHeightsMatchVanillaIncludingFullAndMissingNeighbors() throws ReflectiveOperationException {
		var renderer = new FluidRenderer(null);
		var vanilla = FluidRenderer.class.getDeclaredMethod("calculateAverageHeight", BlockAndTintGetter.class,
			Fluid.class, float.class, float.class, float.class, BlockPos.class);
		vanilla.setAccessible(true);
		float[] heights = {-1f, 0f, 1f / 9f, 6f / 9f, 0.8f, 8f / 9f, 1f};
		for (var neighbor : new BlockState[] {Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(),
				Blocks.WATER.defaultBlockState(), Blocks.WATER.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 5)}) {
			for (boolean covered : new boolean[] {false, true}) {
				var level = level(BlockPos.ZERO, neighbor, covered ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState());
				float diagonal = neighbor.getFluidState().isEmpty() ? (neighbor.isSolid() ? -1f : 0f)
					: covered ? 1f : neighbor.getFluidState().getOwnHeight();
				for (float center : heights) for (float a : heights) for (float b : heights) {
					float expected = (float) vanilla.invoke(renderer, level, Fluids.WATER, center, a, b, BlockPos.ZERO);
					assertEquals(expected, FluidSurface.cornerHeight(center, a, b, diagonal));
				}
			}
		}
	}

	@Test
	void undersideMatchesVanillaWithoutMovingTheInputPosition() {
		var pos = new BlockPos.MutableBlockPos(-16, 0, 15);
		var scratch = new BlockPos.MutableBlockPos();
		for (var center : new BlockState[] {Blocks.WATER.defaultBlockState(), Blocks.AIR.defaultBlockState()}) {
			for (var other : new BlockState[] {Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(),
					Blocks.WATER.defaultBlockState(), Blocks.GLASS.defaultBlockState()}) {
				var level = level(pos.immutable(), center, other);
				var state = Fluids.WATER.defaultFluidState();
				assertEquals(state.shouldRenderBackwardUpFace(level, pos),
					FluidSurface.renderUnderside(level, state.getType(), pos, scratch));
				assertEquals(new BlockPos(-16, 0, 15), pos);
			}
		}
	}

	private static BlockAndTintGetter level(BlockPos origin, BlockState center, BlockState other) {
		return (BlockAndTintGetter) Proxy.newProxyInstance(FluidMeshingTest.class.getClassLoader(),
			new Class<?>[]{BlockAndTintGetter.class}, (proxy, method, args) -> {
				var pos = (BlockPos) args[0];
				var state = pos.equals(origin) ? center : other;
				return method.getName().equals("getFluidState") ? state.getFluidState() : state;
			});
	}

	@Test
	void everySkippedSolidFaceIsOccludedInVanilla() throws ReflectiveOperationException {
		var vanilla = FluidRenderer.class.getDeclaredMethod("isFaceOccludedByNeighbor",
			Direction.class, float.class, BlockState.class);
		vanilla.setAccessible(true);
		float[] heights = {0.125f, 8f / 9f, 1f};
		for (var block : BuiltInRegistries.BLOCK) {
			for (var state : block.getStateDefinition().getPossibleStates()) {
				if (state.getFluidState().getType().isSame(Fluids.WATER)) continue;
				for (Direction dir : Direction.values()) {
					if (!FastSectionCompiler.hidesFluidFace(Fluids.WATER, state, dir)) continue;
					for (float height : heights) {
						assertTrue((boolean) vanilla.invoke(null, dir, height, state),
							() -> state + " facing " + dir + " at " + height);
					}
				}
			}
		}
	}
}
