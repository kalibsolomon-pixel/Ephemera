package com.ephemera.mixin.client.model;

import com.ephemera.render.model.SinglePartModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ModelPart.class)
abstract class ModelPartKeptModelMixin implements SinglePartModel.Holder {
	@Unique private Model.@Nullable Simple ephemera$model;
	@Unique private @Nullable RenderType ephemera$modelType;

	@Override
	public Model.Simple ephemera$singlePartModel(RenderType type) {
		Model.Simple model = this.ephemera$model;
		if (model == null || this.ephemera$modelType != type) {
			this.ephemera$model = model = SinglePartModel.create((ModelPart) (Object) this, type);
			this.ephemera$modelType = type;
		}
		return model;
	}
}
