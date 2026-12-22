package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.StillModels;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BlockEntity.class)
abstract class BlockEntityStillMixin implements StillModels.Holder {
	@Unique private StillModels.@Nullable Still ephemera$still;

	@Override
	public StillModels.@Nullable Still ephemera$still() {
		return ephemera$still;
	}

	@Override
	public void ephemera$still(StillModels.@Nullable Still still) {
		ephemera$still = still;
	}
}
