package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.TextureSetupCache;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Objects;
import net.minecraft.client.gui.render.TextureSetup;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Caches immutable {@link TextureSetup} records produced by {@code singleTexture} and
 * {@code singleTextureWithLightmap} (measured at ~509 MB / 25s = 5.0% of all Render-thread
 * heap allocation in JFR).
 *
 * <p>Uses {@link WrapOperation} on the {@code NEW TextureSetup} call site (never {@code @Overwrite})
 * so mods like Polytone that modify {@code GameRenderer.lightmap()} inside
 * {@code singleTextureWithLightmap} continue to inject cleanly and their custom lightmap texture
 * view is automatically respected as part of the cache key.
 */
@Mixin(TextureSetup.class)
abstract class TextureSetupCacheMixin {
	@Shadow @Final private GpuTextureView texure0;
	@Shadow @Final private GpuTextureView texure1;
	@Shadow @Final private GpuTextureView texure2;
	@Shadow @Final private GpuSampler sampler0;
	@Shadow @Final private GpuSampler sampler1;
	@Shadow @Final private GpuSampler sampler2;

	@Unique private int ephemera$cachedHash;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$precomputeHash(CallbackInfo ci) {
		int h = Objects.hashCode(this.texure0);
		h = 31 * h + Objects.hashCode(this.texure1);
		h = 31 * h + Objects.hashCode(this.texure2);
		h = 31 * h + Objects.hashCode(this.sampler0);
		h = 31 * h + Objects.hashCode(this.sampler1);
		h = 31 * h + Objects.hashCode(this.sampler2);
		this.ephemera$cachedHash = h;
	}

	/**
	 * @author Ephemera
	 * @reason Precomputed record hash avoids invokedynamic ObjectMethods hashing of 6 fields on every
	 *         {@code GuiElementOrder.compare} -> {@code TextureSetup.getSortKey()} call.
	 */
	@Overwrite
	public final int hashCode() {
		return this.ephemera$cachedHash;
	}

	/**
	 * @author Ephemera
	 * @reason Identity fast-path + cached-hash early reject avoids invokedynamic ObjectMethods overhead
	 *         in {@code GuiRenderer.addElementToMesh} (where cached {@code TextureSetup}s match by identity).
	 */
	@Overwrite
	public final boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof TextureSetup other)) {
			return false;
		}
		TextureSetupCacheMixin otherMixin = (TextureSetupCacheMixin) (Object) other;
		return this.ephemera$cachedHash == otherMixin.ephemera$cachedHash
			&& Objects.equals(this.texure0, otherMixin.texure0)
			&& Objects.equals(this.sampler0, otherMixin.sampler0)
			&& Objects.equals(this.texure2, otherMixin.texure2)
			&& Objects.equals(this.sampler2, otherMixin.sampler2)
			&& Objects.equals(this.texure1, otherMixin.texure1)
			&& Objects.equals(this.sampler1, otherMixin.sampler1);
	}
	@WrapOperation(
		method = "singleTextureWithLightmap(Lcom/mojang/blaze3d/textures/GpuTextureView;Lcom/mojang/blaze3d/textures/GpuSampler;)Lnet/minecraft/client/gui/render/TextureSetup;",
		at = @At(
			value = "NEW",
			target = "(Lcom/mojang/blaze3d/textures/GpuTextureView;Lcom/mojang/blaze3d/textures/GpuTextureView;Lcom/mojang/blaze3d/textures/GpuTextureView;Lcom/mojang/blaze3d/textures/GpuSampler;Lcom/mojang/blaze3d/textures/GpuSampler;Lcom/mojang/blaze3d/textures/GpuSampler;)Lnet/minecraft/client/gui/render/TextureSetup;"
		)
	)
	private static TextureSetup ephemera$cacheSingleWithLightmap(
		GpuTextureView tex0,
		GpuTextureView tex1,
		GpuTextureView tex2,
		GpuSampler sampler0,
		GpuSampler sampler1,
		GpuSampler sampler2,
		Operation<TextureSetup> original
	) {
		if (tex1 == null && sampler1 == null && RenderSystem.isOnRenderThread()) {
			return TextureSetupCache.getOrCreateWithLightmap(tex0, sampler0, tex2, sampler2);
		}
		return original.call(tex0, tex1, tex2, sampler0, sampler1, sampler2);
	}

	@WrapOperation(
		method = "singleTexture(Lcom/mojang/blaze3d/textures/GpuTextureView;Lcom/mojang/blaze3d/textures/GpuSampler;)Lnet/minecraft/client/gui/render/TextureSetup;",
		at = @At(
			value = "NEW",
			target = "(Lcom/mojang/blaze3d/textures/GpuTextureView;Lcom/mojang/blaze3d/textures/GpuTextureView;Lcom/mojang/blaze3d/textures/GpuTextureView;Lcom/mojang/blaze3d/textures/GpuSampler;Lcom/mojang/blaze3d/textures/GpuSampler;Lcom/mojang/blaze3d/textures/GpuSampler;)Lnet/minecraft/client/gui/render/TextureSetup;"
		)
	)
	private static TextureSetup ephemera$cacheSingle(
		GpuTextureView tex0,
		GpuTextureView tex1,
		GpuTextureView tex2,
		GpuSampler sampler0,
		GpuSampler sampler1,
		GpuSampler sampler2,
		Operation<TextureSetup> original
	) {
		if (tex1 == null && tex2 == null && sampler1 == null && sampler2 == null && RenderSystem.isOnRenderThread()) {
			return TextureSetupCache.getOrCreateSingle(tex0, sampler0);
		}
		return original.call(tex0, tex1, tex2, sampler0, sampler1, sampler2);
	}
}
