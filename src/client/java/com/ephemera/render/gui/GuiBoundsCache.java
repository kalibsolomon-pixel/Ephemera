package com.ephemera.render.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3x2fc;

/**
 * Render-thread L1-resident 2-way set-associative cache of immutable {@link ScreenRectangle}
 * instances keyed by a single packed 64-bit {@code (x, y, width, height)} key (zero object
 * dereference on lookup, eliminating grid-slot conflict misses in inventory/HUD screens) plus
 * allocation-free transform+scissor bounds computation.
 */
public final class GuiBoundsCache {
	private static final int SETS = 512;
	private static final int SLOTS = SETS * 2;
	private static final long[] KEYS = new long[SLOTS];
	private static final ScreenRectangle[] VALS = new ScreenRectangle[SLOTS];
	private static final byte[] VICTIM = new byte[SETS];

	private GuiBoundsCache() {}

	public static ScreenRectangle get(int x, int y, int width, int height) {
		if (x == 0 && y == 0 && width == 0 && height == 0) {
			return ScreenRectangle.empty();
		}
		int bx = x + 32768;
		int by = y + 32768;
		if (((bx | by | width | height) >>> 16) != 0 || !RenderSystem.isOnRenderThread()) {
			return new ScreenRectangle(x, y, width, height);
		}
		long key = ((long) bx << 48) | ((long) by << 32) | ((long) width << 16) | (long) height;
		int h = (int) (key ^ (key >>> 32));
		int set = ((h ^ (h >>> 16)) * 0x9E3779B9) >>> (32 - 9);
		int s0 = set << 1;
		if (KEYS[s0] == key) {
			ScreenRectangle hit = VALS[s0];
			if (hit != null) {
				VICTIM[set] = 1;
				return hit;
			}
		}
		int s1 = s0 + 1;
		if (KEYS[s1] == key) {
			ScreenRectangle hit = VALS[s1];
			if (hit != null) {
				VICTIM[set] = 0;
				return hit;
			}
		}
		int victim = VICTIM[set] & 1;
		int slot = s0 + victim;
		VICTIM[set] = (byte) (victim ^ 1);
		ScreenRectangle created = new ScreenRectangle(x, y, width, height);
		KEYS[slot] = key;
		VALS[slot] = created;
		return created;
	}

	public static @Nullable ScreenRectangle computeBounds(
		int x0, int y0, int x1, int y1, Matrix3x2fc pose, @Nullable ScreenRectangle scissorArea
	) {
		int l = x0;
		int t = y0;
		int w = x1 - x0;
		int h = y1 - y0;
		float m00 = pose.m00();
		float m01 = pose.m01();
		float m10 = pose.m10();
		float m11 = pose.m11();
		float m20 = pose.m20();
		float m21 = pose.m21();
		int nx;
		int ny;
		int nw;
		int nh;
		if (m00 == 1.0f && m11 == 1.0f && m01 == 0.0f && m10 == 0.0f
			&& w >= 0 && w <= 33_554_432
			&& h >= 0 && h <= 33_554_432) {
			int tx = (int) m20;
			int ty = (int) m21;
			if ((float) tx == m20 && (float) ty == m21
				&& tx >= -16_777_216 && tx <= 16_777_216
				&& ty >= -16_777_216 && ty <= 16_777_216
				&& l >= -16_777_216 && l <= 16_777_216 - w
				&& t >= -16_777_216 && t <= 16_777_216 - h
				&& l + tx >= -16_777_216 && l + tx <= 16_777_216 - w
				&& t + ty >= -16_777_216 && t + ty <= 16_777_216 - h) {
				nx = l + tx;
				ny = t + ty;
				nw = w;
				nh = h;
			} else {
				float tx0 = (float) l + m20;
				float tx1 = (float) (l + w) + m20;
				float ty0 = (float) t + m21;
				float ty1 = (float) (t + h) + m21;
				nx = Mth.floor(tx0);
				ny = Mth.floor(ty0);
				nw = Mth.ceil(tx1 - tx0);
				nh = Mth.ceil(ty1 - ty0);
			}
		} else {
			float fl = (float) l;
			float ft = (float) t;
			float fr = (float) (l + w);
			float fb = (float) (t + h);
			float minX;
			float maxX;
			float minY;
			float maxY;
			if (m01 == 0.0f && m10 == 0.0f) {
				float tx0 = m00 * fl + m20;
				float tx1 = m00 * fr + m20;
				float ty0 = m11 * ft + m21;
				float ty1 = m11 * fb + m21;
				minX = Math.min(tx0, tx1);
				maxX = Math.max(tx0, tx1);
				minY = Math.min(ty0, ty1);
				maxY = Math.max(ty0, ty1);
			} else {
				float x00 = m00 * fl + m10 * ft + m20;
				float y00 = m01 * fl + m11 * ft + m21;
				float x10 = m00 * fr + m10 * ft + m20;
				float y10 = m01 * fr + m11 * ft + m21;
				float x01 = m00 * fl + m10 * fb + m20;
				float y01 = m01 * fl + m11 * fb + m21;
				float x11 = m00 * fr + m10 * fb + m20;
				float y11 = m01 * fr + m11 * fb + m21;
				minX = Math.min(Math.min(x00, x01), Math.min(x10, x11));
				maxX = Math.max(Math.max(x00, x01), Math.max(x10, x11));
				minY = Math.min(Math.min(y00, y01), Math.min(y10, y11));
				maxY = Math.max(Math.max(y00, y01), Math.max(y10, y11));
			}
			nx = Mth.floor(minX);
			ny = Mth.floor(minY);
			nw = Mth.ceil(maxX - minX);
			nh = Mth.ceil(maxY - minY);
		}
		if (scissorArea != null) {
			int sl = scissorArea.left();
			int st = scissorArea.top();
			int sr = scissorArea.right();
			int sb = scissorArea.bottom();
			int il = Math.max(sl, nx);
			int it = Math.max(st, ny);
			int ir = Math.min(sr, nx + nw);
			int ib = Math.min(sb, ny + nh);
			if (il >= ir || it >= ib) {
				return null;
			}
			if (il == sl && it == st && ir == sr && ib == sb) {
				return scissorArea;
			}
			nx = il;
			ny = it;
			nw = ir - il;
			nh = ib - it;
		}
		return get(nx, ny, nw, nh);
	}
}
