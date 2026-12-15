package com.ephemera.render.culling;

import net.minecraft.client.renderer.entity.state.ArmorStandRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;

/**
 * Immutable empty {@link ItemStackRenderState} singleton shared across freshly constructed vanilla
 * {@code LivingEntityRenderState} ({@code headItem}) and {@code ArmedEntityRenderState}
 * ({@code leftHandItemState}, {@code rightHandItemState}) instances until a non-empty item is
 * actually extracted.
 *
 * <p>{@link ArmorStandRenderState} (mutated directly by {@code SmithingScreen}) and all non-vanilla
 * modded render-state subclasses always receive a dedicated mutable {@link ItemStackRenderState}
 * so third-party code that bypasses vanilla extractors can never mutate the shared singleton.
 */
public final class SharedEmptyItemRenderState {
	public static final ItemStackRenderState INSTANCE = new ItemStackRenderState();

	private static final ClassValue<Boolean> CAN_SHARE = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			if (ArmorStandRenderState.class.isAssignableFrom(type)) {
				return Boolean.FALSE;
			}
			return type.getName().startsWith("net.minecraft.") ? Boolean.TRUE : Boolean.FALSE;
		}
	};

	private SharedEmptyItemRenderState() {}

	public static boolean canShare(Class<?> renderStateClass) {
		return CAN_SHARE.get(renderStateClass);
	}

	public static ItemStackRenderState sharedOrNew(Class<?> renderStateClass) {
		return CAN_SHARE.get(renderStateClass) ? INSTANCE : new ItemStackRenderState();
	}
}
