package com.ephemera.engine.chunk;

import com.ephemera.core.diagnostics.MixinHealth;
import java.util.function.Predicate;

/**
 * Minecraft marks every chunk it reads as changed, because reading fills in the light flag and
 * the structure lists with the methods world generation uses. So within a second of loading, each chunk is packed, compressed
 * and written back to disk unchanged, while its neighbours are still waiting to be read.
 */
public final class ChunkResave {
	/** Set on a chunk's tag, in memory only, when an older version of the game wrote it. */
	public static final String UPGRADED = "ephemera:upgraded";
	/** Every companion mixin that tracks silent changes; all must apply before any save can be skipped. */
	public static final String[] REQUIRED_MIXINS = {
		"ChunkHolderLightMixin",
		"ChunkInhabitedTimeMixin",
		"ChunkLightFlagMixin",
		"ChunkResaveMixin",
		"ChunkTicksChangedMixin",
		"ChunkUpgradeMarkMixin",
		"LitChunkFlagMixin",
		"ServerLightUpdatesMixin",
		"SilentChunkChangesMixin",
		"StructureReferenceMixin"
	};

	private ChunkResave() {}

	/** On a chunk of the server. */
	public interface Chunk {
		/** It was read and not marked. */
		void ephemera$skippedSave();

		/** Once: whether such a chunk holds something that changes without marking it. */
		boolean ephemera$takeSilentChanges();
	}

	/** On any chunk whose {@code inhabitedTime} may advance without marking it unsaved. */
	public interface Inhabited {
		boolean ephemera$takeInhabitedChanged();

		void ephemera$clearInhabitedChanged();
	}

	/** On a chunk's scheduled ticks. */
	public interface Ticks {
		boolean ephemera$changed();
	}

	/** On the parsed chunk data. */
	public interface Source {
		void ephemera$setUpgraded(boolean upgraded);
	}

	/** Whether every companion mixin required for safe resave skipping has applied. */
	public static boolean companionsApplied() {
		return companionsApplied(MixinHealth::isConfirmedApplied);
	}

	static boolean companionsApplied(Predicate<String> applied) {
		for (String mixin : REQUIRED_MIXINS) {
			if (!applied.test(mixin)) {
				return false;
			}
		}
		return true;
	}

	/** Whether the chunk on disk already says everything that reading it produced. */
	public static boolean upToDate(boolean upgraded, boolean samePosition, boolean lightCorrect, boolean upgradeDataEmpty,
			boolean noEntities, boolean allHeightmaps, Object[] postProcessing) {
		if (upgraded || !samePosition || !lightCorrect || !upgradeDataEmpty || !noEntities || !allHeightmaps) return false;
		for (Object section : postProcessing) if (section != null) return false;
		return true;
	}
}
