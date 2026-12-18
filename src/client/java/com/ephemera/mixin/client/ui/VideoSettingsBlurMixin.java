package com.ephemera.mixin.client.ui;

import com.ephemera.ui.EphemeraSettingsScreen;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/** Keep the normal GUI blur boundary and target pool. Other screens use their own effect. */
@Mixin(GameRenderer.class)
abstract class VideoSettingsBlurMixin {
	@Unique private static final Identifier EPHEMERA_BLUR = Identifier.fromNamespaceAndPath("ephemera", "video_settings");

	@WrapOperation(method = "processBlurEffect", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/ShaderManager;getPostChain(Lnet/minecraft/resources/Identifier;Ljava/util/Set;)Lnet/minecraft/client/renderer/PostChain;"))
	private PostChain ephemera$videoBlur(ShaderManager shaders, Identifier id, Set<Identifier> targets, Operation<PostChain> original) {
		if (Minecraft.getInstance().gui.screen() instanceof EphemeraSettingsScreen) {
			PostChain blur = shaders.getPostChain(EPHEMERA_BLUR, targets);
			if (blur != null) return blur;
		}
		return original.call(shaders, id, targets);
	}
}
