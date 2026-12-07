package com.ephemera.mixin.client.culling;

import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the target section coordinates of a multi-block update packet for targeted occlusion invalidation. */
@Mixin(ClientboundSectionBlocksUpdatePacket.class)
public interface SectionBlocksUpdatePacketAccessor {
	@Accessor("sectionPos")
	SectionPos ephemera$sectionPos();
}
