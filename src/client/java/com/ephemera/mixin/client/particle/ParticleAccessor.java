package com.ephemera.mixin.client.particle;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Particle.class)
public interface ParticleAccessor {
    @Accessor("level") ClientLevel ephemera$level();
    @Accessor("x") double ephemera$x();
    @Accessor("y") double ephemera$y();
    @Accessor("z") double ephemera$z();
    @Accessor("xo") double ephemera$xo();
    @Accessor("yo") double ephemera$yo();
    @Accessor("zo") double ephemera$zo();
    @Accessor("age") int ephemera$age();
    @Accessor("lifetime") int ephemera$lifetime();
    @Invoker("getLightCoords") int ephemera$lightCoords(float partialTick);
}
