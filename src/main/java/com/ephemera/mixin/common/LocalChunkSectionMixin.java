package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkTransferAccess;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.jspecify.annotations.Nullable;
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
	@SuppressWarnings("unchecked")
	public void ephemera$importSection(LevelChunkSection source, LevelChunk target, @Nullable Registry<Biome> clientBiomes, boolean sameBiomes) {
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
		Registry<Biome> registry = clientBiomes != null
			? clientBiomes
			: target.getLevel().registryAccess().lookupOrThrow(Registries.BIOME);
		if ((Object) from.biomes instanceof LocalChunkTransferAccess.Palette fromPal
				&& (Object) biomes instanceof LocalChunkTransferAccess.Palette targetPal) {
			Object single = fromPal.ephemera$singleValue();
			if (single != null) {
				Holder<Biome> mapped = registry.getOrThrow(((Holder<Biome>) single).unwrapKey().orElseThrow());
				biomes = (PalettedContainer<Holder<Biome>>) targetPal.ephemera$createSingle(mapped);
				return;
			}
			Holder<Biome> first = from.biomes.get(0, 0, 0);
			Holder<Biome> firstMapped = registry.getOrThrow(first.unwrapKey().orElseThrow());
			PalettedContainer<Holder<Biome>> rebound = (PalettedContainer<Holder<Biome>>) targetPal.ephemera$createSingle(firstMapped);
			Holder<Biome> previous = first, mapped = firstMapped;
			for (int i = 1; i < 64; i++) {
				int x = i & 3, y = i >>> 4, z = (i >>> 2) & 3;
				Holder<Biome> holder = from.biomes.get(x, y, z);
				if (holder == first) {
					continue;
				}
				if (holder != previous) {
					mapped = registry.getOrThrow(holder.unwrapKey().orElseThrow());
					previous = holder;
				}
				rebound.set(x, y, z, mapped);
			}
			biomes = rebound;
			return;
		}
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
