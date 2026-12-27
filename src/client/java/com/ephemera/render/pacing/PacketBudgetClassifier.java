package com.ephemera.render.pacing;

import java.util.Collection;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheCenterPacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheRadiusPacket;

/**
 * Classifies clientbound packets for {@code PacketProcessorBudgetMixin}'s post-deadline yield
 * decision while preserving strict FIFO ordering and {@link BundlePacket} atomicity.
 */
public final class PacketBudgetClassifier {
	public static final int PKT_LIGHT = 0;
	public static final int PKT_HEAVY = 1;
	public static final int PKT_EXEMPT = 2;

	/** Maximum sub-packets inspected inside a bundle before conservatively treating it as heavy. */
	public static final int MAX_LIGHT_BUNDLE_SUBPACKETS = 64;

	private PacketBudgetClassifier() {}

	public static int classify(Packet<?> packet, boolean tick) {
		if (packet == null) {
			return PKT_HEAVY;
		}
		// Never defer an immediately-ready chunk batch terminator past the frame boundary:
		// acknowledging it promptly prevents artificial inflation of server chunk-batch timing
		// while preserving strict FIFO ordering.
		if (packet instanceof ClientboundChunkBatchFinishedPacket) {
			return PKT_EXEMPT;
		}
		return isHeavyPacket(packet, tick) ? PKT_HEAVY : PKT_LIGHT;
	}

	private static boolean isHeavyPacket(Packet<?> packet, boolean tick) {
		if (isHeavySinglePacket(packet, tick)) {
			return true;
		}
		if (packet instanceof BundlePacket<?> bundle) {
			Iterable<? extends Packet<?>> subPackets = bundle.subPackets();
			if (!(subPackets instanceof Collection<?> col)) {
				// Non-Collection Iterables (e.g., mod-supplied single-use stream iterators) or null
				// must not be consumed before vanilla handles the bundle; classify conservatively as heavy.
				return true;
			}
			if (col.size() >= MAX_LIGHT_BUNDLE_SUBPACKETS) {
				return true;
			}
			int inspected = 0;
			for (Object entry : col) {
				if (!(entry instanceof Packet<?> sub)) {
					// Malformed or null entry: treat conservatively as heavy.
					return true;
				}
				if (isHeavySinglePacket(sub, tick) || sub instanceof BundlePacket<?>) {
					return true;
				}
				if (++inspected >= MAX_LIGHT_BUNDLE_SUBPACKETS) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isHeavySinglePacket(Packet<?> packet, boolean tick) {
		// Spawn waves are expensive, but retain vanilla entity ordering on simulation ticks.
		// Chunk cache center/radius updates trigger bulk chunk unloads (and Bobby/replay hooks).
		return (!tick && packet instanceof ClientboundAddEntityPacket)
			|| packet instanceof ClientboundLevelChunkWithLightPacket
			|| packet instanceof ClientboundLightUpdatePacket
			|| packet instanceof ClientboundForgetLevelChunkPacket
			|| packet instanceof ClientboundChunksBiomesPacket
			|| packet instanceof ClientboundSectionBlocksUpdatePacket
			|| packet instanceof ClientboundSetChunkCacheCenterPacket
			|| packet instanceof ClientboundSetChunkCacheRadiusPacket;
	}
}
