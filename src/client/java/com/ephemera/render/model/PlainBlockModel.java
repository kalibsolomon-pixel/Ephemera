package com.ephemera.render.model;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.mixin.client.model.MultiPartChildrenAccessor;
import com.ephemera.mixin.client.model.SingleVariantPartAccessor;
import com.ephemera.mixin.client.model.WeightedVariantListAccessor;
import com.ephemera.render.fastwrite.CachedItemQuadList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.minecraft.client.renderer.block.dispatch.WeightedVariants;
import net.minecraft.client.renderer.block.dispatch.multipart.MultiPartModel;
import net.minecraft.client.renderer.block.model.BlockStateModelWrapper;
import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer;
import net.minecraft.client.resources.model.SimpleModelWrapper;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.util.random.Weighted;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

/**
 * The baked parts and quads of one block state, as used by block displays, minecarts, item frames
 * and carried blocks. Only models that consist of nothing but baked Minecraft quads qualify, because
 * those look the same each time. Everything else keeps the path of the installed renderer.
 */
public final class PlainBlockModel {
	private static final int MAX_DEPTH = 8;
	private static final Direction[] DIRECTIONS = Direction.values();
	private static final BlockStateModelPart[] NO_PARTS = new BlockStateModelPart[0];
	private static @Nullable Boolean unhooked;

	private final BlockStateModelPart[] parts;
	public final CachedItemQuadList quads;
	/** Of the variant that was picked, not of all of them. */
	public final boolean translucent;
	/** Handed to every submission. Nothing writes to a submitted list. */
	public final Parts submitted;

	private PlainBlockModel(BlockStateModelPart[] parts, CachedItemQuadList quads, boolean translucent) {
		this.parts = parts;
		this.quads = quads;
		this.translucent = translucent;
		this.submitted = new Parts();
		this.submitted.show(this);
	}

	/** Implemented by {@link BlockModelRenderState}. */
	public interface Target {
		void ephemera$showPlain(Matrix4fc transformation, PlainBlockModel model);
	}

	/** A part list that points at the parts of a {@link PlainBlockModel} without copying them. */
	public static final class Parts extends ObjectArrayList<BlockStateModelPart> {
		private @Nullable PlainBlockModel model;

		public Parts() {
			super(NO_PARTS, true);
		}

		public void show(PlainBlockModel model) {
			this.model = model;
			this.a = model.parts;
			this.size = model.parts.length;
		}

		/** The model, unless something else was put into the list since. */
		public @Nullable PlainBlockModel model() {
			PlainBlockModel shown = this.model;
			return shown != null && this.a == shown.parts && this.size == shown.parts.length ? shown : null;
		}

		/** Drops the shared array. The normal version would empty it for everyone. */
		@Override
		public void clear() {
			this.model = null;
			this.a = NO_PARTS;
			this.size = 0;
		}
	}

	public static @Nullable PlainBlockModel of(BlockStateModel model, RandomSource random) {
		if (!modelsUnhooked()) {
			return null;
		}
		// Checked before anything is collected: a modded model may not support that at all. A multipart
		// model only knows its children afterwards, and those can be modded too.
		boolean multipart = model.getClass() == MultiPartModel.class;
		if (!multipart && !isPlain(model, 0)) {
			return null;
		}
		List<BlockStateModelPart> collected = new ArrayList<>();
		try {
			model.collectParts(random, collected);
		} catch (RuntimeException unsupported) {
			return null;
		}
		if (multipart && !isPlain(model, 0)) {
			return null;
		}
		int flags = 0;
		List<BakedQuad> quads = new ArrayList<>();
		for (BlockStateModelPart part : collected) {
			if (!isPlainPart(part)) {
				return null;
			}
			for (Direction direction : DIRECTIONS) {
				quads.addAll(part.getQuads(direction));
			}
			quads.addAll(part.getQuads(null));
			flags |= part.materialFlags();
		}
		// Fabric lights slanted faces, such as those of plants and lanterns, by their real angle.
		Vector3fc[] slanted = null;
		for (int i = 0; i < quads.size(); i++) {
			BakedQuad quad = quads.get(i);
			Vector3f a = quad.position2().sub(quad.position0(), new Vector3f());
			Vector3f b = quad.position3().sub(quad.position1(), new Vector3f());
			Vector3f normal = a.cross(b).normalize();
			if (!normal.isFinite()) {
				return null;
			}
			if (normal.dot(quad.direction().getUnitVec3f()) < .99999f) {
				if (slanted == null) slanted = new Vector3fc[quads.size()];
				slanted[i] = normal;
			}
		}
		return new PlainBlockModel(collected.toArray(NO_PARTS),
			new CachedItemQuadList(quads.toArray(new BakedQuad[0]), false, true, slanted), (flags & BakedQuad.FLAG_TRANSLUCENT) != 0);
	}

	private static boolean isPlain(@Nullable Object model, int depth) {
		if (model == null || depth > MAX_DEPTH) {
			return false;
		}
		Class<?> type = model.getClass();
		if (type == SingleVariant.class) {
			return model instanceof SingleVariantPartAccessor single && isPlainPart(single.ephemera$part());
		}
		if (type == WeightedVariants.class) {
			if (!(model instanceof WeightedVariantListAccessor weighted)) {
				return false;
			}
			for (Weighted<BlockStateModel> entry : weighted.ephemera$variants().unwrap()) {
				if (!isPlain(entry.value(), depth + 1)) {
					return false;
				}
			}
			return true;
		}
		if (type == MultiPartModel.class) {
			List<BlockStateModel> children = model instanceof MultiPartChildrenAccessor multi ? multi.ephemera$children() : null;
			if (children == null) {
				return false;
			}
			for (BlockStateModel child : children) {
				if (!isPlain(child, depth + 1)) {
					return false;
				}
			}
			return true;
		}
		return false;
	}

	private static boolean isPlainPart(@Nullable BlockStateModelPart part) {
		return part != null && part.getClass() == SimpleModelWrapper.class
			&& ((SimpleModelWrapper) part).quads() instanceof QuadCollection quads
			&& quads.getClass() == QuadCollection.class;
	}

	private static boolean modelsUnhooked() {
		Boolean known = unhooked;
		if (known == null) {
			// Set by mods that bring their own block renderer, which may draw plain models differently.
			known = FabricLoader.getInstance().getAllMods().stream()
				.noneMatch(mod -> mod.getMetadata().containsCustomValue("fabric-renderer-api-v1:contains_renderer"));
			for (Class<?> type : List.of(BlockStateModelWrapper.class, BlockModelRenderState.class, BlockModelFeatureRenderer.class, SingleVariant.class,
					WeightedVariants.class, MultiPartModel.class, SimpleModelWrapper.class, QuadCollection.class)) {
				known &= !ClientMixinIntrospection.hasHooksBesidesFabric(type);
			}
			unhooked = known;
		}
		return known;
	}
}
