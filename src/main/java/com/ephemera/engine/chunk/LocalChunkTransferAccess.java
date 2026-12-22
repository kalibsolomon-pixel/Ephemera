package com.ephemera.engine.chunk;

import net.minecraft.core.Registry;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/** Internal bridges shared by common and versioned consumers. */
public interface LocalChunkTransferAccess {
	@Nullable LocalChunkSnapshot ephemera$snapshot();
	byte[] ephemera$bytes();

	interface Packet {
		ClientboundLevelChunkPacketData ephemera$chunkData();
	}

	interface Listener {
		Connection ephemera$connection();
	}

	interface Section {
		void ephemera$importSection(LevelChunkSection source, LevelChunk target, @Nullable Registry<Biome> clientBiomes, boolean sameBiomes);
	}

	interface Palette {
		void ephemera$importStates(PalettedContainer<?> source);

		@Nullable Object ephemera$singleValue();

		PalettedContainer<?> ephemera$createSingle(Object value);
	}
}
