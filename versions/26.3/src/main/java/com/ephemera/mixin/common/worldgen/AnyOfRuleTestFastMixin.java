package com.ephemera.mixin.common.worldgen;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.AnyOfRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Replaces the enhanced-for loop in MC 26.3's {@link AnyOfRuleTest#test} with an indexed loop,
 * eliminating ~45 MB / 8s of {@code ImmutableCollections$ListItr} allocations on worker threads
 * during ore placement.
 */
@Mixin(AnyOfRuleTest.class)
abstract class AnyOfRuleTestFastMixin {
	@Shadow @Final private List<RuleTest> rules;

	/**
	 * @author Ephemera
	 * @reason Indexed loop over immutable {@code rules} list avoids per-block iterator allocation.
	 */
	@Overwrite
	public boolean test(BlockState state, BlockPos pos, RandomSource random) {
		List<RuleTest> list = this.rules;
		for (int i = 0, n = list.size(); i < n; i++) {
			if (list.get(i).test(state, pos, random)) {
				return true;
			}
		}
		return false;
	}
}
