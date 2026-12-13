package com.ephemera.engine.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.serialization.Codec;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.PalettedContainer;

/** Reuse the last uniform block and biome encodings only within one chunk snapshot. */
public final class SectionPaletteWriter {
	private record Entry(Codec<?> codec, Object value, CompoundTag encoded) {}

	private Entry blocks;
	private Entry biomes;

	public void store(CompoundTag target, String key, Codec<?> codec, Object container, Operation<Void> encode) {
		boolean isBlocks = "block_states".equals(key);
		// Only a vanilla zero-bit container represents every cell by the very same entry.
		// Mixed sections may start with that value too, even when almost empty.
		if ((!isBlocks && !"biomes".equals(key)) || !(container instanceof PalettedContainer<?> palette)
				|| palette.getClass() != PalettedContainer.class || palette.bitsPerEntry() != 0) {
			encode.call(target, key, codec, container);
			return;
		}
		Object value = palette.get(0, 0, 0);
		Entry previous = isBlocks ? blocks : biomes;
		if (previous != null && previous.codec == codec && previous.value == value) {
			target.put(key, previous.encoded.copy());
			return;
		}
		encode.call(target, key, codec, container);
		if (target.get(key) instanceof CompoundTag encoded) {
			Entry entry = new Entry(codec, value, encoded);
			if (isBlocks) blocks = entry;
			else biomes = entry;
		}
	}
}
