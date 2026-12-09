package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.network.FastVarInt;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.VarInt;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Branchless lookup-table VarInt sizing, packed multi-byte Netty buffer writes, and an unrolled
 * {@code read} fast path for 1..5-byte values that are already fully buffered.
 */
@Mixin(VarInt.class)
abstract class VarIntFastMixin {
	@WrapMethod(method = "getByteSize")
	private static int ephemera$fastGetByteSize(int value, Operation<Integer> original) {
		return EphemeraCommon.config().networkFastVarInt
			? FastVarInt.varIntByteSize(value)
			: original.call(value);
	}

	/**
	 * Unrolls vanilla's per-byte loop for values that terminate within the first 5 bytes of
	 * already-buffered input: vanilla reads exactly those bytes and can only fail afterwards via
	 * {@code IndexOutOfBoundsException} (6th continuation byte missing) or {@code RuntimeException
	 * ("VarInt too big")} (position > 5), both of which this path never reaches. Values with 5
	 * continuation bits fall through to the original loop with the reader index untouched by the
	 * peeks, so truncation and overflow behavior is identical. The 5th group is shifted 28 like
	 * vanilla, sign-extending exactly the same way.
	 */
	@WrapMethod(method = "read")
	private static int ephemera$fastRead(ByteBuf buf, Operation<Integer> original) {
		if (!EphemeraCommon.config().networkFastVarInt) {
			return original.call(buf);
		}
		int readable = buf.readableBytes();
		if (readable >= 2) {
			int ri = buf.readerIndex();
			int b0 = buf.getByte(ri) & 0xFF;
			if ((b0 & 0x80) == 0) {
				buf.skipBytes(1);
				return b0;
			}
			int b1 = buf.getByte(ri + 1) & 0xFF;
			if ((b1 & 0x80) == 0) {
				buf.skipBytes(2);
				return (b0 & 0x7F) | ((b1 & 0x7F) << 7);
			}
			if (readable >= 5) {
				int b2 = buf.getByte(ri + 2) & 0xFF;
				if ((b2 & 0x80) == 0) {
					buf.skipBytes(3);
					return (b0 & 0x7F) | ((b1 & 0x7F) << 7) | ((b2 & 0x7F) << 14);
				}
				int b3 = buf.getByte(ri + 3) & 0xFF;
				if ((b3 & 0x80) == 0) {
					buf.skipBytes(4);
					return (b0 & 0x7F) | ((b1 & 0x7F) << 7) | ((b2 & 0x7F) << 14) | ((b3 & 0x7F) << 21);
				}
				int b4 = buf.getByte(ri + 4) & 0xFF;
				if ((b4 & 0x80) == 0) {
					buf.skipBytes(5);
					return (b0 & 0x7F) | ((b1 & 0x7F) << 7) | ((b2 & 0x7F) << 14) | ((b3 & 0x7F) << 21) | ((b4 & 0x7F) << 28);
				}
			}
		}
		return original.call(buf);
	}

	@WrapMethod(method = "write")
	private static ByteBuf ephemera$fastWrite(ByteBuf buf, int value, Operation<ByteBuf> original) {
		if (!EphemeraCommon.config().networkFastVarInt) {
			return original.call(buf, value);
		}
		if ((value & (0xFFFFFFFF << 7)) == 0) {
			buf.writeByte(value);
		} else if ((value & (0xFFFFFFFF << 14)) == 0) {
			buf.writeShort(FastVarInt.packVarInt2(value));
		} else if ((value & (0xFFFFFFFF << 21)) == 0) {
			buf.writeMedium(FastVarInt.packVarInt3(value));
		} else if ((value & (0xFFFFFFFF << 28)) == 0) {
			buf.writeInt(FastVarInt.packVarInt4(value));
		} else {
			buf.writeInt(FastVarInt.packVarInt5Prefix(value));
			buf.writeByte(value >>> 28);
		}
		return buf;
	}
}
