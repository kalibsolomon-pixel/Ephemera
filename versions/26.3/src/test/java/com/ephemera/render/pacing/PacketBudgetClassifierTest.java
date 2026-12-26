package com.ephemera.render.pacing;

import java.lang.reflect.Field;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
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

	@Test
	void conservativelyClassifiesOneShotMalformedAndNestedBundlesWithoutConsumingSingleUseIterables() throws Exception {
		Packet<? super ClientGamePacketListener> lightPkt = new ClientboundKeepAlivePacket(1L);

		// 1. Mod-supplied single-use Iterable (not a Collection) must NOT be consumed during classification.
		AtomicInteger iteratorCalls = new AtomicInteger();
		Iterable<Packet<? super ClientGamePacketListener>> oneShot = () -> {
			iteratorCalls.incrementAndGet();
			return List.<Packet<? super ClientGamePacketListener>>of(lightPkt).iterator();
		};
		var oneShotBundle = new ClientboundBundlePacket(oneShot);
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(oneShotBundle, false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(oneShotBundle, true));
		assertEquals(0, iteratorCalls.get(), "classifier must never consume non-Collection Iterable");

		// 2. Collection containing a null entry is treated conservatively as HEAVY.
		List<Packet<? super ClientGamePacketListener>> withNull = Arrays.asList(lightPkt, null);
		var nullEntryBundle = new ClientboundBundlePacket(withNull);
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(nullEntryBundle, false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(nullEntryBundle, true));

		// 3. Collection whose size() under-reports still hits the 64-entry inspection cap.
		List<Packet<? super ClientGamePacketListener>> backing = new ArrayList<>();
		for (int i = 0; i < PacketBudgetClassifier.MAX_LIGHT_BUNDLE_SUBPACKETS + 5; i++) {
			backing.add(lightPkt);
		}
		var lyingSizeCollection = new AbstractCollection<Packet<? super ClientGamePacketListener>>() {
			@Override public Iterator<Packet<? super ClientGamePacketListener>> iterator() { return backing.iterator(); }
			@Override public int size() { return 1; }
		};
		var lyingBundle = new ClientboundBundlePacket(lyingSizeCollection);
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(lyingBundle, false));

		// 4. Nested BundlePacket is conservatively HEAVY.
		var innerBundle = new ClientboundBundlePacket(List.of(lightPkt));
		var nestedBundle = new ClientboundBundlePacket(List.of(innerBundle));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(nestedBundle, false));
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(nestedBundle, true));

		// 5. Malformed BundlePacket with null subPackets iterable is conservatively HEAVY (no NPE).
		var nullSubBundle = allocate(ClientboundBundlePacket.class);
		assertEquals(PacketBudgetClassifier.PKT_HEAVY, PacketBudgetClassifier.classify(nullSubBundle, false));
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) throws Exception {
		Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Object unsafe = f.get(null);
		return (T) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type);
	}
}
