package com.ephemera.mixin.client.engine;

import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TransferReadOnlyTest {
	@Test
	void transferStopsReadsOnlyOnAnOpenChannel() throws Exception {
		var guard = TransferReadOnlyMixin.class.getDeclaredMethod("ephemera$needsReadStop", Connection.class);
		guard.setAccessible(true);
		var mixin = new TransferReadOnlyMixin() {};
		var connection = new Connection(PacketFlow.CLIENTBOUND);
		var channel = new EmbeddedChannel();
		try {
			var field = Connection.class.getDeclaredField("channel");
			field.setAccessible(true);
			field.set(connection, channel);
			assertEquals(true, guard.invoke(mixin, connection));
			channel.close().sync();
			assertEquals(false, guard.invoke(mixin, connection));
		} finally {
			channel.finishAndReleaseAll();
		}
	}
}
