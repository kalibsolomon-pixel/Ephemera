package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import net.minecraft.client.model.geom.ModelPart;

/** The cubes of one model part. False means nothing was written. */
public final class FastCuboidWriter {
	private FastCuboidWriter() {}

	public static boolean writeCompiledPart(VertexConsumer out, PoseStack.Pose pose, List<ModelPart.Cube> cubes,
			int light, int overlay, int color) {
		return writeCompiledPartOffset(out, pose, cubes, 0f, 0f, 0f, light, overlay, color);
	}

	/** The same after moving the part, without changing the pose. */
	public static boolean writeCompiledPartOffset(VertexConsumer out, PoseStack.Pose pose, List<ModelPart.Cube> cubes,
			float x, float y, float z, int light, int overlay, int color) {
		int faces = 0;
		for (int i = 0; i < cubes.size(); i++) {
			ModelPart.Cube cube = cubes.get(i);
			if (cube.getClass() != ModelPart.Cube.class || !VertexRuns.quadsOnly(cube.polygons)) return false;
			faces += cube.polygons.length;
		}
		if (!VertexRuns.accepts(out, faces * 4)) return false;
		for (int i = 0; i < cubes.size(); i++) {
			VertexRuns.writeCube(out, pose, x, y, z, cubes.get(i).polygons, light, overlay, color);
		}
		return true;
	}
}
