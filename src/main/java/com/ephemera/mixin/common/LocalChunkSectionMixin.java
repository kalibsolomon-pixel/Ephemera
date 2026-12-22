package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkTransferAccess;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(LevelChunkSection.class)
abstract class LocalChunkSectionMixin implements LocalChunkTransferAccess.Section {
	@Shadow private short nonEmptyBlockCount;
	@Shadow private short fluidCount;
	@Shadow @Final private PalettedContainer<BlockState> states;
	@Shadow private PalettedContainerRO<Holder<Biome>> biomes;

	@Override
	public void ephemera$importSection(LevelChunkSection source, LevelChunk target, boolean sameBiomes) {
		// Match read(): preserve the target states identity and leave server-only ticking counts alone.
		com.ephemera.engine.common.SectionHintAccess.invalidate((LevelChunkSection) (Object) this);
		LocalChunkSectionMixin from = (LocalChunkSectionMixin) (Object) source;
		nonEmptyBlockCount = from.nonEmptyBlockCount;
		fluidCount = from.fluidCount;
		((LocalChunkTransferAccess.Palette) (Object) states).ephemera$importStates(from.states);
		if (sameBiomes) {
			biomes = from.biomes.copy();
			return;
		}
		var registry = target.getLevel().registryAccess().lookupOrThrow(Registries.BIOME);
		PalettedContainer<Holder<Biome>> rebound = biomes.recreate();
		Holder<Biome> previous = null, mapped = null;
		for (int i = 0; i < 64; i++) {
			int x = i & 3, y = i >>> 4, z = (i >>> 2) & 3;
			Holder<Biome> holder = from.biomes.get(x, y, z);
			if (holder != previous) {
				mapped = registry.getOrThrow(holder.unwrapKey().orElseThrow());
				previous = holder;
			}
			if (rebound.get(x, y, z) != mapped) rebound.set(x, y, z, mapped);
		}
		biomes = rebound;
	}
}
