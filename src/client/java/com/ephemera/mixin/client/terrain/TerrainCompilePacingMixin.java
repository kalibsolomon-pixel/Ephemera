package com.ephemera.mixin.client.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.terrain.TerrainUploadQueue;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.level.SectionUpdateRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents synchronous render-thread chunk rebuild storms under vanilla's default
 * {@code PrioritizeChunkUpdates.NEARBY}. Non-player updates (flowing water/lava, redstone, crop
 * ticks, light propagation) offload to chunk builder workers instead of stalling the render thread,
 * while player block edits compile synchronously within a refresh-aware per-frame guard (always at
 * least the first one). Mining at a section corner dirties up to 8 sections; compiling them all in
 * the same frame avoids 1-3 frames of see-through void holes, and non-player streaming cannot
 * exhaust the player guard.
 */
@Mixin(LevelRenderer.class)
abstract class TerrainCompilePacingMixin {
    // Fallback window for when the frame pacing runtime mixins fail to apply entirely and
    // frameSequence never advances (it advances once per frame unconditionally when they do):
    // one sync-compile guard per >= 3 ms instead of per call, so multiple compileSections
    // invocations within one frame can no longer each spend a fresh synchronous budget.
    @Unique private static final long EPHEMERA_MIN_WINDOW_NS = 3_000_000L;
    @Unique private int ephemera$syncCompilesThisFrame;
    @Unique private long ephemera$compileStartNs;
    // -1 sentinel so the very first call always stamps (frameSequence could legitimately be 0,
    // and System.nanoTime() origins are arbitrary signed values).
    @Unique private long ephemera$stampFrame = -1L;
    @Unique private long ephemera$stampNs;

    @Inject(method = "compileSections", at = @At("HEAD"))
    private void ephemera$resetSyncCompileBudget(CallbackInfo ci) {
        long frame = EphemeraPacerRuntime.budget().frameSequence();
        long now = System.nanoTime();
        if (frame != ephemera$stampFrame || (frame == 0 && now - ephemera$stampNs >= EPHEMERA_MIN_WINDOW_NS)) {
            ephemera$stampFrame = frame;
            ephemera$stampNs = now;
            ephemera$syncCompilesThisFrame = 0;
            ephemera$compileStartNs = now;
        }
    }

    @WrapOperation(
        method = "compileSections",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;compileSync(Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;)V"
        )
    )
    private void ephemera$paceSyncCompile(
        SectionRenderDispatcher.RenderSection section,
        RenderSectionRegion region,
        Operation<Void> original,
        @Local SectionUpdateRenderState updateState
    ) {
        if (!EphemeraCommon.config().framePacerAdaptiveUploadBudget) {
            original.call(section, region);
            return;
        }
        if (!updateState.playerChanged()) {
            section.compileAsync(region);
            return;
        }
        long now = System.nanoTime();
        TerrainUploadQueue.edited(section.getSectionNode(), now);
        // Player edits bypass the shared streaming budget (non-player streaming can exhaust it)
        // and are bounded only by their own per-frame guard.
        if (ephemera$syncCompilesThisFrame == 0 || EphemeraPacerRuntime.budget().allowAdditionalSyncCompile(ephemera$compileStartNs, now)) {
            ephemera$syncCompilesThisFrame++;
            original.call(section, region);
            // Still record the work so later streaming stages see this frame's real cost.
            EphemeraPacerRuntime.budget().recordStreamingWork(now, System.nanoTime());
        } else {
            section.compileAsync(region);
        }
    }
}
