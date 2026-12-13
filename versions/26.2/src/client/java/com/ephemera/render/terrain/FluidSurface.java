package com.ephemera.render.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.material.Fluid;

/** Allocation-free surface calculations for vanilla fluids in a section snapshot. */
public final class FluidSurface {
	private FluidSurface() {}

	public static float cornerHeight(float center, float first, float second, float diagonal) {
		if (first >= 1f || second >= 1f) return 1f;
		if (!(first > 0f || second > 0f)) diagonal = -1f;
		if (diagonal >= 1f) return 1f;

		// Preserve the renderer's addition order so neighboring faces meet at identical heights.
		float d = weight(diagonal), c = weight(center), b = weight(second), a = weight(first);
		float sum = diagonal * d + center * c + second * b + first * a;
		return sum / (d + c + b + a);
	}

	private static float weight(float height) {
		return height >= 0.8f ? 10f : height >= 0f ? 1f : 0f;
	}

	public static boolean renderUnderside(BlockGetter region, Fluid type, BlockPos above, BlockPos.MutableBlockPos cursor) {
		// RenderSectionRegion.getFluidState delegates to the very same block snapshot.
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				var state = region.getBlockState(cursor.set(above.getX() + dx, above.getY(), above.getZ() + dz));
				if (!state.getFluidState().getType().isSame(type) && !state.isSolidRender()) return true;
			}
		}
		return false;
	}
}
