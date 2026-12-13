package com.ephemera.engine.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.mojang.serialization.Codec;
import net.minecraft.core.IdMapper;
import net.minecraft.nbt.CompoundTag;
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
}
