package com.ephemera.engine.network;

import com.ephemera.core.network.FastVarInt;
import io.netty.buffer.ByteBuf;
import java.nio.ByteOrder;

/**
 * Packed multi-byte Netty VarInt writer used by {@code VarIntFastMixin}.
 *
 * <p>Only writes packed big-endian integers into big-endian buffers; swapped little-endian buffers
 * return {@code false} so callers fall back to vanilla byte-by-byte writes without reversing bytes.
 */
public final class VarIntFastWriter {
	private VarIntFastWriter() {}

	public static boolean tryWrite(ByteBuf buf, int value) {
		if (buf.order() != ByteOrder.BIG_ENDIAN) {
			return false;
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
		return true;
	}
}
