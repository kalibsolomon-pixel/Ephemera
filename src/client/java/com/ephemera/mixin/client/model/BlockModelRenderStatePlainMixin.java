package com.ephemera.mixin.client.model;

import com.ephemera.render.model.PlainBlockModel;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Collection;
import java.util.List;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lets a state point at a shared {@link PlainBlockModel} instead of holding and copying a list. */
@Mixin(BlockModelRenderState.class)
abstract class BlockModelRenderStatePlainMixin implements PlainBlockModel.Target {
	@Shadow private @Nullable List<BlockStateModelPart> modelParts;
	@Unique private PlainBlockModel.@Nullable Parts ephemera$parts;

	@Shadow
	public abstract List<BlockStateModelPart> setupModel(Matrix4fc transformation, boolean hasTranslucency);

	@Override
	public void ephemera$showPlain(Matrix4fc transformation, PlainBlockModel model) {
		PlainBlockModel.Parts parts = this.ephemera$parts;
		if (parts == null) {
			parts = this.ephemera$parts = new PlainBlockModel.Parts();
		}
		this.modelParts = parts;
		this.setupModel(transformation, model.translucent);
		parts.show(model);
	}

	@Inject(method = "clear", at = @At("HEAD"))
	private void ephemera$release(CallbackInfo ci) {
		if (this.ephemera$parts != null) this.ephemera$parts.clear();
	}

	@Redirect(
		method = "submitModel",
		at = @At(value = "NEW", target = "(Ljava/util/Collection;)Lit/unimi/dsi/fastutil/objects/ObjectArrayList;")
	)
	private ObjectArrayList<BlockStateModelPart> ephemera$submitShared(Collection<BlockStateModelPart> parts) {
		if (parts instanceof PlainBlockModel.Parts shown) {
			PlainBlockModel model = shown.model();
			if (model != null) {
				return model.submitted;
			}
		}
		return new ObjectArrayList<>(parts);
	}
}
