package com.ephemera.render.model;

import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.rendertype.RenderType;

/** Keeps the model that wraps a single {@link ModelPart}, for as long as the part itself lives. */
public final class SinglePartModel {
	private SinglePartModel() {}

	/** Implemented by {@link ModelPart}. */
	public interface Holder {
		Model.Simple ephemera$singlePartModel(RenderType type);
	}

	public static Model.Simple of(ModelPart part, RenderType type) {
		return (Object) part instanceof Holder holder ? holder.ephemera$singlePartModel(type) : create(part, type);
	}

	/** Not a subclass: only Minecraft's own model classes are drawn in batches. */
	public static Model.Simple create(ModelPart part, RenderType type) {
		return new Model.Simple(part, texture -> type);
	}
}
