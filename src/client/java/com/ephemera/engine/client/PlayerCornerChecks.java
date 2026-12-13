package com.ephemera.engine.client;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;

/** Only the four consecutive push-out corners can share clear block columns. */
public final class PlayerCornerChecks {
	private AABB bounds;
	private BlockPos first, last;

	public void begin(AABB box) {
		bounds = box;
		first = last = null;
	}

	public boolean knownClear(AABB box, BlockPos pos) {
		if (bounds == null || bounds != box) {
			end();
			return false;
		}
		return pos.equals(first) || pos.equals(last);
	}

	public void record(BlockPos pos, boolean blocked) {
		if (blocked) {
			end();
		} else if (bounds != null) {
			if (first == null) first = pos.immutable();
			else last = pos.immutable();
		}
	}

	public void end() {
		bounds = null;
	}
}
