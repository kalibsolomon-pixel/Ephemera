package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.FastGuiQuadWriter;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import org.joml.Matrix3x2fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(BlitRenderState.class)
abstract class BlitRenderStateFastWriteMixin {
	@Shadow @Final private Matrix3x2fc pose;
	@Shadow @Final private int x0;
	@Shadow @Final private int y0;
	@Shadow @Final private int x1;
	@Shadow @Final private int y1;
	@Shadow @Final private float u0;
	@Shadow @Final private float u1;
	@Shadow @Final private float v0;
	@Shadow @Final private float v1;
	@Shadow @Final private int color;

	/**
	 * @author Ephemera
	 * @reason Direct off-heap quad write eliminates 4x Vector2f allocations, CallbackInfo churn,
	 *         16 virtual calls, and 4x BufferBuilder.endLastVertex per GUI blit while falling back
	 *         identically to vanilla for non-BufferBuilder consumers.
	 */
	@Overwrite
	public void buildVertices(VertexConsumer consumer) {
		if (FastGuiQuadWriter.writeBlit(consumer, this.pose, this.x0, this.y0, this.x1, this.y1,
				this.u0, this.u1, this.v0, this.v1, this.color)) {
			return;
		}
		consumer.addVertexWith2DPose(this.pose, (float) this.x0, (float) this.y0).setUv(this.u0, this.v0).setColor(this.color);
		consumer.addVertexWith2DPose(this.pose, (float) this.x0, (float) this.y1).setUv(this.u0, this.v1).setColor(this.color);
		consumer.addVertexWith2DPose(this.pose, (float) this.x1, (float) this.y1).setUv(this.u1, this.v1).setColor(this.color);
		consumer.addVertexWith2DPose(this.pose, (float) this.x1, (float) this.y0).setUv(this.u1, this.v0).setColor(this.color);
	}
}
