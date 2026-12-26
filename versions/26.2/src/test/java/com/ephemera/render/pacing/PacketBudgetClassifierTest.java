package com.ephemera.render.pacing;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheCenterPacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheRadiusPacket;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class PacketBudgetClassifierTest {
	@Test
	void classifiesChunkCacheAndBatchTerminatorPackets() throws Exception {
		assertEquals(PacketBudgetClassifier.PKT_EXEMPT,
			PacketBudgetClassifier.classify(new ClientboundChunkBatchFinishedPacket(1), false));
		assertEquals(PacketBudgetClassifier.PKT_EXEMPT,
			PacketBudgetClassifier.classify(new ClientboundChunkBatchFinishedPacket(1), true));

		assertEquals(PacketBudgetClassifier.PKT_HEAVY,
			PacketBudgetClassifier.classify(new ClientboundSetChunkCacheCenterPacket(0, 0), false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY,
			PacketBudgetClassifier.classify(new ClientboundSetChunkCacheCenterPacket(0, 0), true));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY,
			PacketBudgetClassifier.classify(new ClientboundSetChunkCacheRadiusPacket(12), false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY,
			PacketBudgetClassifier.classify(new ClientboundSetChunkCacheRadiusPacket(12), true));

		assertEquals(PacketBudgetClassifier.PKT_LIGHT,
			PacketBudgetClassifier.classify(new ClientboundKeepAlivePacket(1L), false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY,
			PacketBudgetClassifier.classify(null, false));
	}

	@Test
	void classifiesBundlePacketsBySubPacketsAndSizeBound() throws Exception {
		Packet<? super ClientGamePacketListener> lightPkt = new ClientboundKeepAlivePacket(1L);
		Packet<ClientGamePacketListener> forgetChunk = allocate(ClientboundForgetLevelChunkPacket.class);
		Packet<ClientGamePacketListener> cacheCenter = new ClientboundSetChunkCacheCenterPacket(4, -2);
		Packet<ClientGamePacketListener> addEntity = allocate(ClientboundAddEntityPacket.class);

		// Small light combat/gameplay bundle stays LIGHT so PvP hits/knockback stay atomic in the tail.
		var lightBundle = new ClientboundBundlePacket(List.of(lightPkt, lightPkt));
		assertEquals(PacketBudgetClassifier.PKT_LIGHT, PacketBudgetClassifier.classify(lightBundle, false));
		assertEquals(PacketBudgetClassifier.PKT_LIGHT, PacketBudgetClassifier.classify(lightBundle, true));

		// Bundle containing chunk unload or cache-center shift is HEAVY on both tick and non-tick frames.
		var forgetBundle = new ClientboundBundlePacket(List.of(lightPkt, forgetChunk));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(forgetBundle, false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(forgetBundle, true));

		var centerBundle = new ClientboundBundlePacket(List.of(lightPkt, cacheCenter));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(centerBundle, false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(centerBundle, true));

		// Bundle containing entity spawn yields between ticks but stays light on simulation ticks.
		var spawnBundle = new ClientboundBundlePacket(List.of(lightPkt, addEntity));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(spawnBundle, false));
		assertEquals(PacketBudgetClassifier.PKT_LIGHT, PacketBudgetClassifier.classify(spawnBundle, true));

		// Large bundle (>= 64 sub-packets) is conservatively classified HEAVY.
		List<Packet<? super ClientGamePacketListener>> huge = new ArrayList<>();
		for (int i = 0; i < PacketBudgetClassifier.MAX_LIGHT_BUNDLE_SUBPACKETS; i++) {
			huge.add(lightPkt);
		}
		var hugeBundle = new ClientboundBundlePacket(huge);
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(hugeBundle, false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(hugeBundle, true));
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) throws Exception {
		Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Object unsafe = f.get(null);
		return (T) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type);
	}
}
