package com.ephemera.mixin.client.fastwrite;

import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Avoids allocating {@code IdentityHashMap} (default 64-slot table), {@code PreparedGroup}, and an
 * entire empty GPU {@code RenderPass} ({@code VulkanRenderPass} / {@code GlRenderPass} +
 * {@code RenderPassDescriptor}) when a particle submit group has zero matching layers in MC 26.2.
 *
 * <p>Preserves {@code this.groups} sequential indexing by pushing one of two immutable empty
 * {@code PreparedGroup} singletons while leaving non-empty groups' {@code IdentityHashMap} capacity
 * (and thus translucent layer draw order) unchanged.
 */
@Mixin(QuadParticleFeatureRenderer.class)
abstract class QuadParticleFeatureRendererFastMixin {
	@Shadow @Final private List<Object> groups;

	@Unique private static final Object EPHEMERA$EMPTY_SOLID;
	@Unique private static final Object EPHEMERA$EMPTY_TRANSLUCENT;

	static {
		Object emptySolid = null;
		Object emptyTranslucent = null;
		try {
			Class<?> pgClass = Class.forName("net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer$PreparedGroup");
			MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(pgClass, MethodHandles.lookup());
			MethodHandle ctor = lookup.findConstructor(pgClass, MethodType.methodType(void.class, Map.class, boolean.class));
			emptySolid = ctor.invoke(Collections.emptyMap(), false);
			emptyTranslucent = ctor.invoke(Collections.emptyMap(), true);
		} catch (Throwable ignored) {
			emptySolid = null;
			emptyTranslucent = null;
		}
		EPHEMERA$EMPTY_SOLID = emptySolid;
		EPHEMERA$EMPTY_TRANSLUCENT = emptyTranslucent;
	}

	@Inject(method = "prepareGroup", at = @At("HEAD"), cancellable = true)
	private void ephemera$skipEmptyParticleGroup(FeatureFrameContext frameContext,
												 List<QuadParticleFeatureRenderer.Submit> submits,
												 boolean strictlyOrdered,
												 CallbackInfo ci) {
		if (EPHEMERA$EMPTY_SOLID == null || submits.isEmpty()) {
			return;
		}
		for (int i = 0, n = submits.size(); i < n; i++) {
			QuadParticleFeatureRenderer.Submit submit = submits.get(i);
			QuadParticleRenderState state = submit.particles();
			if (state.isEmpty()) {
				continue;
			}
			boolean wantTranslucent = submit.translucent();
			for (SingleQuadParticle.Layer layer : state.layers()) {
				if (layer.translucent() == wantTranslucent) {
					// At least one matching layer exists; let vanilla prepare the group.
					return;
				}
			}
		}
		boolean firstTranslucent = submits.getFirst().translucent();
		this.groups.add(firstTranslucent ? EPHEMERA$EMPTY_TRANSLUCENT : EPHEMERA$EMPTY_SOLID);
		ci.cancel();
	}

	@Inject(method = "executeGroup", at = @At("HEAD"), cancellable = true)
	private void ephemera$skipEmptyRenderPass(FeatureFrameContext frameContext, int groupIndex,
											  List<QuadParticleFeatureRenderer.Submit> submits,
											  boolean strictlyOrdered, CallbackInfo ci) {
		if (EPHEMERA$EMPTY_SOLID == null) {
			return;
		}
		Object group = this.groups.get(groupIndex);
		if (group == EPHEMERA$EMPTY_SOLID || group == EPHEMERA$EMPTY_TRANSLUCENT) {
			ci.cancel();
		}
	}
}
