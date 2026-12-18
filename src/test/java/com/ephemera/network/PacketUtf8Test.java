package com.ephemera.network;

import com.ephemera.engine.common.PacketUtf8;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.buffer.UnpooledHeapByteBuf;
import io.netty.handler.codec.EncoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.Utf8String;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

final class PacketUtf8Test {
	private static void write(ByteBuf buffer, CharSequence value, int limit) {
		if (!PacketUtf8.tryWrite(buffer, value, limit)) Utf8String.write(buffer, value, limit);
	}

	@Test
	void matchesVanillaAtVarIntBoundariesAndForMalformedSurrogates() {
		var expected = Unpooled.buffer();
		var actual = Unpooled.directBuffer(8);
		try {
			for (String text : new String[]{"", "\0", "Café", "日本語", "⚔️", "🦊🦊", "\ud800",
					"\udfff", "\ud800€", "\ud800\ud800x", "a".repeat(127), "b".repeat(128),
					"é".repeat(8191) + "x", "é".repeat(8192), "あ".repeat(32767)}) {
				compare(expected, actual, text);
			}
			Random random = new Random(262);
			for (int i = 0; i < 512; i++) {
				char[] chars = new char[random.nextInt(128)];
				for (int j = 0; j < chars.length; j++) chars[j] = (char) random.nextInt(65536);
				compare(expected, actual, new String(chars));
			}
		} finally {
			expected.release();
			actual.release();
		}
	}

	private static void compare(ByteBuf expected, ByteBuf actual, String text) {
		expected.clear().writeInt(123).skipBytes(1);
		actual.clear().writeInt(123).skipBytes(1);
		Utf8String.write(expected, text, text.length());
		assertTrue(PacketUtf8.tryWrite(actual, text, text.length()));
		assertEquals(expected.writerIndex(), actual.writerIndex());
		assertEquals(1, actual.readerIndex());
		assertEquals(expected, actual);
	}

	@Test
	void writesThroughVanillaWrappersAndPreservesSliceBoundaries() {
		ByteBuf storage = Unpooled.buffer(32).writeZero(32);
		ByteBuf expected = Unpooled.buffer();
		try {
			ByteBuf slice = storage.slice(7, 10);
			compare(expected, new FriendlyByteBuf(slice), "hello");
			compare(expected, new RegistryFriendlyByteBuf(slice, null), "world");
			assertEquals(0, storage.getByte(6));
			assertEquals(0, storage.getByte(17));
			assertEquals(32, storage.writerIndex());
		} finally {
			storage.release();
			expected.release();
		}
	}

	@Test
	void fallbackLeavesTheBufferAndVanillaErrorsAlone() {
		ByteBuf buffer = Unpooled.buffer(6, 6).writeInt(123);
		try {
			assertFalse(PacketUtf8.tryWrite(buffer, "too big", 3));
			assertFalse(PacketUtf8.tryWrite(buffer, "é", 1)); // does not fit with its prefix
			assertFalse(PacketUtf8.tryWrite(buffer.asReadOnly(), "x", 1));
			assertFalse(PacketUtf8.tryWrite(buffer, new StringBuilder("x"), 1));
			assertFalse(PacketUtf8.tryWrite(buffer, "", -1));
			assertThrows(EncoderException.class, () -> write(buffer, "too big", 3));
			assertEquals(4, buffer.writerIndex());
			assertEquals(123, buffer.getInt(0));
			assertTrue(PacketUtf8.tryWrite(buffer, "a", 1));
			assertEquals(6, buffer.writerIndex());
		} finally {
			buffer.release();
		}
	}

	@Test
	void replaySnapshotDoesNotAskTheAllocatorForAScratchBufferPerString() {
		var destination = new UnpooledHeapByteBuf(UnpooledByteBufAllocator.DEFAULT, 65536, 65536) {
			int allocatorRequests;

			@Override
			public ByteBufAllocator alloc() {
				allocatorRequests++;
				return super.alloc();
			}
		};
		try {
			int before = destination.allocatorRequests;
			for (int i = 0; i < 512; i++) {
				write(destination, "team_" + i, 16);
				write(destination, "Player" + i, 16);
				write(destination, "§aGreen ⭐", 64);
			}
			assertEquals(before, destination.allocatorRequests);
		} finally {
			destination.release();
		}
	}
}
