package com.ephemera.render.terrain;

import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;

/** Only Bobby's synchronous snapshots. Never retain an entity or a tag across saves. */
public final class BobbySnapshot {
	private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

	private BobbySnapshot() {}

	public static void enter() { DEPTH.set(DEPTH.get() + 1); }
	public static void exit() {
		int depth = DEPTH.get() - 1;
		if (depth == 0) DEPTH.remove();
		else DEPTH.set(depth);
	}

	public static boolean emptyComponents(ValueOutput out, String key, Object value) {
		if (DEPTH.get() == 0 || out.getClass() != TagValueOutput.class || !"components".equals(key)
				|| !(value instanceof DataComponentMap map) || !map.isEmpty()) return false;
		// DataComponentMap.CODEC writes an empty compound, not an absent key.
		((TagValueOutput) out).buildResult().put(key, new CompoundTag());
		return true;
	}

	public static boolean type(ValueOutput out, String key, Object value) {
		if (DEPTH.get() == 0 || out.getClass() != TagValueOutput.class || !"id".equals(key)
				|| !(value instanceof BlockEntityType<?> type)) return false;
		var name = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
		if (name == null) return false;
		out.putString(key, name.toString());
		return true;
	}
}
