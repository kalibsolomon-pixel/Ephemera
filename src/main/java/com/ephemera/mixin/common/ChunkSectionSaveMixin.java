package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.SectionPaletteWriter;
import com.ephemera.engine.chunk.ScheduledTickWriter;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.serialization.Codec;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SerializableChunkData.class)
abstract class ChunkSectionSaveMixin {
	@WrapOperation(method = "saveTicks", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/nbt/CompoundTag;store(Ljava/lang/String;Lcom/mojang/serialization/Codec;Ljava/lang/Object;)V"))
	private static void ephemera$storeTicks(CompoundTag tag, String key, Codec<?> codec, Object ticks,
			Operation<Void> original) {
		ScheduledTickWriter.store(tag, key, codec, ticks, original);
	}

	@WrapOperation(method = "write", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/nbt/CompoundTag;store(Ljava/lang/String;Lcom/mojang/serialization/Codec;Ljava/lang/Object;)V"))
	private void ephemera$storeSection(CompoundTag tag, String key, Codec<?> codec, Object container,
			Operation<Void> original, @Share("palettes") LocalRef<SectionPaletteWriter> palettes) {
		if (palettes.get() == null) palettes.set(new SectionPaletteWriter());
		palettes.get().store(tag, key, codec, container, original);
	}
}
