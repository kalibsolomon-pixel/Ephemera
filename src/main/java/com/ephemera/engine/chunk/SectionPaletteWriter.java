package com.ephemera.engine.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.serialization.Codec;
import java.util.Arrays;
import java.util.stream.LongStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.PalettedContainer;

/** Per-chunk uniform palette cache and scoped handoff of freshly repacked section data to NBT. */
public final class SectionPaletteWriter {
	private record Entry(Codec<?> codec, Object value, CompoundTag encoded) {}

	private Entry blocks;
	private Entry biomes;
	private Entry noiseBiomes;

	// Keep vanilla pack(), strategy selection, remapping, and codec error handling. Only the
	// exact stream created from this container's freshly encoded array can transfer ownership.
	private static final ThreadLocal<SectionPaletteWriter> ACTIVE = new ThreadLocal<>();
	private Object source;
	private LongStream token;
	private long[] words;

	public static LongStream packed(Object owner, long[] packed) {
		LongStream stream = Arrays.stream(packed);
		SectionPaletteWriter writer = ACTIVE.get();
		if (writer != null && writer.source == owner) {
			writer.words = packed;
			writer.token = stream;
		}
		return stream;
	}

	public static long[] takePacked(LongStream stream) {
		SectionPaletteWriter writer = ACTIVE.get();
		if (writer == null || writer.token != stream) return stream.toArray();
		stream.spliterator(); // consume once, exactly as toArray would
		long[] packed = writer.words;
		writer.token = null;
		writer.words = null;
		return packed;
	}

	public void store(CompoundTag target, String key, Codec<?> codec, Object container, Operation<Void> encode) {
		boolean isBlocks = "block_states".equals(key);
		// Only a vanilla zero-bit container represents every cell by the very same entry.
		// Mixed sections may start with that value too, even when almost empty.
		boolean noise = "noise_biomes".equals(key);
		if ((!isBlocks && !noise && !"biomes".equals(key)) || !(container instanceof PalettedContainer<?> palette)
				|| palette.getClass() != PalettedContainer.class) {
			encode.call(target, key, codec, container);
			return;
		}
		if (palette.bitsPerEntry() != 0) {
			if (ACTIVE.get() != null) {
				encode.call(target, key, codec, container);
				return;
			}
			source = palette;
			ACTIVE.set(this);
			try {
				encode.call(target, key, codec, container);
			} finally {
				ACTIVE.set(null);
				source = null;
				token = null;
				words = null;
			}
			return;
		}
		Object value = palette.get(0, 0, 0);
		Entry previous = isBlocks ? blocks : noise ? noiseBiomes : biomes;
		if (previous != null && previous.codec == codec && previous.value == value) {
			target.put(key, previous.encoded.copy());
			return;
		}
		encode.call(target, key, codec, container);
		if (target.get(key) instanceof CompoundTag encoded) {
			Entry entry = new Entry(codec, value, encoded);
			if (isBlocks) blocks = entry;
			else if (noise) noiseBiomes = entry;
			else biomes = entry;
		}
	}
}
