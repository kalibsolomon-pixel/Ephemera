package com.ephemera.mixin.client.culling;

import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.fastwrite.FastCuboidWriter;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-part {@code Object2ObjectArrayMap$ValuesCollection$1} iterator allocations inside
 * {@link ModelPart#render} (~114 MB / 45s in mob/player scenes) by flattening immutable child maps
 * into a compact {@code ModelPart[]} array once on construction, batches all compiled cubes of a
 * part into a single native vertex reservation whenever {@code ModelPartCubeFastWriteMixin} is active,
 * and applies direct Sodium-equivalent Euler rotations (plus a zero-push leaf fast path) whenever
 * no foreign mixin or transform mod hooks {@link ModelPart}.
 * Stands down for Entity Model Features, Entity Texture Features, and OptiFabric.
 */
@Mixin(ModelPart.class)
abstract class ModelPartFastChildrenMixin {
    @Unique private static final ModelPart[] EPHEMERA_NO_CHILDREN = new ModelPart[0];
    @Unique private static volatile int ephemera$cubeFastWriteActive = -1;
    @Unique private static volatile int ephemera$directTransformActive = -1;

    @Unique
    private static boolean ephemera$canBatchCubes() {
        int state = ephemera$cubeFastWriteActive;
        if (state < 0) {
            // Only bypass Cube.compile when ModelPartCubeFastWriteMixin itself applied (automatically
            // honoring Sodium, Iris, Oculus, VulkanMod, ImmediatelyFast, and config stand-downs).
            state = MixinHealth.isApplied("ModelPartCubeFastWriteMixin") ? 1 : 0;
            ephemera$cubeFastWriteActive = state;
        }
        return state == 1;
    }

    @Unique
    private static boolean ephemera$canDirectTransform() {
        int state = ephemera$directTransformActive;
        if (state >= 0) {
            return state == 1;
        }
        FabricLoader loader = FabricLoader.getInstance();
        boolean conflict = loader.isModLoaded("sodium")
            || loader.isModLoaded("iris")
            || loader.isModLoaded("oculus")
            || loader.isModLoaded("vulkanmod")
            || loader.isModLoaded("immediatelyfast")
            || loader.isModLoaded("entity_model_features")
            || loader.isModLoaded("entity_texture_features")
            || loader.isModLoaded("optifabric")
            || loader.isModLoaded("skinlayers3d")
            || loader.isModLoaded("physicsmod")
            || loader.isModLoaded("firstperson")
            || loader.isModLoaded("epicfight")
            || loader.isModLoaded("playeranimator")
            || loader.isModLoaded("bendylib")
            || ClientMixinIntrospection.hasForeignMethodHooks(ModelPart.class)
            || ClientMixinIntrospection.hasForeignMethodHooks(PoseStack.class)
            || ClientMixinIntrospection.hasForeignMethodHooks(PoseStack.Pose.class);
        state = conflict ? 0 : 1;
        ephemera$directTransformActive = state;
        return state == 1;
    }

    @Shadow public float x;
    @Shadow public float y;
    @Shadow public float z;
    @Shadow public float xRot;
    @Shadow public float yRot;
    @Shadow public float zRot;
    @Shadow public float xScale;
    @Shadow public float yScale;
    @Shadow public float zScale;
    @Shadow public boolean visible;
    @Shadow public boolean skipDraw;
    @Shadow @Final private List<ModelPart.Cube> cubes;
    @Shadow @Final private Map<String, ModelPart> children;

    @Shadow public abstract void translateAndRotate(PoseStack poseStack);

    @Shadow protected abstract void compile(
            PoseStack.Pose pose, VertexConsumer buffer, int packedLight, int packedOverlay, int color);

    @Unique private ModelPart[] ephemera$childArray;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void ephemera$cacheChildren(List<ModelPart.Cube> cubes, Map<String, ModelPart> children, CallbackInfo ci) {
        this.ephemera$childArray = children.isEmpty()
                ? EPHEMERA_NO_CHILDREN
                : children.values().toArray(new ModelPart[0]);
    }

    /**
     * @author Ephemera
     * @reason Flat array child iteration, batched compiled-cube emission, zero-push leaf fast path,
     *         and direct Sodium-equivalent Euler rotations (guarded against foreign ModelPart mixins).
     */
    @Overwrite
    public void render(PoseStack poseStack, VertexConsumer buffer, int packedLight, int packedOverlay, int color) {
        if (!this.visible) {
            return;
        }
        ModelPart[] childArr = this.ephemera$childArray;
        if (childArr == null || childArr.length != this.children.size()) {
            childArr = this.children.isEmpty()
                    ? EPHEMERA_NO_CHILDREN
                    : this.children.values().toArray(new ModelPart[0]);
            this.ephemera$childArray = childArr;
        }
        if (this.cubes.isEmpty() && childArr.length == 0) {
            return;
        }
        boolean directTransform = ((Object) this).getClass() == ModelPart.class
                && poseStack.getClass() == PoseStack.class
                && ephemera$canDirectTransform();
        boolean batchCubes = ephemera$canBatchCubes();
        // Zero-push leaf fast path: unrotated, unit-scaled leaf parts skip PoseStack push/pop
        // entirely and apply exact Matrix4f.translate FMA math inside FastCuboidWriter.
        if (childArr.length == 0 && !this.skipDraw && directTransform && batchCubes
                && this.xRot == 0.0f && this.yRot == 0.0f && this.zRot == 0.0f
                && this.xScale == 1.0f && this.yScale == 1.0f && this.zScale == 1.0f) {
            PoseStack.Pose parentPose = poseStack.last();
            boolean wrote = (this.x == 0.0f && this.y == 0.0f && this.z == 0.0f)
                ? FastCuboidWriter.writeCompiledPart(buffer, parentPose, this.cubes, packedLight, packedOverlay, color)
                : FastCuboidWriter.writeCompiledPartOffset(
                    buffer, parentPose, this.cubes,
                    this.x * 0.0625f, this.y * 0.0625f, this.z * 0.0625f,
                    packedLight, packedOverlay, color);
            if (wrote) {
                return;
            }
        }
        poseStack.pushPose();
        if (directTransform) {
            if (this.x != 0.0f || this.y != 0.0f || this.z != 0.0f) {
                poseStack.translate(this.x * 0.0625f, this.y * 0.0625f, this.z * 0.0625f);
            }
            float rx = this.xRot, ry = this.yRot, rz = this.zRot;
            if (rx != 0.0f || ry != 0.0f || rz != 0.0f) {
                // Direct JOML axis / ZYX Euler rotation on pose+normal (Sodium-equivalent, preserves
                // Pose.trustedNormals and avoids Quaternionf setup + general 4x4 quaternion multiply).
                PoseStack.Pose p = poseStack.last();
                if (ry == 0.0f && rz == 0.0f) {
                    p.pose().rotateX(rx);
                    p.normal().rotateX(rx);
                } else if (rx == 0.0f && rz == 0.0f) {
                    p.pose().rotateY(ry);
                    p.normal().rotateY(ry);
                } else if (rx == 0.0f && ry == 0.0f) {
                    p.pose().rotateZ(rz);
                    p.normal().rotateZ(rz);
                } else {
                    p.pose().rotateZYX(rz, ry, rx);
                    p.normal().rotateZYX(rz, ry, rx);
                }
            }
            if (this.xScale != 1.0f || this.yScale != 1.0f || this.zScale != 1.0f) {
                poseStack.scale(this.xScale, this.yScale, this.zScale);
            }
        } else {
            this.translateAndRotate(poseStack);
        }
        if (!this.skipDraw) {
            PoseStack.Pose lastPose = poseStack.last();
            if (!batchCubes
                    || !FastCuboidWriter.writeCompiledPart(buffer, lastPose, this.cubes, packedLight, packedOverlay, color)) {
                this.compile(lastPose, buffer, packedLight, packedOverlay, color);
            }
        }
        for (int i = 0, n = childArr.length; i < n; i++) {
            childArr[i].render(poseStack, buffer, packedLight, packedOverlay, color);
        }
        poseStack.popPose();
    }
}
