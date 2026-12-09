package com.ephemera.mixin.common.worldgen;

import com.ephemera.core.math.FastNoiseMath;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Hoists {@code perms} and replaces virtual {@code permute} / {@code permuteToGrad} calls and
 * {@code GradientNoise.Gradient} record dereferences in 26.3 {@link SmearedPerlinNoise#addToVolume}
 * with flat L1-resident primitive tables. Bit-exact float parity with vanilla 26.3.
 */
@Mixin(SmearedPerlinNoise.class)
abstract class SmearedPerlinNoiseFastMixin extends PerlinNoise {
	@Unique
	private static final ThreadLocal<VolumeScratch> EPHEMERA$SCRATCH = ThreadLocal.withInitial(VolumeScratch::new);

	protected SmearedPerlinNoiseFastMixin(RandomSource random) {
		super(random);
	}

	@Shadow
	private double computeFudgeY(double rawY, double yd) {
		throw new AssertionError();
	}

	/**
	 * @author Ephemera
	 * @reason Hoisted permutation array and flat gradient tables eliminate 12 virtual calls and 8 record chases per Y-cell transition.
	 */
	@Overwrite
	public void addToVolume(DensityBuffer output, DensityVolume volume, double xzScale, double yScale, float amplitude) {
		VolumeScratch cached = EPHEMERA$SCRATCH.get();
		// A custom DensityBuffer can reenter this sampler while receiving a value.
		VolumeScratch scratch = cached.inUse ? new VolumeScratch() : cached;
		scratch.inUse = true;
		try {
			ephemera$addToVolume(output, volume, xzScale, yScale, amplitude, scratch);
		} finally {
			scratch.inUse = false;
		}
	}

	@Unique
	private void ephemera$addToVolume(
		DensityBuffer output, DensityVolume volume, double xzScale, double yScale, float amplitude, VolumeScratch scratch
	) {
		byte[] p = this.perms;
		double ox = this.offsetX;
		double oy = this.offsetY;
		double oz = this.offsetZ;
		int sizeZ = volume.sizeZ();
		int sizeX = volume.sizeX();
		int sizeY = volume.sizeY();

		scratch.ensureCapacity(sizeX, sizeY);
		for (int ix = 0; ix < sizeX; ix++) {
			double x = wrap((double) volume.blockX(ix) * xzScale) + ox;
			int xi = Mth.floor(x);
			float xf = (float) (x - (double) xi);
			scratch.xFraction[ix] = xf;
			scratch.xFractionMinusOne[ix] = xf - 1.0f;
			scratch.xFade[ix] = Mth.smoothstep(xf);
			scratch.xPermutation0[ix] = p[xi & 255] & 255;
			scratch.xPermutation1[ix] = p[(xi + 1) & 255] & 255;
		}
		for (int iy = 0; iy < sizeY; iy++) {
			double rawY = (double) volume.blockY(iy) * yScale;
			double y = wrap(rawY) + oy;
			int yi = Mth.floor(y);
			double yd = y - (double) yi;
			scratch.yCells[iy] = yi;
			scratch.yFade[iy] = Mth.smoothstep((float) yd);
			// Smearing changes the gradient input while the fade uses the original fraction.
			scratch.yFraction[iy] = (float) (yd - computeFudgeY(rawY, yd));
		}

		float d000 = 0.0f, d100 = 0.0f, d010 = 0.0f, d110 = 0.0f;
		float d001 = 0.0f, d101 = 0.0f, d011 = 0.0f, d111 = 0.0f;
		float gy000 = 0.0f, gy100 = 0.0f, gy010 = 0.0f, gy110 = 0.0f;
		float gy001 = 0.0f, gy101 = 0.0f, gy011 = 0.0f, gy111 = 0.0f;

		int idx = 0;
		for (int iz = 0; iz < sizeZ; iz++) {
			double z = wrap((double) volume.blockZ(iz) * xzScale) + oz;
			int zi = Mth.floor(z);
			int zi1 = zi + 1;
			float zf = (float) (z - (double) zi);
			float zf1 = zf - 1.0f;
			float w = Mth.smoothstep(zf);

			for (int ix = 0; ix < sizeX; ix++) {
				float xf = scratch.xFraction[ix];
				float xf1 = scratch.xFractionMinusOne[ix];
				int px0 = scratch.xPermutation0[ix];
				int px1 = scratch.xPermutation1[ix];
				float u = scratch.xFade[ix];

				int prevYi = Integer.MIN_VALUE;
				for (int iy = 0; iy < sizeY; iy++) {
					int yi = scratch.yCells[iy];
					float yf = scratch.yFraction[iy];
					float v = scratch.yFade[iy];
					if (prevYi != yi) {
						int pxy00 = p[(px0 + yi) & 255] & 255;
						int pxy01 = p[(px0 + yi + 1) & 255] & 255;
						int pxy10 = p[(px1 + yi) & 255] & 255;
						int pxy11 = p[(px1 + yi + 1) & 255] & 255;

						int g000 = p[(pxy00 + zi) & 255];
						d000 = FastNoiseMath.gradDotXzF(g000, xf, zf);
						gy000 = FastNoiseMath.gradYF(g000);

						int g100 = p[(pxy10 + zi) & 255];
						d100 = FastNoiseMath.gradDotXzF(g100, xf1, zf);
						gy100 = FastNoiseMath.gradYF(g100);

						int g010 = p[(pxy01 + zi) & 255];
						d010 = FastNoiseMath.gradDotXzF(g010, xf, zf);
						gy010 = FastNoiseMath.gradYF(g010);

						int g110 = p[(pxy11 + zi) & 255];
						d110 = FastNoiseMath.gradDotXzF(g110, xf1, zf);
						gy110 = FastNoiseMath.gradYF(g110);

						int g001 = p[(pxy00 + zi1) & 255];
						d001 = FastNoiseMath.gradDotXzF(g001, xf, zf1);
						gy001 = FastNoiseMath.gradYF(g001);

						int g101 = p[(pxy10 + zi1) & 255];
						d101 = FastNoiseMath.gradDotXzF(g101, xf1, zf1);
						gy101 = FastNoiseMath.gradYF(g101);

						int g011 = p[(pxy01 + zi1) & 255];
						d011 = FastNoiseMath.gradDotXzF(g011, xf, zf1);
						gy011 = FastNoiseMath.gradYF(g011);

						int g111 = p[(pxy11 + zi1) & 255];
						d111 = FastNoiseMath.gradDotXzF(g111, xf1, zf1);
						gy111 = FastNoiseMath.gradYF(g111);

						prevYi = yi;
					}
					float yf1 = yf - 1.0f;
					output.addTo(idx++, amplitude * Mth.lerp3(
						u, v, w,
						d000 + gy000 * yf,
						d100 + gy100 * yf,
						d010 + gy010 * yf1,
						d110 + gy110 * yf1,
						d001 + gy001 * yf,
						d101 + gy101 * yf,
						d011 + gy011 * yf1,
						d111 + gy111 * yf1
					));
				}
			}
		}
	}

	static final class VolumeScratch {
		boolean inUse;
		int[] xPermutation0 = new int[0];
		int[] xPermutation1 = new int[0];
		float[] xFraction = new float[0];
		float[] xFractionMinusOne = new float[0];
		float[] xFade = new float[0];
		int[] yCells = new int[0];
		float[] yFraction = new float[0];
		float[] yFade = new float[0];

		void ensureCapacity(int sizeX, int sizeY) {
			if (xPermutation0.length < sizeX) {
				xPermutation0 = new int[sizeX];
				xPermutation1 = new int[sizeX];
				xFraction = new float[sizeX];
				xFractionMinusOne = new float[sizeX];
				xFade = new float[sizeX];
			}
			if (yCells.length < sizeY) {
				yCells = new int[sizeY];
				yFraction = new float[sizeY];
				yFade = new float[sizeY];
			}
		}
	}
}
