package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkSnapshot;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LevelChunk.class)
abstract class LocalChunkImportMixin {
	// Preserve the enclosing heightmap, block entity and post-load code on every version.
	@Redirect(method = "replaceWithPacketData", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;read(Lnet/minecraft/network/FriendlyByteBuf;)V"))
	private void ephemera$import(LevelChunkSection section, FriendlyByteBuf buffer) {
		if (buffer instanceof LocalChunkSnapshot.Reader reader && reader.readSection((LevelChunk) (Object) this, section)) return;
		section.read(buffer);
	}
}
