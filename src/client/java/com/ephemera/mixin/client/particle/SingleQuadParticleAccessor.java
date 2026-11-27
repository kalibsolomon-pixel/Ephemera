package com.ephemera.mixin.client.particle;

import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(SingleQuadParticle.class)
public interface SingleQuadParticleAccessor {
    @Invoker("getLayer") SingleQuadParticle.Layer ephemera$layer();
    @Invoker("getU0") float ephemera$u0();
    @Invoker("getU1") float ephemera$u1();
    @Invoker("getV0") float ephemera$v0();
    @Invoker("getV1") float ephemera$v1();
    @Accessor("sprite") TextureAtlasSprite ephemera$sprite();
    @Accessor("quadSize") float ephemera$quadSize();
    @Accessor("rCol") float ephemera$rCol();
    @Accessor("gCol") float ephemera$gCol();
    @Accessor("bCol") float ephemera$bCol();
    @Accessor("alpha") float ephemera$alpha();
    @Accessor("roll") float ephemera$roll();
    @Accessor("oRoll") float ephemera$oRoll();
}
