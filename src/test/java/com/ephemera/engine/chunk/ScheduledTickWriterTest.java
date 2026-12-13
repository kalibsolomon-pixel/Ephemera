package com.ephemera.engine.chunk;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Codec;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.Test;

final class ScheduledTickWriterTest {
	private static final Codec<List<SavedTick<String>>> CODEC = SavedTick.codec(Codec.STRING).listOf();
	private int encoded;

	private static SavedTick<String> tick(String type, int x, int delay, TickPriority priority) {
		return new SavedTick<>(type, new BlockPos(x, x % 384 - 64, -x), delay, priority);
	}

	@SuppressWarnings("unchecked")
	private CompoundTag write(String key, List<SavedTick<String>> ticks) {
		var expected = new CompoundTag();
		expected.store(key, CODEC, ticks);
		var actual = new CompoundTag();
		ScheduledTickWriter.store(actual, key, CODEC, ticks, args -> {
			assertSame(CODEC, args[2]);
			assertEquals(key, args[1]);
			var batch = (List<SavedTick<String>>) args[3];
			encoded += batch.size();
			((CompoundTag) args[0]).store(key, CODEC, batch);
			return null;
		});
		assertEquals(expected, actual);
		return actual;
	}

	@Test
	void preservesEveryPositionAndRunBoundaryWithIndependentTags() {
		var ticks = new ArrayList<SavedTick<String>>();
		for (var priority : TickPriority.values()) {
			for (String type : List.of("water", "lava")) {
				for (int delay : new int[]{Integer.MIN_VALUE, 0, Integer.MAX_VALUE}) {
					for (int x : new int[]{-29_999_999, -1, 0, 255, 29_999_999}) {
						ticks.add(tick(type, x, delay, priority));
					}
				}
			}
		}
		var list = write("fluid_ticks", ticks).getListOrEmpty("fluid_ticks");
		assertEquals(ticks.size() / 5, encoded);
		list.getCompoundOrEmpty(1).putInt("x", 42);
		assertEquals(0, list.getCompoundOrEmpty(2).getIntOr("x", -1));
	}

	@Test
	void adjacentChangesInOneFieldAndReturningToAnEarlierTypeKeepOrder() {
		var one = tick("sand", 1, 3, TickPriority.NORMAL);
		var two = tick("sand", 2, 3, TickPriority.NORMAL);
		var delayed = tick("sand", 3, 4, TickPriority.NORMAL);
		var urgent = tick("sand", 4, 4, TickPriority.HIGH);
		var other = tick("gravel", 5, 4, TickPriority.HIGH);
		write("block_ticks", List.of(one, two, two, delayed, urgent, other, other, one, one, two));
		assertEquals(5, encoded);
	}

	@Test
	@SuppressWarnings("unchecked")
	void customFieldsAndPartialEncodesRetryWithTheEntireList() {
		var a = tick("sand", 1, 0, TickPriority.NORMAL);
		var b = tick("sand", 2, 0, TickPriority.NORMAL);
		var ticks = List.of(a, a, b, b);
		for (boolean partial : new boolean[]{false, true}) {
			var target = new CompoundTag();
			var expected = new CompoundTag();
			expected.store("block_ticks", CODEC, ticks);
			encoded = 0;
			ScheduledTickWriter.store(target, "block_ticks", CODEC, ticks, args -> {
				var batch = (List<SavedTick<String>>) args[3];
				var output = (CompoundTag) args[0];
				encoded += batch.size();
				output.store("block_ticks", CODEC, batch);
				var list = output.getListOrEmpty("block_ticks");
				if (partial && batch != ticks) {
					list.clear();
				} else if (!partial) {
					for (int i = 0; i < list.size(); i++) {
						list.getCompoundOrEmpty(i).putInt("custom", batch.get(i).pos().getX());
					}
				}
				return null;
			});
			if (!partial) {
				for (int i = 0; i < ticks.size(); i++) {
					expected.getListOrEmpty("block_ticks").getCompoundOrEmpty(i).putInt("custom", ticks.get(i).pos().getX());
				}
			}
			assertEquals(5, encoded);
			assertEquals(expected, target);
		}
	}

	@Test
	void emptySmallAndUnrelatedListsKeepTheOriginalWriter() {
		var a = tick("stone", 2, 1, TickPriority.LOW);
		var b = tick("stone", 3, 1, TickPriority.HIGH);
		write("block_ticks", List.of());
		write("block_ticks", List.of(a, a));
		write("block_ticks", List.of(a, b, a, b));
		write("custom", List.of(a, a, a, a));
		assertEquals(10, encoded);
	}
}
