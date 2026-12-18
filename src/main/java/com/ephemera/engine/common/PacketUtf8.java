package com.ephemera.engine.common;

import io.netty.buffer.AbstractByteBuf;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;

/** Writes the VarInt length and text directly into a packet without a temporary native buffer. */
public final class PacketUtf8 {
	private PacketUtf8() {}

	/** A false return leaves the destination untouched for the vanilla writer. */
	public static boolean tryWrite(ByteBuf destination, CharSequence value, int maxLength) {
		// The length pass and the write must see the same characters. Let vanilla handle
		// mutable inputs, oversized values and unusual limits, including its error messages.
		if (!(value instanceof String text) || text.length() > maxLength || maxLength > Integer.MAX_VALUE / 3) {
			return false;
		}

		// Netty falls back to String.getBytes for unknown wrappers. These two vanilla
		// wrappers delegate indices and writes directly to their source. Preserve custom
		// buffer semantics (including slices) by never unwrapping anything else.
		if (destination.getClass() == RegistryFriendlyByteBuf.class || destination.getClass() == FriendlyByteBuf.class) {
			destination = destination.unwrap();
		}
		if (!(destination instanceof AbstractByteBuf) || destination.isReadOnly()) return false;

		int bytes = ByteBufUtil.utf8Bytes(text);
		if (bytes > ByteBufUtil.utf8MaxBytes(maxLength)
				|| destination.maxWritableBytes() - VarInt.getByteSize(bytes) < bytes) {
			return false;
		}
		VarInt.write(destination, bytes);
		ByteBufUtil.reserveAndWriteUtf8(destination, text, bytes);
		return true;
	}
}
