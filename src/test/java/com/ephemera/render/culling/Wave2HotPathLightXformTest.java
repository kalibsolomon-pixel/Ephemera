package com.ephemera.render.culling;

import net.minecraft.util.LightCoordsUtil;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards the Wave 2A inline particle-light transforms: the extracted progress/fade helpers must
 * keep vanilla's exact float operation order (they replace the bytecode of
 * {@code FlameParticle}/{@code GlowParticle}/{@code PortalParticle} {@code getLightCoords}
 * overrides), and the vanilla {@code LightCoordsUtil} statics they call must stay accessible with
 * the exact signatures the inline path invokes.
 */
final class Wave2HotPathLightXformTest {
    @Test
    void flameProgressMatchesVanillaFloatOperationOrder() {
        // Vanilla bytecode: (float) age + tick, then / (float) lifetime.
        int[] ages = {0, 1, 7, 30, 400};
        float[] ticks = {0.0f, 0.25f, 0.5f, 0.999f};
        int[] lifetimes = {1, 2, 40, 800};
        for (int age : ages) {
            for (float tick : ticks) {
                for (int lifetime : lifetimes) {
                    float expected = ((float) age + tick) / (float) lifetime;
                    assertEquals(expected, ParticleCullingManager.flameEmissionProgress(age, tick, lifetime),
                        "bit-exact flame progress required for age=" + age + " tick=" + tick + " lifetime=" + lifetime);
                }
            }
        }
        // lifetime 0 divides by zero exactly like vanilla (Infinity / NaN propagation preserved).
        assertTrue(Float.isInfinite(ParticleCullingManager.flameEmissionProgress(5, 0.25f, 0)));
    }

    @Test
    void portalFadeMatchesVanillaQuarticOperationOrder() {
        // Vanilla bytecode: f = age / (float) lifetime; f *= f; f *= f;
        int[] ages = {0, 1, 5, 20, 60};
        int[] lifetimes = {1, 4, 30, 60};
        for (int age : ages) {
            for (int lifetime : lifetimes) {
                float f = age / (float) lifetime;
                f *= f;
                f *= f;
                assertEquals(f, ParticleCullingManager.portalEmissionFade(age, lifetime),
                    "bit-exact portal fade required for age=" + age + " lifetime=" + lifetime);
            }
        }
        assertEquals(1.0f, ParticleCullingManager.portalEmissionFade(60, 60));
        assertTrue(Float.isNaN(ParticleCullingManager.portalEmissionFade(0, 0)),
            "0/0 must stay NaN so addSmoothBlockEmission sees vanilla's input");
    }

    @Test
    void fullbrightConstantMatchesVanillaLdc() {
        // AttackSweepParticle/GustParticle/HugeExplosionParticle/SimpleAnimatedParticle/TrailParticle
        // all `ldc 15728880; ireturn` in MC 26.2 and MC 26.3.
        assertEquals(15728880, ParticleCullingManager.FULLBRIGHT_LIGHT);
    }

    @Test
    void vanillaLightStaticsStayPublicStaticWithExpectedSignatures() throws Exception {
        Method withBlock = LightCoordsUtil.class.getMethod("withBlock", int.class, int.class);
        assertTrue(Modifier.isPublic(withBlock.getModifiers()) && Modifier.isStatic(withBlock.getModifiers()));
        assertEquals(int.class, withBlock.getReturnType());

        Method smooth = LightCoordsUtil.class.getMethod("addSmoothBlockEmission", int.class, float.class);
        assertTrue(Modifier.isPublic(smooth.getModifiers()) && Modifier.isStatic(smooth.getModifiers()));
        assertEquals(int.class, smooth.getReturnType());

        // Deterministic pure statics: repeated calls must agree (the inline path relies on this).
        int probe = (Integer) withBlock.invoke(null, 988676, 15);
        assertEquals(probe, withBlock.invoke(null, 988676, 15));
        int smoothProbe = (Integer) smooth.invoke(null, 988676, 0.35f);
        assertEquals(smoothProbe, smooth.invoke(null, 988676, 0.35f));
    }
}
