package com.ephemera.mixin.client.engine;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import java.util.List;
import net.minecraft.client.renderer.PostPass;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes immutable pass metadata so {@link PostChainDepthMixin} can detect depth-using targets. */
@Mixin(PostPass.class)
public interface PostPassAccessor {
	@Accessor("pipeline")
	RenderPipeline ephemera$pipeline();

	@Accessor("outputTargetId")
	Identifier ephemera$outputTargetId();

	@Accessor("inputs")
	List<PostPass.Input> ephemera$inputs();
}
