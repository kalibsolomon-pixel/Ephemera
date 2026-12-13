package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.BubbleColumnAmbientSoundHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Avoid the block stream on ordinary dry ticks. Leave all sound transitions to Minecraft. */
@Mixin(BubbleColumnAmbientSoundHandler.class)
abstract class BubbleColumnSoundMixin {
	@Shadow @Final private LocalPlayer player;
	@Shadow private boolean firstTick;
	@Shadow private boolean wasInBubbleColumn;
	@Unique private final BlockPos.MutableBlockPos ephemera$cursor = new BlockPos.MutableBlockPos();

	@Inject(method = "tick", at = @At("HEAD"), cancellable = true)
	private void ephemera$skipEmptySpace(CallbackInfo ci) {
		if (firstTick || wasInBubbleColumn || !EphemeraCommon.config().engineIdleShortCircuits) return;
		AABB box = player.getBoundingBox();
		// Vanilla contracts Y by 0.4 per side, then all axes by 1e-6. Avoid
		// poses where that could invert a dimension of the sound probe.
		double w = box.getXsize(), h = box.getYsize(), d = box.getZsize();
		if (!(w >= 0.01 && w <= 1 && h >= 0.81 && h <= 2 && d >= 0.01 && d <= 1)) return;
		Level level = player.level();
		int x0 = Mth.floor(box.minX), x1 = Mth.floor(box.maxX);
		int y0 = Mth.floor(box.minY), y1 = Mth.floor(box.maxY);
		int z0 = Mth.floor(box.minZ), z1 = Mth.floor(box.maxZ);
		var chunks = level.getChunkSource();
		for (int cz = z0 >> 4; cz <= (z1 >> 4); cz++) {
			for (int cx = x0 >> 4; cx <= (x1 >> 4); cx++) {
				if (!chunks.hasChunk(cx, cz)) return;
			}
		}
		for (int z = z0; z <= z1; z++) {
			for (int y = y0; y <= y1; y++) {
				for (int x = x0; x <= x1; x++) {
					if (!level.getBlockState(ephemera$cursor.set(x, y, z)).isAir()) return;
				}
			}
		}
		ci.cancel();
	}
}
