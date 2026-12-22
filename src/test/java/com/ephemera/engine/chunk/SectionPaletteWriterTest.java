package com.ephemera.engine.chunk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.mojang.serialization.Codec;
import net.minecraft.core.IdMapper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.Test;

final class SectionPaletteWriterTest {
	private final SectionPaletteWriter writer = new SectionPaletteWriter();
	private int encodes;

	private static Strategy<String> strategy(boolean blocks) {
		var ids = new IdMapper<String>();
		ids.add("air");
		ids.add("stone");
		return blocks ? Strategy.createForBlockStates(ids) : Strategy.createForBiomes(ids);
	}

	private CompoundTag save(String key, Codec<PalettedContainer<String>> codec, PalettedContainer<String> section) {
		var expected = new CompoundTag();
		expected.store(key, codec, section);
		var actual = new CompoundTag();
		writer.store(actual, key, codec, section, args -> {
			assertSame(actual, args[0]);
			assertEquals(key, args[1]);
			assertSame(codec, args[2]);
			assertSame(section, args[3]);
			encodes++;
			actual.store(key, codec, section);
			return null;
		});
		assertEquals(expected, actual);
		return actual.getCompoundOrEmpty(key);
	}

	@Test
	void customContainersAndUnrelatedKeysCannotReuseOrReplaceVanillaTags() {
		var states = strategy(true);
		var codec = PalettedContainer.codecRW(Codec.STRING, states, "air");
		var plain = new PalettedContainer<>("air", states);
		var custom = new PalettedContainer<>("air", states) {};
		save("block_states", codec, plain);
		save("block_states", codec, custom);
		save("other", codec, plain);
		save("other", codec, plain);
		save("block_states", codec, plain);
		assertEquals(4, encodes);
	}

	@Test
	void repeatedSingleValuesAreEncodedOnceAndNeverShareMutableTags() {
		var states = strategy(true);
		var biomes = strategy(false);
		var stateCodec = PalettedContainer.codecRW(Codec.STRING, states, "air");
		var biomeCodec = PalettedContainer.codecRW(Codec.STRING, biomes, "air");
		var first = save("block_states", stateCodec, new PalettedContainer<>("air", states));
		save("biomes", biomeCodec, new PalettedContainer<>("stone", biomes));
		var next = save("block_states", stateCodec, new PalettedContainer<>("air", states));
		save("biomes", biomeCodec, new PalettedContainer<>("stone", biomes));
		assertEquals(2, encodes);
		assertNotSame(first, next);
		next.getListOrEmpty("palette").clear();
		assertEquals(1, first.getListOrEmpty("palette").size());
	}

	@Test
	void mixedPalettesChangedValuesAndOtherCodecsGoThroughVanilla() {
		var states = strategy(true);
		var codec = PalettedContainer.codecRW(Codec.STRING, states, "air");
		var section = new PalettedContainer<>("air", states);
		save("block_states", codec, section);
		section.set(15, 15, 15, "stone");
		save("block_states", codec, section);
		save("block_states", codec, section);
		var stone = new PalettedContainer<>("stone", states);
		save("block_states", codec, stone);
		save("block_states", PalettedContainer.codecRW(Codec.STRING, states, "stone"), stone);
		assertEquals(5, encodes);
	}

	@Test
	void onlyTheOriginalPackedStreamTransfersItsArrayOnce() {
		for (String key : new String[]{"block_states", "biomes", "noise_biomes"}) {
			var strategy = strategy(key.equals("block_states"));
			var codec = PalettedContainer.codecRW(Codec.STRING, strategy, "air");
			var section = new PalettedContainer<>("air", strategy);
			section.set(1, 1, 1, "stone");
			section.set(0, 0, 0, "stone"); // first encounter remaps the indices
			var reference = new CompoundTag();
			reference.store(key, codec, section);
			var data = (LongArrayTag) reference.getCompoundOrEmpty(key).get("data");
			var words = section.pack(strategy).storage().orElseThrow().toArray();
			assertArrayEquals(data.getAsLongArray(), words);
			writer.store(new CompoundTag(), key, codec, section, args -> {
				var foreign = SectionPaletteWriter.packed(new Object(), words);
				assertNotSame(words, SectionPaletteWriter.takePacked(foreign));
				var transformed = SectionPaletteWriter.packed(section, words).map(x -> ~x);
				assertEquals(~words[0], SectionPaletteWriter.takePacked(transformed)[0]);
				var original = SectionPaletteWriter.packed(section, words);
				var tag = new LongArrayTag(SectionPaletteWriter.takePacked(original));
				assertSame(words, tag.getAsLongArray());
				assertThrows(IllegalStateException.class, () -> SectionPaletteWriter.takePacked(original));
				section.set(1, 1, 1, "air");
				assertArrayEquals(data.getAsLongArray(), tag.getAsLongArray());
				return null;
			});
		}
	}

	@Test
	void failedEncodingClearsOwnershipAndPropagatesTheOriginalError() {
		var strategy = strategy(true);
		var section = new PalettedContainer<>("air", strategy);
		section.set(1, 1, 1, "stone");
		var codec = PalettedContainer.codecRW(Codec.STRING, strategy, "air");
		var failure = new IllegalArgumentException("codec");
		long[] data = {1, 2};
		var token = new java.util.concurrent.atomic.AtomicReference<java.util.stream.LongStream>();
		assertSame(failure, assertThrows(IllegalArgumentException.class, () ->
			writer.store(new CompoundTag(), "block_states", codec, section, args -> {
				token.set(SectionPaletteWriter.packed(section, data));
				throw failure;
			})));
		assertNotSame(data, SectionPaletteWriter.takePacked(token.get()));
		save("block_states", codec, section);
	}
}
