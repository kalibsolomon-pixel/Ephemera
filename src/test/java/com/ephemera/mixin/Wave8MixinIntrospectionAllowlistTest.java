package com.ephemera.mixin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/**
 * Covers the Wave 8B Fabric API allowlist entries in {@link ClientMixinIntrospection}: Fabric's
 * {@code GuiGraphicsExtractorMixin} (fabric-rendering-v1, which only injects
 * {@code drawStackOverlay} at {@code itemDecorations} RETURN) must no longer disable
 * {@code GuiSharedPoseStack}, and its read-only {@code StagedVertexBufferDrawAccessor} must not
 * disable the fused translucent sort, while every other mixin, method or target still fails closed.
 */
final class Wave8MixinIntrospectionAllowlistTest {
	private static final String GUI_TARGET = "net.minecraft.client.gui.GuiGraphicsExtractor";
	private static final String FABRIC_GUI_MIXIN = "net.fabricmc.fabric.mixin.client.rendering.GuiGraphicsExtractorMixin";
	private static final String DRAW_TARGET = "net.minecraft.client.renderer.StagedVertexBuffer$Draw";
	private static final String FABRIC_DRAW_ACCESSOR = "net.fabricmc.fabric.mixin.client.rendering.StagedVertexBufferDrawAccessor";
	private static final String OWN_GUI_MIXIN = "com.ephemera.mixin.client.gui.GuiGraphicsExtractorMixin";

	@Test
	void targetNamesMatchTheRealClasses() {
		// Guards against MC renames silently turning the allowlist into dead entries.
		assertTrue(GUI_TARGET.equals(GuiGraphicsExtractor.class.getName()));
		assertTrue(DRAW_TARGET.equals(StagedVertexBuffer.Draw.class.getName()));
	}

	@Test
	void fluidRendererAllowsDispatchAndOverlayHooksOnly() {
		String target = "net.minecraft.client.renderer.block.FluidRenderer";
		String mixin = "net.fabricmc.fabric.mixin.client.rendering.fluid.FluidRendererMixin";
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, mixin, "handler$abc$onHeadRender"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, mixin, "modifyExpressionValue$abc$modifyNonOverlayCheck"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, mixin, "handler$abc$changeHeight"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, "other.Mod", "handler$abc$onHeadRender"));
	}

	@Test
	void allowsFabricItemDecorationsHandlerOnly() {
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(GUI_TARGET, FABRIC_GUI_MIXIN, "drawStackOverlay"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(
			GUI_TARGET, FABRIC_GUI_MIXIN, "handler$zza000$fabric-rendering-v1$drawStackOverlay"));

		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(GUI_TARGET, FABRIC_GUI_MIXIN, "<init>"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(GUI_TARGET, FABRIC_GUI_MIXIN, "pose"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(
			GUI_TARGET, FABRIC_GUI_MIXIN, "handler$zzb000$fabric-rendering-v1$wrapPose"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(GUI_TARGET, FABRIC_GUI_MIXIN, "drawStackOverlayExtra"));
	}

	@Test
	void allowsFabricDrawIndexCountAccessorOnly() {
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(DRAW_TARGET, FABRIC_DRAW_ACCESSOR, "fabric$indexCount"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(DRAW_TARGET, FABRIC_DRAW_ACCESSOR, "fabric$vertexCount"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(DRAW_TARGET, FABRIC_DRAW_ACCESSOR, "append"));
	}

	@Test
	void allowsFabricRenderSectionRegionBlockViewHelpersOnly() {
		String target = net.minecraft.client.renderer.chunk.RenderSectionRegion.class.getName();
		String mixin = "net.fabricmc.fabric.mixin.blockgetter.client.RenderSectionRegionMixin";
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, mixin, "getBlockEntityRenderData"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, mixin, "fabric_acceptRenderDataMap"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, mixin, "hasBiomes"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, mixin, "getBiomeFabric"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, mixin, "getBlockState"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, "com.example.OtherMixin", "hasBiomes"));
	}

	@Test
	void failsClosedForOtherMixinsAndTargets() {
		// Same method name from a third-party mixin, or from Fabric on another target.
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(
			GUI_TARGET, "com.example.mixin.GuiGraphicsExtractorMixin", "handler$zza000$example$drawStackOverlay"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(
			"net.minecraft.client.gui.Gui", FABRIC_GUI_MIXIN, "drawStackOverlay"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(
			"net.minecraft.client.renderer.StagedVertexBuffer", FABRIC_DRAW_ACCESSOR, "fabric$indexCount"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(
			GUI_TARGET, FABRIC_DRAW_ACCESSOR, "fabric$indexCount"));
	}

	@Test
	void allowsOnlyFabricLayerAndEquipmentHooksForBodyYaw() {
		String renderer = "net.minecraft.client.renderer.entity.LivingEntityRenderer";
		String fabric = "net.fabricmc.fabric.mixin.client.rendering.LivingEntityRenderer";
		String head = "wrapOperation$abc000$fabric-rendering-v1$toggleDefaultHeadItem";
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(renderer, fabric + "Accessor", "callAddLayer"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(renderer, fabric + "Mixin", head));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(renderer, fabric + "Mixin", head + "$mixinextras$bridge$34"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(renderer, fabric + "Mixin", "setupRotations"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(renderer, "third.party.Mixin", head));
	}

	@Test
	void allowsFabricTerrainParticleConstructionMixinsOnly() {
		String target = net.minecraft.client.particle.TerrainParticle.class.getName();
		String pMixin = "net.fabricmc.fabric.mixin.client.particle.TerrainParticleMixin";
		String rMixin = "net.fabricmc.fabric.mixin.client.renderer.block.particle.TerrainParticleMixin";
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, pMixin,
			"wrapOperation$zba000$fabric-particles-v1$removeUntintableParticles"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, pMixin,
			"wrapOperation$zba000$fabric-particles-v1$removeUntintableParticles$mixinextras$bridge$12"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, pMixin,
			"redirect$zba000$fabric-particles-v1$constructTerrainParticle"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, pMixin,
			"redirect$zba000$fabric-particles-v1$constructTerrainParticle$mixinextras$bridge$5"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, rMixin,
			"redirect$zbb000$fabric-renderer-api-v1$getParticleIconProxy"));
		assertTrue(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, rMixin,
			"redirect$zbb000$fabric-renderer-api-v1$getParticleIconProxy$mixinextras$bridge$9"));
		// Any other hook method, target class, or third-party mixin must still fail closed.
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, pMixin,
			"handler$zba000$fabric-particles-v1$extract"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, rMixin,
			"handler$zbb000$fabric-renderer-api-v1$getU0"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(
			"net.minecraft.client.particle.SingleQuadParticle", pMixin,
			"wrapOperation$zba000$fabric-particles-v1$removeUntintableParticles"));
		assertFalse(ClientMixinIntrospection.isAllowedFabricMixinMethod(target, "com.example.TerrainParticleMixin",
			"redirect$zbb000$example$getParticleIconProxy"));
	}

	@Test
	void allowsVerifiedOrthogonalAuroraHooksAndFailsClosedOtherwise() throws Exception {
		String entityRenderer = "net.minecraft.client.renderer.entity.EntityRenderer";
		String textureManager = "net.minecraft.client.renderer.texture.TextureManager";
		String livingRenderer = "net.minecraft.client.renderer.entity.LivingEntityRenderer";

		assertFalse(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(entityRenderer,
			"com.aurora.client.mixin.memory.MemoryEntityVisibilityMixin", "handler$zba000$aurora$memory$hidden")));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(entityRenderer,
			"com.aurora.client.mixin.memory.MemoryEntityVisibilityMixin", "handler$zba000$aurora$otherHook")));

		assertFalse(ClientMixinIntrospection.hasForeignMixins(mergedClass(textureManager,
			"com.aurora.client.mixin.TextureManagerAnimationMixin", "handler$zbb000$aurora$countAnimationStep")));
		assertTrue(ClientMixinIntrospection.hasForeignMixins(mergedClass(textureManager,
			"com.aurora.client.mixin.TextureManagerAnimationMixin", "handler$zbb000$aurora$getTexture")));

		assertFalse(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(livingRenderer,
			"com.aurora.client.mixin.HitColorFlashLengthMixin", "handler$zbc000$aurora$flashLength",
			"com.aurora.client.mixin.LivingEntityRendererExtractMixin", "handler$zbd000$aurora$captureHealth",
			"com.aurora.client.mixin.LivingEntityRendererNameTagMixin", "redirect$zbe000$aurora$allowSelfNameTagInThirdPerson",
			"com.aurora.client.mixin.PlayerHealthLabelMixin", "handler$zbf000$aurora$drawHealth",
			"com.aurora.client.mixin.PlayerHealthLabelMixin", "aurora$hpLabel",
			"com.aurora.client.mixin.PlayerHealthLabelMixin", "healthColor",
			"com.aurora.client.mixin.PlayerHealthLabelMixin", "formatHp",
			"com.aurora.client.mixin.memory.MemoryNametagMixin", "handler$zbg000$aurora$memory$nametag")));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(livingRenderer,
			"com.aurora.client.mixin.HitColorFlashLengthMixin", "handler$zbc000$aurora$setupRotations")));
		// Wrong target class must still fail closed.
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(textureManager,
			"com.aurora.client.mixin.memory.MemoryEntityVisibilityMixin", "handler$zba000$aurora$memory$hidden")));

		// Pass P3a Aurora compatibility allowlist: item instancing, GUI atlas skip, rain-fog skip,
		// equipment texture key cache, and 26.4 menu mouse scaling.
		String itemRenderer = "net.minecraft.client.renderer.feature.ItemFeatureRenderer";
		assertFalse(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(itemRenderer,
			"com.aurora.client.mixin.ItemFeatureRendererFlatFacesMixin", "wrapOperation$zbh000$aurora$skipEdgeOn",
			"com.aurora.client.mixin.ItemFeatureRendererFlatFacesMixin", "wrapOperation$zbh000$aurora$skipEdgeOn$mixinextras$bridge$1")));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(itemRenderer,
			"com.aurora.client.mixin.ItemFeatureRendererFlatFacesMixin", "handler$zbh000$aurora$otherHook")));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(textureManager,
			"com.aurora.client.mixin.ItemFeatureRendererFlatFacesMixin", "wrapOperation$zbh000$aurora$skipEdgeOn")));

		String guiAtlas = "net.minecraft.client.gui.render.GuiItemAtlas";
		assertFalse(ClientMixinIntrospection.hasForeignMixins(mergedClass(guiAtlas,
			"com.aurora.client.mixin.GuiItemAtlasFlatFacesMixin", "wrapMethod$zbi000$aurora$scopeFlatFaces",
			"com.aurora.client.mixin.GuiItemAtlasFlatFacesMixin", "wrapMethod$zbi000$aurora$scopeFlatFaces$mixinextras$bridge$2")));
		assertTrue(ClientMixinIntrospection.hasForeignMixins(mergedClass(guiAtlas,
			"com.aurora.client.mixin.GuiItemAtlasFlatFacesMixin", "handler$zbi000$aurora$mutateAtlas")));

		String atmoFog = "net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment";
		assertFalse(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(atmoFog,
			"com.aurora.client.mixin.NoFogMixin", "handler$zbj000$aurora$multiplyFog",
			"com.aurora.client.mixin.memory.MemoryFogMixin", "handler$zbk000$aurora$memory$fog")));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(atmoFog,
			"com.aurora.client.mixin.NoFogMixin", "handler$zbj000$aurora$updateRainFogState")));

		String equipRenderer = "net.minecraft.client.renderer.entity.layers.EquipmentLayerRenderer";
		assertFalse(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(equipRenderer,
			"com.aurora.client.mixin.EquipmentLayerRendererMixin", "wrapOperation$zbl000$aurora$swapArmorRenderType",
			"com.aurora.client.mixin.EquipmentLayerRendererMixin", "wrapOperation$zbl000$aurora$swapArmorRenderType$mixinextras$bridge$3",
			"com.aurora.client.mixin.EquipmentLayerRendererMixin", "modifyArg$zbl000$aurora$applyHurtOverlay",
			"com.aurora.client.mixin.EquipmentLayerRendererMixin", "wrapOperation$zbl000$aurora$swapTrimRenderType",
			"com.aurora.client.mixin.EquipmentLayerRendererMixin", "modifyArg$zbl000$aurora$applyTrimHurtOverlay")));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(mergedClass(equipRenderer,
			"com.aurora.client.mixin.EquipmentLayerRendererMixin", "handler$zbl000$aurora$otherHook")));

		assertFalse(ClientMixinIntrospection.hasForeignMixins(mergedClass(GUI_TARGET,
			"com.aurora.client.mixin.MenuMouseMixin", "modifyReturnValue$zbm000$aurora$menuCoordinate",
			"com.aurora.client.mixin.MenuMouseMixin", "modifyReturnValue$zbm000$aurora$menuCoordinate$mixinextras$bridge$4")));
		assertTrue(ClientMixinIntrospection.hasForeignMixins(mergedClass(GUI_TARGET,
			"com.aurora.client.mixin.MenuMouseMixin", "handler$zbm000$aurora$mutatePose")));

		// NameTagDisplayCache entity-hierarchy guard: allow verified orthogonal Aurora entity hooks
		// without relaxing hasForeignMethodHooks on those entity classes.
		String entityCls = "net.minecraft.world.entity.Entity";
		Class<?> auroraEntity = mergedClass(entityCls,
			"com.aurora.client.mixin.EntityMixin", "handler$zbn000$aurora$divertMouseToFreeLook");
		assertFalse(ClientMixinIntrospection.hasNonNameTagEntityHooks(auroraEntity));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(auroraEntity));
		assertTrue(ClientMixinIntrospection.hasNonNameTagEntityHooks(mergedClass(entityCls,
			"com.aurora.client.mixin.EntityMixin", "handler$zbn000$aurora$overrideDisplayName")));

		String livingCls = "net.minecraft.world.entity.LivingEntity";
		assertFalse(ClientMixinIntrospection.hasNonNameTagEntityHooks(mergedClass(livingCls,
			"com.aurora.client.mixin.RetroBodyTurnMixin", "modifyArg$zbo000$aurora$retroBodyTarget",
			"com.aurora.client.mixin.RetroBodyTurnMixin", "handler$zbo000$aurora$retroHeadLimit",
			"com.aurora.client.mixin.RetroBodyTurnMixin", "aurora$retro",
			"com.aurora.client.mixin.hitreg.DamageMixin", "handler$zbp000$handleDamageEvent",
			"com.aurora.client.mixin.pulsar.LivingEntityMixin", "handler$zbq000$aurora$pulsar$jump")));
		assertTrue(ClientMixinIntrospection.hasNonNameTagEntityHooks(mergedClass(livingCls,
			"com.aurora.client.mixin.RetroBodyTurnMixin", "handler$zbo000$aurora$getDisplayName")));

		assertFalse(ClientMixinIntrospection.hasNonNameTagEntityHooks(mergedClass(
			"net.minecraft.client.player.AbstractClientPlayer",
			"com.aurora.client.mixin.StreamerSkinMixin", "handler$zbr000$aurora$hideOwnSkin")));
		assertFalse(ClientMixinIntrospection.hasNonNameTagEntityHooks(mergedClass(
			"net.minecraft.client.player.RemotePlayer",
			"com.aurora.client.mixin.RemoteItemUseMixin", "handler$zbs000$aurora$countUse",
			"com.aurora.client.mixin.RemoteItemUseMixin", "getTicksUsingItem")));
		assertFalse(ClientMixinIntrospection.hasNonNameTagEntityHooks(mergedClass(
			"net.minecraft.client.player.LocalPlayer",
			"com.aurora.client.mixin.hitreg.PlayerMixin", "handler$zbt000$crit",
			"com.aurora.client.mixin.hitreg.PlayerMixin", "handler$zbt000$magicCrit")));
		assertTrue(ClientMixinIntrospection.hasNonNameTagEntityHooks(mergedClass(
			"net.minecraft.world.entity.player.Player",
			"com.aurora.client.mixin.EntityMixin", "handler$zbn000$aurora$divertMouseToFreeLook")));
	}

	@Test
	void hasForeignMixinsScansMergedMethods() throws Exception {
		assertTrue(ClientMixinIntrospection.hasForeignMixins(null));
		// Without a Mixin runtime the real targets carry no merged methods.
		assertFalse(ClientMixinIntrospection.hasForeignMixins(GuiGraphicsExtractor.class));
		assertFalse(ClientMixinIntrospection.hasForeignMixins(StagedVertexBuffer.Draw.class));

		// Stand-ins named like the real targets, carrying @MixinMerged exactly as Mixin emits it.
		assertFalse(ClientMixinIntrospection.hasForeignMixins(mergedClass(GUI_TARGET,
			OWN_GUI_MIXIN, "ephemera$reuseMatrixStack",
			FABRIC_GUI_MIXIN, "handler$zza000$fabric-rendering-v1$drawStackOverlay")));
		assertFalse(ClientMixinIntrospection.hasForeignMixins(mergedClass(DRAW_TARGET,
			FABRIC_DRAW_ACCESSOR, "fabric$indexCount")));

		assertTrue(ClientMixinIntrospection.hasForeignMixins(mergedClass(GUI_TARGET,
			FABRIC_GUI_MIXIN, "handler$zza000$fabric-rendering-v1$drawStackOverlay",
			"com.example.mixin.PoseMixin", "handler$zzc000$example$pose")));
		assertTrue(ClientMixinIntrospection.hasForeignMixins(mergedClass(GUI_TARGET,
			FABRIC_GUI_MIXIN, "handler$zzb000$fabric-rendering-v1$wrapPose")));
		// The allowlist is keyed by the exact target class, so Fabric's mixin name alone is not enough.
		assertTrue(ClientMixinIntrospection.hasForeignMixins(mergedClass("net.minecraft.client.gui.Gui",
			FABRIC_GUI_MIXIN, "handler$zza000$fabric-rendering-v1$drawStackOverlay")));
	}

	@Test
	void distinguishesPureAccessorsAndInvokersFromBehavioralHooks() throws Exception {
		String particleTarget = "net.minecraft.client.particle.SingleQuadParticle";
		String auroraAccessor = "com.aurora.client.mixin.ParticleAccessor";

		// Read-only @Accessor getter: ignored by both hasForeignMixins and hasForeignMethodHooks.
		Class<?> getterOnly = mergedAnnotatedClass(particleTarget, auroraAccessor,
			"aurora$getScale", MethodTypeDesc.of(ConstantDescs.CD_float), Accessor.class);
		assertFalse(ClientMixinIntrospection.hasForeignMixins(getterOnly));
		assertFalse(ClientMixinIntrospection.hasForeignMethodHooks(getterOnly));

		// Mutating @Accessor setter: rejected by strict hasForeignMixins, allowed by hasForeignMethodHooks.
		Class<?> setterOnly = mergedAnnotatedClass(particleTarget, auroraAccessor,
			"aurora$setScale", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_float), Accessor.class);
		assertTrue(ClientMixinIntrospection.hasForeignMixins(setterOnly));
		assertFalse(ClientMixinIntrospection.hasForeignMethodHooks(setterOnly));

		// @Invoker proxy: rejected by strict hasForeignMixins, allowed by hasForeignMethodHooks.
		Class<?> invokerOnly = mergedAnnotatedClass(particleTarget, "com.example.mixin.ParticleInvoker",
			"callGetLightCoords", MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_float), Invoker.class);
		assertTrue(ClientMixinIntrospection.hasForeignMixins(invokerOnly));
		assertFalse(ClientMixinIntrospection.hasForeignMethodHooks(invokerOnly));

		// Non-accessor @MixinMerged handler: rejected by both.
		Class<?> behavioralHook = mergedClass(particleTarget,
			"com.example.mixin.ParticleHookMixin", "handler$zza000$example$extract");
		assertTrue(ClientMixinIntrospection.hasForeignMixins(behavioralHook));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(behavioralHook));
	}

	private static Class<?> mergedAnnotatedClass(
		String className, String mixin, String methodName, MethodTypeDesc desc, Class<?> extraAnnotation
	) {
		ClassDesc mergedType = ClassDesc.of(MixinMerged.class.getName());
		ClassDesc extraType = ClassDesc.of(extraAnnotation.getName());
		byte[] bytes = ClassFile.of().build(ClassDesc.of(className), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
			cb.withMethod(methodName, desc, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, mb -> mb
				.with(RuntimeVisibleAnnotationsAttribute.of(
					Annotation.of(mergedType,
						AnnotationElement.ofString("mixin", mixin),
						AnnotationElement.ofInt("priority", 1000)),
					Annotation.of(extraType)))
				.withCode(code -> {
					if (desc.returnType().equals(ConstantDescs.CD_void)) {
						code.return_();
					} else if (desc.returnType().equals(ConstantDescs.CD_float)) {
						code.fconst_0();
						code.freturn();
					} else {
						code.iconst_0();
						code.ireturn();
					}
				}));
		});
		return new ClassLoader(Wave8MixinIntrospectionAllowlistTest.class.getClassLoader()) {
			Class<?> define() {
				return defineClass(className, bytes, 0, bytes.length);
			}
		}.define();
	}

	@Test
	void poseHooksAreExemptOnlyForCpuGeometry() throws Exception {
		String name = "net.minecraft.client.model.HumanoidModel";
		String mixin = "com.aurora.client.mixin.ThirdPersonPoseMixin";
		Class<?> pose = mergedClass(name, mixin, "handler$abc000$aurora$pose", mixin, "aurora$applyAction",
			mixin, "aurora$row", mixin, "aurora$arm");
		assertFalse(ClientMixinIntrospection.hasForeignModelGeometryHooks(pose));
		Class<?> prefixed = mergedClass(name, mixin, "handler$zza000$aurora$aurora$pose");
		assertFalse(ClientMixinIntrospection.hasForeignModelGeometryHooks(prefixed));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(prefixed));
		assertTrue(ClientMixinIntrospection.hasForeignMixins(prefixed));
		assertTrue(ClientMixinIntrospection.hasForeignModelGeometryHooks(
			mergedClass(name, mixin, "handler$zza000$aurora$aurora$poseExtra")));
		assertTrue(ClientMixinIntrospection.hasForeignMethodHooks(pose));
		assertTrue(ClientMixinIntrospection.hasForeignMixins(pose));
		assertTrue(ClientMixinIntrospection.hasForeignModelGeometryHooks(mergedClass(name, mixin, "aurora$pose",
			mixin, "aurora$armExtra")));
		assertTrue(ClientMixinIntrospection.hasForeignModelGeometryHooks(mergedClass(name, "other.Mixin", "aurora$row")));
		assertTrue(ClientMixinIntrospection.hasForeignModelGeometryHooks(mergedClass(GUI_TARGET, mixin, "aurora$row")));
		assertTrue(ClientMixinIntrospection.hasForeignModelGeometryHooks(null));
	}

	/**
	 * Defines {@code className} in a throwaway loader with one no-op static method per
	 * (mixin, method) pair, each annotated {@code @MixinMerged(mixin = ..., priority = 1000)}.
	 * {@link MixinMerged} has an empty {@code @Target}, so it can only be emitted, not written.
	 */
	private static Class<?> mergedClass(String className, String... mixinMethodPairs) throws Exception {
		ClassDesc mergedType = ClassDesc.of(MixinMerged.class.getName());
		byte[] bytes = ClassFile.of().build(ClassDesc.of(className), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
			for (int i = 0; i < mixinMethodPairs.length; i += 2) {
				String mixin = mixinMethodPairs[i];
				cb.withMethod(mixinMethodPairs[i + 1], MethodTypeDesc.of(ConstantDescs.CD_void),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, mb -> mb
						.with(RuntimeVisibleAnnotationsAttribute.of(Annotation.of(mergedType,
							AnnotationElement.ofString("mixin", mixin),
							AnnotationElement.ofInt("priority", 1000))))
						.withCode(CodeBuilder::return_));
			}
		});
		return new ClassLoader(Wave8MixinIntrospectionAllowlistTest.class.getClassLoader()) {
			Class<?> define() {
				return defineClass(className, bytes, 0, bytes.length);
			}
		}.define();
	}
}
