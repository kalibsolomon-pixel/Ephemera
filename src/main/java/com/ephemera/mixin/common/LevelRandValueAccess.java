package com.ephemera.mixin.common;

import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Level.class)
public interface LevelRandValueAccess {
	@Accessor("randValue") int ephemera$getRandValue();
	@Accessor("randValue") void ephemera$setRandValue(int value);
}
