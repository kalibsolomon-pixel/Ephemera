package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.FastGuiQuadWriter;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import org.joml.Matrix3x2fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ColoredRectangleRenderState.class)
abstract class ColoredRectangleRenderStateFastWriteMixin {
	@Shadow @Final private Matrix3x2fc pose;
	@Shadow @Final private int x0;
	@Shadow @Final private int y0;
	@Shadow @Final private int x1;
	@Shadow @Final private int y1;
	@Shadow @Final private int col1;
	@Shadow @Final private int col2;

	/**
	 * @author Ephemera
	 * @reason Direct off-heap quad write eliminates 4x Vector2f allocations, CallbackInfo churn,
	 *         and per-vertex BufferBuilder overhead per GUI fill rectangle while preserving exact
	 *         vanilla fallback for non-BufferBuilder consumers.
	 */
	@Overwrite
	public void buildVertices(VertexConsumer consumer) {
		if (FastGuiQuadWriter.writeColoredRect(consumer, this.pose, this.x0, this.y0, this.x1, this.y1,
				this.col1, this.col2)) {
			return;
		}
		consumer.addVertexWith2DPose(this.pose, (float) this.x0, (float) this.y0).setColor(this.col1);
		consumer.addVertexWith2DPose(this.pose, (float) this.x0, (float) this.y1).setColor(this.col2);
		consumer.addVertexWith2DPose(this.pose, (float) this.x1, (float) this.y1).setColor(this.col2);
		consumer.addVertexWith2DPose(this.pose, (float) this.x1, (float) this.y0).setColor(this.col1);
	}
}
