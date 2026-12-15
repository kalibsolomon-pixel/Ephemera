package com.ephemera.mixin.common;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.InsideBlockEffectType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Eliminates empty {@code ArrayList.addAll -> toArray() -> Arrays.copyOf(0)} allocations inside
 * {@code InsideBlockEffectApplier$StepBasedCollector.flushStep()} (~2.6–4.2 MB / 6 s on the
 * server thread) by guarding empties and appending non-empty lists with indexed loops.
 */
@Mixin(InsideBlockEffectApplier.StepBasedCollector.class)
abstract class InsideBlockEffectCollectorFastMixin {
	@Shadow @Final private static InsideBlockEffectType[] APPLY_ORDER;
	@Shadow @Final private Map<InsideBlockEffectType, List<Consumer<Entity>>> beforeEffectsInStep;
	@Shadow @Final private Map<InsideBlockEffectType, List<Consumer<Entity>>> afterEffectsInStep;
	@Shadow @Final private List<Consumer<Entity>> finalEffects;
	@Shadow @Final private Set<InsideBlockEffectType> effectsInStep;

	/**
	 * @author Ephemera
	 * @reason Preserves exact vanilla flush order while skipping empty {@code addAll} calls
	 *         (which otherwise allocate {@code Object[0]} twice per effect type per entity step).
	 */
	@Overwrite
	private void flushStep() {
		InsideBlockEffectType[] order = APPLY_ORDER;
		List<Consumer<Entity>> out = this.finalEffects;
		for (int t = 0; t < order.length; t++) {
			InsideBlockEffectType type = order[t];
			List<Consumer<Entity>> before = this.beforeEffectsInStep.get(type);
			int beforeSize = before.size();
			if (beforeSize > 0) {
				for (int i = 0; i < beforeSize; i++) {
					out.add(before.get(i));
				}
				before.clear();
			}
			if (this.effectsInStep.remove(type)) {
				out.add(type.effect());
			}
			List<Consumer<Entity>> after = this.afterEffectsInStep.get(type);
			int afterSize = after.size();
			if (afterSize > 0) {
				for (int i = 0; i < afterSize; i++) {
					out.add(after.get(i));
				}
				after.clear();
			}
		}
	}
}
