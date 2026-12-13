package com.ephemera.engine.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.serialization.Codec;
import java.util.ArrayList;
import java.util.List;
import java.util.RandomAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.world.ticks.SavedTick;

/** Scheduled updates often cover a whole patch of the same block or fluid. Let the
 * original registry codec encode one entry per run, then vary only the position. */
public final class ScheduledTickWriter {
	private ScheduledTickWriter() {}

	public static void store(CompoundTag target, String key, Codec<?> codec, Object value, Operation<Void> original) {
		if (("block_ticks".equals(key) || "fluid_ticks".equals(key))
				&& value instanceof List<?> ticks && ticks instanceof RandomAccess && ticks.size() >= 4) {
			ListTag encoded = encodeRuns(key, codec, ticks, original);
			if (encoded != null) {
				target.put(key, encoded);
				return;
			}
		}
		original.call(target, key, codec, value);
	}

	private static ListTag encodeRuns(String key, Codec<?> codec, List<?> ticks, Operation<Void> original) {
		var heads = new ArrayList<SavedTick<?>>();
		SavedTick<?> previous = null;
		for (int i = 0; i < ticks.size(); i++) {
			if (!(ticks.get(i) instanceof SavedTick<?> tick) || tick.pos() == null) return null;
			if (!sameUpdate(previous, tick)) {
				heads.add(tick);
				if (heads.size() > ticks.size() / 2) return null;
				previous = tick;
			}
		}

		// Keep partial results out of the real chunk. A different codec layout, additional
		// fields or a partial encode must use the full list through Minecraft's writer.
		var scratch = new CompoundTag();
		original.call(scratch, key, codec, heads);
		if (!(scratch.get(key) instanceof ListTag templates) || templates.size() != heads.size()
				|| scratch.size() != 1) return null;
		var output = new ListTag();
		int index = 0;
		previous = null;
		CompoundTag template = null;
		for (int i = 0; i < ticks.size(); i++) {
			var tick = (SavedTick<?>) ticks.get(i);
			if (!sameUpdate(previous, tick)) {
				if (!(templates.get(index++) instanceof CompoundTag tag) || !matches(tag, tick)) return null;
				template = tag;
				previous = tick;
				output.add(tag);
			} else {
				BlockPos pos = tick.pos();
				CompoundTag copy = template.copy();
				copy.putInt("x", pos.getX());
				copy.putInt("y", pos.getY());
				copy.putInt("z", pos.getZ());
				output.add(copy);
			}
		}
		return output;
	}

	private static boolean sameUpdate(SavedTick<?> a, SavedTick<?> b) {
		return a != null && a.type() == b.type() && a.delay() == b.delay() && a.priority() == b.priority();
	}

	private static boolean matches(CompoundTag tag, SavedTick<?> tick) {
		return tag.size() == 6 && tag.get("i") instanceof StringTag
			&& tag.get("x") instanceof IntTag x && x.value() == tick.pos().getX()
			&& tag.get("y") instanceof IntTag y && y.value() == tick.pos().getY()
			&& tag.get("z") instanceof IntTag z && z.value() == tick.pos().getZ()
			&& tag.get("t") instanceof IntTag t && t.value() == tick.delay()
			&& tag.get("p") instanceof IntTag p && p.value() == tick.priority().getValue();
	}
}
