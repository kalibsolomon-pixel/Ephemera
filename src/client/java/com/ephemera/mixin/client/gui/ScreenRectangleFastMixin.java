package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiBoundsCache;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3x2fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Eliminates per-call {@code Vector2f} (4x in {@code transformMaxBounds}, 2x in
 * {@code transformAxisAligned}) and redundant {@code ScreenRectangle}/{@code ScreenPosition}
 * allocations during GUI element/text bounds computation.
 */
@Mixin(ScreenRectangle.class)
abstract class ScreenRectangleFastMixin {
	@Shadow @Final private int width;
	@Shadow @Final private int height;

	@Shadow public abstract int left();
	@Shadow public abstract int top();

	/**
	 * @author Ephemera
	 * @reason Primitive-float transform with identity fast path avoids 2x Vector2f and redundant record allocations.
	 */
	@Overwrite
	public ScreenRectangle transformAxisAligned(Matrix3x2fc matrix) {
		float m00 = matrix.m00();
		float m01 = matrix.m01();
		float m10 = matrix.m10();
		float m11 = matrix.m11();
		float m20 = matrix.m20();
		float m21 = matrix.m21();
		int l = this.left();
		int t = this.top();
		int w = this.width;
		int h = this.height;
		if (m00 == 1.0f && m11 == 1.0f && m01 == 0.0f && m10 == 0.0f
			&& l >= -8_388_608 && l <= 8_388_608
			&& t >= -8_388_608 && t <= 8_388_608
			&& w >= -8_388_608 && w <= 8_388_608
			&& h >= -8_388_608 && h <= 8_388_608) {
			if (m20 == 0.0f && m21 == 0.0f) {
				return (ScreenRectangle) (Object) this;
			}
			int tx = (int) m20;
			int ty = (int) m21;
			if ((float) tx == m20 && (float) ty == m21
				&& tx >= -8_388_608 && tx <= 8_388_608
				&& ty >= -8_388_608 && ty <= 8_388_608) {
				return GuiBoundsCache.get(l + tx, t + ty, w, h);
			}
		}
		float fl = (float) l;
		float ft = (float) t;
		float fr = (float) (l + w);
		float fb = (float) (t + h);
		float x0 = m00 * fl + m10 * ft + m20;
		float y0 = m01 * fl + m11 * ft + m21;
		float x1 = m00 * fr + m10 * fb + m20;
		float y1 = m01 * fr + m11 * fb + m21;
		int nx = Mth.floor(x0);
		int ny = Mth.floor(y0);
		int nw = Mth.floor(x1 - x0);
		int nh = Mth.floor(y1 - y0);
		if (nx == l && ny == t && nw == w && nh == h) {
			return (ScreenRectangle) (Object) this;
		}
		return GuiBoundsCache.get(nx, ny, nw, nh);
	}

	/**
	 * @author Ephemera
	 * @reason Primitive-float transform with identity & axis-aligned fast paths avoids 4x Vector2f and redundant record allocations.
	 */
	@Overwrite
	public ScreenRectangle transformMaxBounds(Matrix3x2fc matrix) {
		float m00 = matrix.m00();
		float m01 = matrix.m01();
		float m10 = matrix.m10();
		float m11 = matrix.m11();
		float m20 = matrix.m20();
		float m21 = matrix.m21();
		int l = this.left();
		int t = this.top();
		int w = this.width;
		int h = this.height;
		if (m00 == 1.0f && m11 == 1.0f && m01 == 0.0f && m10 == 0.0f
			&& w >= 0 && w <= 8_388_608
			&& h >= 0 && h <= 8_388_608
			&& l >= -8_388_608 && l <= 8_388_608 - w
			&& t >= -8_388_608 && t <= 8_388_608 - h) {
			if (m20 == 0.0f && m21 == 0.0f) {
				return (ScreenRectangle) (Object) this;
			}
			int tx = (int) m20;
			int ty = (int) m21;
			if ((float) tx == m20 && (float) ty == m21
				&& tx >= -8_388_608 && tx <= 8_388_608
				&& ty >= -8_388_608 && ty <= 8_388_608) {
				return GuiBoundsCache.get(l + tx, t + ty, w, h);
			}
		}
		float fl = (float) l;
		float ft = (float) t;
		float fr = (float) (l + w);
		float fb = (float) (t + h);
		float minX;
		float maxX;
		float minY;
		float maxY;
		if (m01 == 0.0f && m10 == 0.0f) {
			float x0 = m00 * fl + m20;
			float x1 = m00 * fr + m20;
			float y0 = m11 * ft + m21;
			float y1 = m11 * fb + m21;
			minX = Math.min(x0, x1);
			maxX = Math.max(x0, x1);
			minY = Math.min(y0, y1);
			maxY = Math.max(y0, y1);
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
		int nx = Mth.floor(minX);
		int ny = Mth.floor(minY);
		int nw = Mth.ceil(maxX - minX);
		int nh = Mth.ceil(maxY - minY);
		if (nx == l && ny == t && nw == w && nh == h) {
			return (ScreenRectangle) (Object) this;
		}
		return GuiBoundsCache.get(nx, ny, nw, nh);
	}

	/**
	 * @author Ephemera
	 * @reason Returns existing operand on containment and reuses cached immutable ScreenRectangle instances.
	 */
	@Overwrite
	public @Nullable ScreenRectangle intersection(ScreenRectangle other) {
		int l0 = this.left();
		int t0 = this.top();
		int r0 = l0 + this.width;
		int b0 = t0 + this.height;
		int l1 = other.left();
		int t1 = other.top();
		int r1 = l1 + other.width();
		int b1 = t1 + other.height();
		int il = Math.max(l0, l1);
		int it = Math.max(t0, t1);
		int ir = Math.min(r0, r1);
		int ib = Math.min(b0, b1);
		if (il >= ir || it >= ib) {
			return null;
		}
		if (il == l0 && it == t0 && ir == r0 && ib == b0) {
			return (ScreenRectangle) (Object) this;
		}
		if (il == l1 && it == t1 && ir == r1 && ib == b1) {
			return other;
		}
		return GuiBoundsCache.get(il, it, ir - il, ib - it);
	}
}
