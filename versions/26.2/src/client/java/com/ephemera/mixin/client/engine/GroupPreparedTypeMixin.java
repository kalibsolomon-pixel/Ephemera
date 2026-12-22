package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.RenderTypeGroupResettable;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.List;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Names and floating text switch between a background and their letters, and each switch prepares
 * the same two render types again. Keep the last few while the camera transform and scissor stay
 * the same. Render types whose texture moves with time are always prepared.
 */
@Mixin(RenderTypeFeatureRenderer.Group.class)
abstract class GroupPreparedTypeMixin implements RenderTypeGroupResettable {
	@Unique private static final int EPHEMERA$KEPT = 4;
	@Shadow @Final private List<PreparedRenderType> drawRenderTypes;
	@Unique private final RenderType[] ephemera$types = new RenderType[EPHEMERA$KEPT];
	@Unique private final PreparedRenderType[] ephemera$prepared = new PreparedRenderType[EPHEMERA$KEPT];
	@Unique private final Matrix4f ephemera$modelView = new Matrix4f();
	@Unique private int ephemera$next;

	@Redirect(method = "getOrAddDraw", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/rendertype/RenderType;prepare()Lnet/minecraft/client/renderer/rendertype/PreparedRenderType;"))
	private PreparedRenderType ephemera$prepareOnce(RenderType type) {
		if (drawRenderTypes.isEmpty()) {
			// The group is reused for another frame.
			ephemera$forgetPrepared();
		}
		if (type.state.textureTransform != TextureTransform.DEFAULT_TEXTURING
				|| RenderSystem.getScissorStateForRenderTypeDraws().enabled()) {
			return type.prepare();
		}
		Matrix4f modelView = RenderSystem.getModelViewStack();
		if (!ephemera$modelView.equals(modelView)) {
			ephemera$modelView.set(modelView);
			java.util.Arrays.fill(ephemera$types, null);
		}
		for (int i = 0; i < EPHEMERA$KEPT; i++) {
			if (ephemera$types[i] == type && !ephemera$prepared[i].scissorState().enabled()) return ephemera$prepared[i];
		}
		PreparedRenderType prepared = type.prepare();
		ephemera$types[ephemera$next] = type;
		ephemera$prepared[ephemera$next] = prepared;
		ephemera$next = (ephemera$next + 1) % EPHEMERA$KEPT;
		return prepared;
	}

	@Override
	public void ephemera$forgetPrepared() {
		java.util.Arrays.fill(ephemera$types, null);
		java.util.Arrays.fill(ephemera$prepared, null);
		ephemera$next = 0;
	}
}
