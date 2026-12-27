package com.ephemera.mixin.client.compat;

import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.ephemera.render.terrain.BobbyDirtyRange;
import com.ephemera.render.terrain.BobbySnapshot;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.Supplier;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Bobby 5.2.15. Keep chunk snapshots, light data, callbacks and replacement timing intact. */
@Pseudo
@Mixin(targets = "de.johni0702.minecraft.bobby.FakeChunkManager", remap = false)
abstract class BobbyFakeChunkManagerMixin {
	@WrapOperation(method = "load(IILnet/minecraft/world/level/chunk/LevelChunk;)V", require = 0,
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;setSectionDirtyWithNeighbors(III)V"))
	private void ephemera$dirtyNewPlanes(ClientLevel level, int x, int y, int z, Operation<Void> original) {
		int first = BobbyDirtyRange.firstY(level.getMinSectionY(), y);
		if (first == y - 1) {
			original.call(level, x, y, z);
		} else {
			level.setSectionRangeDirty(x - 1, first, z - 1, x + 1, y + 1, z + 1);
		}
	}

	@WrapMethod(method = "save(Lnet/minecraft/world/level/chunk/LevelChunk;)Ljava/util/function/Supplier;", require = 0)
	private Supplier<LevelChunk> ephemera$timeSave(LevelChunk chunk, Operation<Supplier<LevelChunk>> original) {
		boolean timed = FrameStallDiagnostics.timingBundle();
		long start = timed ? System.nanoTime() : 0L;
		BobbySnapshot.enter();
		try {
			return original.call(chunk);
		} finally {
			BobbySnapshot.exit();
			if (timed) FrameStallDiagnostics.recordBobbyWork(true, System.nanoTime() - start);
		}
	}

	@WrapMethod(method = "load(IILnet/minecraft/world/level/chunk/LevelChunk;)V", require = 0)
	private void ephemera$timeLoad(int x, int z, LevelChunk chunk, Operation<Void> original) {
		if (!FrameStallDiagnostics.timingBundle()) {
			original.call(x, z, chunk);
			return;
		}
		long start = System.nanoTime();
		original.call(x, z, chunk);
		FrameStallDiagnostics.recordBobbyWork(false, System.nanoTime() - start);
	}
}
