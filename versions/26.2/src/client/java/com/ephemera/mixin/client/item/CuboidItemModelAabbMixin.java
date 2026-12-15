package com.ephemera.mixin.client.item;

import com.ephemera.render.item.CuboidAabbCacheOwner;
import com.ephemera.render.item.ItemStackAabbAccess;
import com.ephemera.render.item.TickInvariantItemModel;
import java.util.List;
import net.minecraft.client.color.item.ItemTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.item.CuboidItemModelWrapper;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Caches the immutable per-{@link ItemDisplayContext} bounding box of a
 * {@link CuboidItemModelWrapper} so repeated dropped/held item extractions reuse the exact
 * {@link AABB} computed by vanilla without re-running {@code visitExtents()}, and classifies
 * whether its tint sources are purely stack/constant-derived for cross-tick GUI state caching.
 */
@Mixin(CuboidItemModelWrapper.class)
public abstract class CuboidItemModelAabbMixin implements CuboidAabbCacheOwner, TickInvariantItemModel {
	@Shadow @Final private List<ItemTintSource> tints;

	@Unique private static final int EPHEMERA$DISPLAY_CONTEXT_COUNT = ItemDisplayContext.values().length;
	@Unique private @Nullable AABB @Nullable [] ephemera$cachedAabbs;
	@Unique private boolean ephemera$tickInvariant;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$classifyTickInvariance(CallbackInfo ci) {
		List<ItemTintSource> list = this.tints;
		if (list == null || list.isEmpty()) {
			this.ephemera$tickInvariant = true;
			return;
		}
		boolean pure = true;
		for (int i = 0, n = list.size(); i < n; i++) {
			ItemTintSource src = list.get(i);
			if (src == null) {
				pure = false;
				break;
			}
			// Every vanilla ItemTintSource except TeamColor derives solely from stack components or constants.
			String cls = src.getClass().getName();
			if (!cls.startsWith("net.minecraft.client.color.item.") || cls.endsWith(".TeamColor")) {
				pure = false;
				break;
			}
		}
		this.ephemera$tickInvariant = pure;
	}

	@Override
	public boolean ephemera$isTickInvariant() {
		return this.ephemera$tickInvariant;
	}

	@Override
	public @Nullable AABB ephemera$getCachedAabb(ItemDisplayContext context) {
		AABB[] arr = this.ephemera$cachedAabbs;
		return arr != null ? arr[context.ordinal()] : null;
	}

	@Override
	public void ephemera$putCachedAabb(ItemDisplayContext context, AABB aabb) {
		AABB[] arr = this.ephemera$cachedAabbs;
		if (arr == null) {
			arr = new AABB[EPHEMERA$DISPLAY_CONTEXT_COUNT];
			this.ephemera$cachedAabbs = arr;
		}
		arr[context.ordinal()] = aabb;
	}

	@Inject(method = "update", at = @At("RETURN"))
	private void ephemera$stampCachedAabb(
		ItemStackRenderState state,
		ItemStack stack,
		ItemModelResolver resolver,
		ItemDisplayContext displayContext,
		ClientLevel level,
		ItemOwner owner,
		int seed,
		CallbackInfo ci
	) {
		if (displayContext != null && (Object) state instanceof ItemStackAabbAccess access) {
			access.ephemera$attachCuboidAabb(this, displayContext, ephemera$getCachedAabb(displayContext));
		}
	}
}
