package com.ephemera.mixin.client.engine;

import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Remappable access to {@code PacketProcessor$ListenerAndPacket} so client packet budgeting works
 * identically in both unobfuscated (26.x) and intermediary-remapped (1.21.11) production builds.
 */
@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
public interface PacketProcessorEntryAccess {
	@Invoker("handle")
	void ephemera$handle();

	@Accessor("packet")
	Packet<?> ephemera$packet();
}
