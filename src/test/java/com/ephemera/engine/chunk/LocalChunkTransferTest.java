package com.ephemera.engine.chunk;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.flush.FlushConsolidationHandler;
import net.minecraft.SharedConstants;
import net.minecraft.core.IdMapper;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.LocalFrameEncoder;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LocalChunkTransferTest {
	@BeforeAll
	static void bootstrap() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@Test
	void onlyUnpublishedIntegratedMemoryConnectionCanOptIn() {
		for (int bits = 0; bits < 16; bits++) {
			assertEquals(bits == 5, LocalChunkTransfer.privateLocal((bits & 1) != 0, (bits & 2) != 0,
				(bits & 4) != 0, (bits & 8) != 0));
		}
	}

	@Test
	void foreignHooksIncludingBufferAccessorsFailClosed() {
		assertFalse(LocalChunkTransfer.trustedMixin(null));
		assertFalse(LocalChunkTransfer.trustedMixin("other.mod.PacketAccessor"));
		assertFalse(LocalChunkTransfer.trustedMixin("com.ephemeraOther.PacketAccessor"));
		assertTrue(LocalChunkTransfer.trustedMixin("com.ephemera.mixin.common.LocalChunkPacketDataMixin"));
	}

	@Test
	void metadataAndDirectConsumptionDoNotAllocatePacketBytes() {
		var bytes = new LocalChunkSnapshot.LazyBytes(37, () -> fail("unexpected byte access"));
		FriendlyByteBuf reader = new FriendlyByteBuf(bytes);
		assertEquals(37, reader.readableBytes());
		assertEquals(37, reader.maxCapacity());
		reader.readerIndex(18);
		assertEquals(19, reader.readableBytes());
		reader.readerIndex(37);
		assertFalse(reader.isReadable());
		assertThrows(IndexOutOfBoundsException.class, () -> reader.readerIndex(38));
	}

	@Test
	void interceptionAfterDirectImportsStartsAtExactRemainingOffset() {
		byte[] packet = {9, 8, 7, 6, 5, 4, 3, 2, 1};
		AtomicInteger copies = new AtomicInteger();
		var bytes = new LocalChunkSnapshot.LazyBytes(packet.length, () -> {
			copies.incrementAndGet();
			return packet;
		});
		FriendlyByteBuf reader = new FriendlyByteBuf(bytes);
		reader.readerIndex(3);
		assertEquals(0, copies.get());
		assertEquals(0x06050403, reader.readInt());
		assertEquals(2, reader.readUnsignedByte());
		assertEquals(1, reader.readByte());
		assertEquals(1, copies.get());
		assertSame(packet, reader.array());
		reader.setByte(0, 123);
		assertEquals(123, packet[0]);
		assertThrows(IndexOutOfBoundsException.class, reader::readByte);
		assertTrue(reader.release());
	}

	@Test
	void wholePayloadCanBeCopiedOrSlicedWithoutChangingReaderIndex() {
		byte[] data = new byte[16384];
		for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 31);
		var source = new LocalChunkSnapshot.LazyBytes(data.length, () -> data);
		byte[] encoded = new byte[data.length];
		source.getBytes(0, encoded);
		assertArrayEquals(data, encoded);
		assertEquals(0, source.readerIndex());
		assertEquals(source.getInt(4080), source.slice(4080, 16).readInt());
		assertTrue(source.release());
	}

	@Test
	void singletonRecreationIsIsolatedWhenWireReadReusesItsPalette() {
		var ids = new IdMapper<String>();
		ids.add("before");
		ids.add("after");
		var strategy = Strategy.createForBlockStates(ids);
		var server = new PalettedContainer<>("before", strategy);
		var packet = server.recreate();
		var client = packet.recreate();
		var incoming = new PalettedContainer<>("after", strategy);
		var bytes = new FriendlyByteBuf(Unpooled.buffer());
		try {
			incoming.write(bytes);
			server.read(bytes);
			assertEquals("after", server.get(0, 0, 0));
			assertEquals("before", packet.get(0, 0, 0));
			client.set(2, 3, 4, "after");
			assertEquals("before", packet.get(2, 3, 4));
			assertEquals("after", client.get(2, 3, 4));
		} finally {
			bytes.release();
		}
	}

	@Test
	void acceptsBothVanillaMemoryPipelinesIncludingNettyFlowControl() {
		for (PacketFlow flow : PacketFlow.values()) {
			EmbeddedChannel channel = new EmbeddedChannel();
			try {
				Connection.configureInMemoryPipeline(channel.pipeline(), flow);
				new Connection(flow).configurePacketHandler(channel.pipeline());
				assertTrue(LocalChunkTransfer.vanillaPipeline(channel.pipeline()), channel.pipeline().toString());
			} finally {
				channel.finishAndReleaseAll();
			}
		}
	}

	@Test
	void localFramePassesPacketObjectsInOrderAndForeignHandlersDisableBypass() {
		EmbeddedChannel channel = new EmbeddedChannel(new LocalFrameEncoder());
		try {
			assertTrue(LocalChunkTransfer.vanillaPipeline(channel.pipeline()));
			Object a = new Object(), b = new Object();
			assertTrue(channel.writeOutbound(a, b));
			assertSame(a, channel.readOutbound());
			assertSame(b, channel.readOutbound());
			channel.pipeline().addLast("mod_codec", new ChannelOutboundHandlerAdapter());
			assertFalse(LocalChunkTransfer.vanillaPipeline(channel.pipeline()));
			assertFalse(LocalChunkTransfer.capturing());
			assertNull(LocalChunkTransfer.capture(null));
		} finally {
			channel.finishAndReleaseAll();
		}
	}

	@Test
	void acceptsEphemeraFlushHandlerAndRejectsForeignFlushHandlers() {
		EmbeddedChannel channel = new EmbeddedChannel(new LocalFrameEncoder());
		try {
			channel.pipeline().addFirst("ephemera_flush", new FlushConsolidationHandler(256, false));
			assertTrue(LocalChunkTransfer.vanillaPipeline(channel.pipeline()),
				"ephemera_flush must not disable LocalChunkTransfer");
			channel.pipeline().remove("ephemera_flush");
			channel.pipeline().addFirst("foreign_flush", new FlushConsolidationHandler(256, false));
			assertFalse(LocalChunkTransfer.vanillaPipeline(channel.pipeline()),
				"foreign flush handlers must still fail closed");
		} finally {
			channel.finishAndReleaseAll();
		}
	}
}
