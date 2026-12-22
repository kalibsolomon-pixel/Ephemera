package com.ephemera.render.fastwrite;

import com.ephemera.render.terrain.VisibleSpriteTracker;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

/**
 * Immutable array-backed {@link BakedQuad} list shared directly across frames by
 * {@code CuboidItemModelWrapper} without per-frame {@code ArrayList.addAll} copies.
 * Carries precomputed translucency and position-validity flags so item submission and
 * {@link FastQuadWriter} skip per-quad scans and {@code List.get} bounds checks.
 */
public final class CachedItemQuadList extends AbstractList<BakedQuad> implements RandomAccess {
	public final BakedQuad[] array;
	public final boolean hasTranslucency;
	public final boolean allPositionsNonNull;
	/** The real normals of quads that do not face their direction, null for the others. Null if there are none. */
	final @Nullable Vector3fc @Nullable [] slanted;

	public CachedItemQuadList(BakedQuad[] array, boolean hasTranslucency, boolean allPositionsNonNull) {
		this(array, hasTranslucency, allPositionsNonNull, null);
	}

	public CachedItemQuadList(BakedQuad[] array, boolean hasTranslucency, boolean allPositionsNonNull, @Nullable Vector3fc @Nullable [] slanted) {
		this.slanted = slanted;
		this.array = array;
		this.hasTranslucency = hasTranslucency;
		this.allPositionsNonNull = allPositionsNonNull;
	}

	// Only the baked immutable list takes this path. Keep live vector references for model
	// integrations that adjust a position in place. Never retain pose, light, tint or foil state.
	private volatile org.joml.Vector3fc[] positions;
	private static final int[] NO_ANIMATED_SPRITES = new int[0];
	private int[] animatedSpriteIds = NO_ANIMATED_SPRITES;
	private int spriteGeneration = -1;
	private long stampedTick = Long.MIN_VALUE;

	org.joml.Vector3fc[] positions() {
		var result = positions;
		if (result == null) {
			result = new org.joml.Vector3fc[array.length * 4];
			for (int i = 0; i < array.length; i++) {
				BakedQuad q = array[i];
				result[i * 4] = q.position0();
				result[i * 4 + 1] = q.position1();
				result[i * 4 + 2] = q.position2();
				result[i * 4 + 3] = q.position3();
			}
			positions = result;
		}
		return result;
	}

	public void stampAllSprites() {
		long tick = VisibleSpriteTracker.atlasTick();
		if (stampedTick == tick) return;
		int generation = (int) (tick >>> 32);
		if (spriteGeneration != generation) {
			rebuildAnimatedSprites();
			spriteGeneration = generation;
		} else if (animatedSpriteIds.length == 0) {
			return;
		}
		for (int id : animatedSpriteIds) VisibleSpriteTracker.stampExternalId(id, generation);
		stampedTick = tick;
	}

	private void rebuildAnimatedSprites() {
		int[] ids = NO_ANIMATED_SPRITES;
		int count = 0;
		outer: for (BakedQuad quad : array) {
			var sprite = quad.materialInfo().sprite();
			int id = sprite == null ? -1 : VisibleSpriteTracker.idOf(sprite);
			if (id < 0) continue;
			for (int i = 0; i < count; i++) {
				if (ids[i] == id) continue outer;
			}
			if (count == ids.length) ids = Arrays.copyOf(ids, Math.max(1, count * 2));
			ids[count++] = id;
		}
		animatedSpriteIds = count == ids.length ? ids : Arrays.copyOf(ids, count);
	}

	// Partial consumers must not mark quads outside their range or suppress later ranges.
	void stampSprites(int start, int end) {
		if (start == 0 && end == array.length) {
			stampAllSprites();
			return;
		}
		long tick = VisibleSpriteTracker.atlasTick();
		if (stampedTick == tick) return;
		int generation = (int) (tick >>> 32);
		if (spriteGeneration == generation && animatedSpriteIds.length == 0) return;
		int previous = -1;
		for (int i = start; i < end; i++) {
			var sprite = array[i].materialInfo().sprite();
			int id = sprite == null ? -1 : VisibleSpriteTracker.idOf(sprite);
			if (id >= 0 && id != previous) VisibleSpriteTracker.stampExternalId(id, generation);
			previous = id;
		}
	}

	public static CachedItemQuadList of(List<BakedQuad> source, boolean hasTranslucency) {
		BakedQuad[] arr = source.toArray(new BakedQuad[0]);
		boolean nonNull = true;
		for (BakedQuad q : arr) {
			if (q == null || q.position0() == null || q.position1() == null || q.position2() == null || q.position3() == null) {
				nonNull = false;
				break;
			}
		}
		return new CachedItemQuadList(arr, hasTranslucency, nonNull);
	}

	@Override
	public BakedQuad get(int index) {
		return array[index];
	}

	@Override
	public int size() {
		return array.length;
	}
}
