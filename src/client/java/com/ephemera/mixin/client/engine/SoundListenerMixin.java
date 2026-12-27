package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import net.minecraft.client.Camera;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SoundEngine.class)
abstract class SoundListenerMixin {
    /** 250 Hz cap (4 ms) for small continuous camera turns; large jumps and snap turns bypass immediately. */
    @Unique private static final long EPHEMERA$MIN_UPDATE_NS = 4_000_000L;
    @Unique private static final double EPHEMERA$TELEPORT_DIST_SQ = 1.0;
    @Unique private static final float EPHEMERA$SNAP_TURN_COS = 0.85f;

    @Unique private Vec3 ephemera$position;
    @Unique private final Vector3f ephemera$forward = new Vector3f();
    @Unique private final Vector3f ephemera$up = new Vector3f();
    @Unique private long ephemera$lastUpdateNs;
    @Unique private long ephemera$updateStartNs;

    @Inject(method = "updateSource", at = @At(value = "NEW", target = "com/mojang/blaze3d/audio/ListenerTransform"), cancellable = true)
    private void ephemera$checkTransform(Camera camera, CallbackInfo ci) {
        if (!EphemeraCommon.config().engineSoundListenerThrottle) {
            ephemera$position = null;
            ephemera$lastUpdateNs = 0L;
            ephemera$updateStartNs = FrameStallDiagnostics.isEnabled() ? System.nanoTime() : 0L;
            return;
        }
        var position = camera.position();
        var forward = camera.forwardVector();
        var up = camera.upVector();
        if (position.equals(ephemera$position)
                && ephemera$forward.equals(forward.x(), forward.y(), forward.z())
                && ephemera$up.equals(up.x(), up.y(), up.z())) {
            ephemera$updateStartNs = 0L;
            ci.cancel();
            return;
        }
        long nowNs = System.nanoTime();
        if (ephemera$position != null
                && (nowNs - ephemera$lastUpdateNs) < EPHEMERA$MIN_UPDATE_NS
                && position.distanceToSqr(ephemera$position) < EPHEMERA$TELEPORT_DIST_SQ
                && (ephemera$forward.x * forward.x() + ephemera$forward.y * forward.y() + ephemera$forward.z * forward.z()) >= EPHEMERA$SNAP_TURN_COS
                && (ephemera$up.x * up.x() + ephemera$up.y * up.y() + ephemera$up.z * up.z()) >= EPHEMERA$SNAP_TURN_COS) {
            ephemera$updateStartNs = 0L;
            ci.cancel();
            return;
        }
        ephemera$position = position;
        ephemera$forward.set(forward);
        ephemera$up.set(up);
        ephemera$lastUpdateNs = nowNs;
        ephemera$updateStartNs = FrameStallDiagnostics.isEnabled() ? nowNs : 0L;
    }

    @Inject(method = "updateSource", at = @At("RETURN"))
    private void ephemera$endUpdateSource(Camera camera, CallbackInfo ci) {
        long start = ephemera$updateStartNs;
        if (start != 0L) {
            ephemera$updateStartNs = 0L;
            FrameStallDiagnostics.addSoundNs(System.nanoTime() - start);
        }
    }

    @Inject(method = {"loadLibrary", "stopAll", "destroy"}, at = @At("HEAD"))
    private void ephemera$resetTransform(CallbackInfo ci) {
        ephemera$position = null;
        ephemera$lastUpdateNs = 0L;
        ephemera$updateStartNs = 0L;
    }
}
