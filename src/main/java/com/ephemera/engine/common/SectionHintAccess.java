package com.ephemera.engine.common;

import com.ephemera.core.terrain.SectionHints;
import net.minecraft.world.level.chunk.LevelChunkSection;

public interface SectionHintAccess {
	SectionHints.Slot ephemera$hints(boolean create);
	final class Generation {
		private Generation() {}
		public static volatile long current;
	}

	static SectionHints get(LevelChunkSection section) {
		if (!(section instanceof SectionHintAccess access)) return null;
		SectionHints.Slot slot = access.ephemera$hints(false);
		return slot == null ? null : slot.get(Generation.current);
	}

	static void invalidate(LevelChunkSection section) {
		if (section instanceof SectionHintAccess access) {
			var slot = access.ephemera$hints(false);
			if (slot != null) slot.invalidate();
		}
	}
}
