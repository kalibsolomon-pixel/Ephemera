package com.ephemera.mixin.client.model;

import java.util.List;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.multipart.MultiPartModel;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MultiPartModel.class)
public interface MultiPartChildrenAccessor {
	@Accessor("models")
	@Nullable List<BlockStateModel> ephemera$children();
}
