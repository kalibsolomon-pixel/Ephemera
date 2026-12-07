package com.ephemera.mixin.client.culling;

import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Version-independent access to chunk coordinates on {@link ClientboundLevelChunkWithLightPacket} (class in 26.2, record in 26.3). */
@Mixin(ClientboundLevelChunkWithLightPacket.class)
public interface LevelChunkWithLightPacketAccessor {
	@Accessor("x")
	int ephemera$x();

	@Accessor("z")
	int ephemera$z();
}
