package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.XoroshiroPositionalFastAccess;
import net.minecraft.SharedConstants;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialRules.DensityGetter;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(OreVeinRule.class)
abstract class OreVeinRuleFastMixin {
	@Shadow @Final private BlockState oreBlock;
	@Shadow @Final private BlockState rawOreBlock;
	@Shadow @Final private BlockState fillerBlock;
	@Shadow @Final private float rawOreChance;
	@Shadow @Final private DensityFunction density;
	@Shadow @Final private DensityFunction richness;
	@Shadow @Final private DensityFunction fillerGap;

	/**
	 * @author Ephemera
	 * @reason Evaluate Xoroshiro float draws directly from the positional seeds.
	 */
	@Overwrite
	public RuleEvaluator compile(MaterialRuleContext context) {
		if (SharedConstants.DEBUG_DISABLE_ORE_VEINS) {
			return (x, y, z) -> null;
		}
		BlockState rejected = SharedConstants.DEBUG_ORE_VEINS ? Blocks.AIR.defaultBlockState() : null;
		DensityGetter densityGetter = context.getDensitiesInChunk(this.density, true);
		DensityGetter richnessGetter = context.getDensitiesInChunk(this.richness, true);
		DensityGetter gapGetter = context.getDensitiesInChunk(this.fillerGap, false);
		PositionalRandomFactory randomFactory = context.getOrCreateRandomFactory(Identifier.withDefaultNamespace("ore"));
		BlockState filler = SharedConstants.DEBUG_ORE_VEINS ? Blocks.OAK_BUTTON.defaultBlockState() : this.fillerBlock;

		if (randomFactory instanceof XoroshiroPositionalFastAccess fast) {
			long seedLo = fast.ephemera$seedLo();
			long seedHi = fast.ephemera$seedHi();
			return (x, y, z) -> {
				float density = densityGetter.get();
				if (!(density > 0.0F)) {
					return rejected;
				}
				long lo = Mth.getSeed(x, y, z) ^ seedLo;
				long hi = seedHi;
				if ((lo | hi) == 0L) {
					lo = -7046029254386353131L;
					hi = 7640891576956012809L;
				}
				long first = Long.rotateLeft(lo + hi, 17) + lo;
				if ((float) (first >>> 40) * 0x1.0p-24F > density) {
					return rejected;
				}
				float richness = richnessGetter.get();
				long mixed = hi ^ lo;
				lo = Long.rotateLeft(lo, 49) ^ mixed ^ (mixed << 21);
				hi = Long.rotateLeft(mixed, 28);
				long second = Long.rotateLeft(lo + hi, 17) + lo;
				if ((float) (second >>> 40) * 0x1.0p-24F < richness && gapGetter.get() < 0.0F) {
					mixed = hi ^ lo;
					lo = Long.rotateLeft(lo, 49) ^ mixed ^ (mixed << 21);
					hi = Long.rotateLeft(mixed, 28);
					long third = Long.rotateLeft(lo + hi, 17) + lo;
					return (float) (third >>> 40) * 0x1.0p-24F < this.rawOreChance ? this.rawOreBlock : this.oreBlock;
				}
				return filler;
			};
		}

		return (x, y, z) -> {
			float density = densityGetter.get();
			if (!(density > 0.0F)) {
				return rejected;
			}
			RandomSource random = randomFactory.at(x, y, z);
			if (random.nextFloat() > density) {
				return rejected;
			}
			float richness = richnessGetter.get();
			if (random.nextFloat() < richness && gapGetter.get() < 0.0F) {
				return random.nextFloat() < this.rawOreChance ? this.rawOreBlock : this.oreBlock;
			}
			return filler;
		};
	}
}
