package com.ephemera.engine.common;

import java.util.Map;
import net.minecraft.util.Mth;

/**
 * 1.21.11 runs with intermediary names, and the build only translates names the compiler can see.
 * Without this table a lookup by name silently finds nothing.
 */
public final class GameNames {
	/** Development runs and tests keep the readable names. */
	private static final boolean INTERMEDIARY = Mth.class.getName().startsWith("net.minecraft.class_");
	private static final Map<String, String> MEMBERS = Map.ofEntries(
		Map.entry("canCollideWith", "method_30949"),
		Map.entry("canBeCollidedWith", "method_30948"),
		Map.entry("canStandOnFluid", "method_26319"),
		Map.entry("entityInside", "method_9548"),
		Map.entry("onInsideBlock", "method_5622"),
		Map.entry("makeBoundingBox", "method_65341"),
		Map.entry("getCollisionShape", "method_9549"),
		Map.entry("blocksMotion", "method_51366"),
		Map.entry("getShadowRadius", "method_55831"),
		Map.entry("cubes", "field_3663"),
		Map.entry("children", "field_3661"),
		Map.entry("trustedNormals", "field_48930"));
	private static final Map<String, String> CLASSES = Map.of(
		"net.minecraft.class_572", "net.minecraft.client.model.HumanoidModel",
		"net.minecraft.class_3879", "net.minecraft.client.model.Model",
		"net.minecraft.class_630", "net.minecraft.client.model.geom.ModelPart",
		"net.minecraft.class_922", "net.minecraft.client.renderer.entity.LivingEntityRenderer",
		"net.minecraft.class_897", "net.minecraft.client.renderer.entity.EntityRenderer",
		"net.minecraft.class_1007", "net.minecraft.client.renderer.entity.player.AvatarRenderer",
		"net.minecraft.class_1060", "net.minecraft.client.renderer.texture.TextureManager",
		"net.minecraft.class_853", "net.minecraft.client.renderer.chunk.RenderSectionRegion",
		"net.minecraft.class_727", "net.minecraft.client.particle.TerrainParticle");

	private GameNames() {}

	public static String member(String name) {
		if (!INTERMEDIARY) return name;
		String runtime = MEMBERS.get(name);
		if (runtime == null) throw new IllegalArgumentException("No 1.21.11 name for " + name);
		return runtime;
	}

	public static String readableClass(String runtimeName) {
		return INTERMEDIARY ? CLASSES.getOrDefault(runtimeName, runtimeName) : runtimeName;
	}
}
