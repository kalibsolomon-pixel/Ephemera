package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.network.FastVarInt;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.VarLong;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Branchless lookup-table VarLong byte-size calculation and an unrolled multi-byte
 * {@code write} fast path for the short values dominating entity id and sync traffic.
 */
@Mixin(VarLong.class)
abstract class VarLongFastMixin {
	@WrapMethod(method = "getByteSize")
	private static int ephemera$fastGetByteSize(long value, Operation<Integer> original) {
		return EphemeraCommon.config().networkFastVarInt
			? FastVarInt.varLongByteSize(value)
			: original.call(value);
	}

	/**
	 * Unrolls vanilla's {@code (value & -128L) == 0} write loop for 1..3-byte values; each step
	 * re-derives the exact same byte (masked low 7 bits plus continuation bit, unsigned
	 * {@code >>> 7} between groups) vanilla's loop emits, so the wire format is identical. Longer
	 * values fall through to the original loop.
	 */
	@WrapMethod(method = "write")
	private static ByteBuf ephemera$fastWrite(ByteBuf buf, long value, Operation<ByteBuf> original) {
		if (!EphemeraCommon.config().networkFastVarInt) {
			return original.call(buf, value);
		}
		if ((value & -128L) == 0L) {
			buf.writeByte((int) value);
			return buf;
		}
		buf.writeByte((int) ((value & 127L) | 128L));
		value >>>= 7;
		if ((value & -128L) == 0L) {
			buf.writeByte((int) value);
			return buf;
		}
		buf.writeByte((int) ((value & 127L) | 128L));
		value >>>= 7;
		if ((value & -128L) == 0L) {
			buf.writeByte((int) value);
			return buf;
		}
		return original.call(buf, value);
	}
}
