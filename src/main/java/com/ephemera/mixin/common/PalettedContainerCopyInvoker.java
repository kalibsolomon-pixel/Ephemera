package com.ephemera.mixin.common;

import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Factory invoker for {@code PalettedContainer.<init>(PalettedContainer)} so
 * {@link PalettedContainerFastMixin#copy()} can synchronize copy-on-write snapshots without a
 * MixinExtras {@code @WrapMethod} {@code Operation} closure (~1.6 MB/6 s saved in terrain vista).
 */
@Mixin(PalettedContainer.class)
public interface PalettedContainerCopyInvoker {
	@Invoker("<init>")
	static <T> PalettedContainer<T> ephemera$newCopy(PalettedContainer<T> source) {
		throw new AssertionError();
	}
}
