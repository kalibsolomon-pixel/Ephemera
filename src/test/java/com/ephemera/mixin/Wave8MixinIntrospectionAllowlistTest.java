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
