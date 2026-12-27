package com.ephemera.mixin.client.compat;

import com.ephemera.render.terrain.BobbySnapshot;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.serialization.Codec;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Keep vanilla saveAdditional, metadata, coordinates and keepPacked handling in place. */
@Mixin(BlockEntity.class)
abstract class BobbyBlockEntityMixin {
	@Shadow @Final private static Codec<?> TYPE_CODEC;

	@WrapOperation(method = "saveWithoutMetadata(Lnet/minecraft/world/level/storage/ValueOutput;)V",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/storage/ValueOutput;store(Ljava/lang/String;Lcom/mojang/serialization/Codec;Ljava/lang/Object;)V"), require = 0)
	private void ephemera$emptyComponents(ValueOutput output, String key, Codec<?> codec, Object value, Operation<Void> original) {
		if (codec != DataComponentMap.CODEC || !BobbySnapshot.emptyComponents(output, key, value)) {
			original.call(output, key, codec, value);
		}
	}

	@WrapOperation(method = "addEntityType",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/storage/ValueOutput;store(Ljava/lang/String;Lcom/mojang/serialization/Codec;Ljava/lang/Object;)V"), require = 0)
	private static void ephemera$type(ValueOutput output, String key, Codec<?> codec, Object value, Operation<Void> original) {
		if (codec != TYPE_CODEC || !BobbySnapshot.type(output, key, value)) {
			original.call(output, key, codec, value);
		}
	}
}
