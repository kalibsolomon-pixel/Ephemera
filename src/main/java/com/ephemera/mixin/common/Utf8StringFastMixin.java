package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.common.PacketUtf8;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.Utf8String;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Utf8String.class)
abstract class Utf8StringFastMixin {
	@WrapMethod(method = "write")
	private static void ephemera$writeDirect(ByteBuf destination, CharSequence text, int limit, Operation<Void> original) {
		if (!EphemeraCommon.config().networkFastVarInt || !PacketUtf8.tryWrite(destination, text, limit)) {
			original.call(destination, text, limit);
		}
	}
}
