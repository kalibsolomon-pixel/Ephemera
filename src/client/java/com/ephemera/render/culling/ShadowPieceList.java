package com.ephemera.render.culling;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Spliterator;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.phys.shapes.Shapes;

/**
 * Pooled {@link ArrayList} subclass backing {@link EntityRenderState#shadowPieces} with primitive
 * {@code (rx, ry, rz, alpha)} storage for full-cube shadow pieces ({@link Shapes#block()}).
 *
 * <p>Eliminates per-frame {@link EntityRenderState.ShadowPiece} record allocation churn on moving
 * entities while remaining 100% transparent to vanilla fallback code and foreign mods: any standard
 * {@code List} read or mutation lazily materializes exact immutable {@code ShadowPiece} records
 * into the backing {@code ArrayList} and drops out of fast mode until {@link #clear()} /
 * {@link #resetFast()} recycles the list for the next frame.
 */
public final class ShadowPieceList extends ArrayList<EntityRenderState.ShadowPiece> {
	public static final int STRIDE = 4;
	private static final int INITIAL_PIECES = 16;

	private float[] data;
	private int fastCount;
	private boolean fastMode = true;

	public ShadowPieceList() {
		super(0);
		this.data = new float[INITIAL_PIECES * STRIDE];
	}

	/** True while all stored pieces live in {@link #rawData()} as full-cube shadows. */
	public boolean isFastMode() {
		return this.fastMode;
	}

	/** Piece count when {@link #isFastMode()} is true. */
	public int fastSize() {
		return this.fastCount;
	}

	/** Packed {@code [rx, ry, rz, alpha]} quadruples for indices {@code 0..fastSize()-1}. */
	public float[] rawData() {
		return this.data;
	}

	public void ensureFastCapacity(int minPieces) {
		if (!this.fastMode || minPieces <= 0) {
			return;
		}
		int needed = minPieces * STRIDE;
		if (needed > this.data.length) {
			int next = Math.max(needed, this.data.length << 1);
			this.data = Arrays.copyOf(this.data, next);
		}
	}

	/** Zero-allocation append of a full-cube shadow piece ({@link Shapes#block()}). */
	public void addFullCube(float rx, float ry, float rz, float alpha) {
		if (!this.fastMode) {
			super.add(new EntityRenderState.ShadowPiece(rx, ry, rz, Shapes.block(), alpha));
			return;
		}
		int count = this.fastCount;
		int base = count * STRIDE;
		float[] arr = this.data;
		if (base + STRIDE > arr.length) {
			arr = Arrays.copyOf(arr, Math.max(base + STRIDE, arr.length << 1));
			this.data = arr;
		}
		arr[base] = rx;
		arr[base + 1] = ry;
		arr[base + 2] = rz;
		arr[base + 3] = alpha;
		this.fastCount = count + 1;
	}

	/** Clears all pieces and returns the list to zero-allocation fast mode. */
	public void resetFast() {
		this.fastCount = 0;
		if (!this.fastMode) {
			super.clear();
			this.fastMode = true;
		}
	}

	/** Trims overgrown primitive scratch buffers when recycled into the pool. */
	void trimForPool(int maxRetainedPieces) {
		resetFast();
		if (this.data.length > maxRetainedPieces * STRIDE) {
			this.data = new float[INITIAL_PIECES * STRIDE];
		}
	}

	private void materialize() {
		if (!this.fastMode) {
			return;
		}
		this.fastMode = false;
		int count = this.fastCount;
		this.fastCount = 0;
		if (count > 0) {
			super.ensureCapacity(count);
			float[] arr = this.data;
			var fullCube = Shapes.block();
			for (int i = 0; i < count; i++) {
				int base = i * STRIDE;
				super.add(new EntityRenderState.ShadowPiece(arr[base], arr[base + 1], arr[base + 2], fullCube, arr[base + 3]));
			}
		}
	}

	@Override
	public int size() {
		return this.fastMode ? this.fastCount : super.size();
	}

	@Override
	public boolean isEmpty() {
		return this.fastMode ? this.fastCount == 0 : super.isEmpty();
	}

	@Override
	public void clear() {
		resetFast();
	}

	@Override
	public EntityRenderState.ShadowPiece get(int index) {
		if (this.fastMode) materialize();
		return super.get(index);
	}

	@Override
	public EntityRenderState.ShadowPiece getFirst() {
		if (this.fastMode) materialize();
		return super.getFirst();
	}

	@Override
	public EntityRenderState.ShadowPiece getLast() {
		if (this.fastMode) materialize();
		return super.getLast();
	}

	@Override
	public EntityRenderState.ShadowPiece set(int index, EntityRenderState.ShadowPiece element) {
		if (this.fastMode) materialize();
		return super.set(index, element);
	}

	@Override
	public boolean add(EntityRenderState.ShadowPiece e) {
		if (this.fastMode) materialize();
		return super.add(e);
	}

	@Override
	public void add(int index, EntityRenderState.ShadowPiece element) {
		if (this.fastMode) materialize();
		super.add(index, element);
	}

	@Override
	public boolean addAll(Collection<? extends EntityRenderState.ShadowPiece> c) {
		if (this.fastMode) materialize();
		return super.addAll(c);
	}

	@Override
	public boolean addAll(int index, Collection<? extends EntityRenderState.ShadowPiece> c) {
		if (this.fastMode) materialize();
		return super.addAll(index, c);
	}

	@Override
	public EntityRenderState.ShadowPiece remove(int index) {
		if (this.fastMode) materialize();
		return super.remove(index);
	}

	@Override
	public boolean remove(Object o) {
		if (this.fastMode) materialize();
		return super.remove(o);
	}

	@Override
	public boolean removeAll(Collection<?> c) {
		if (this.fastMode) materialize();
		return super.removeAll(c);
	}

	@Override
	public boolean retainAll(Collection<?> c) {
		if (this.fastMode) materialize();
		return super.retainAll(c);
	}

	@Override
	public boolean removeIf(Predicate<? super EntityRenderState.ShadowPiece> filter) {
		if (this.fastMode) materialize();
		return super.removeIf(filter);
	}

	@Override
	public void replaceAll(UnaryOperator<EntityRenderState.ShadowPiece> operator) {
		if (this.fastMode) materialize();
		super.replaceAll(operator);
	}

	@Override
	public void sort(Comparator<? super EntityRenderState.ShadowPiece> c) {
		if (this.fastMode) materialize();
		super.sort(c);
	}

	@Override
	public boolean contains(Object o) {
		if (this.fastMode) materialize();
		return super.contains(o);
	}

	@Override
	public int indexOf(Object o) {
		if (this.fastMode) materialize();
		return super.indexOf(o);
	}

	@Override
	public int lastIndexOf(Object o) {
		if (this.fastMode) materialize();
		return super.lastIndexOf(o);
	}

	@Override
	public Object[] toArray() {
		if (this.fastMode) materialize();
		return super.toArray();
	}

	@Override
	public <T> T[] toArray(T[] a) {
		if (this.fastMode) materialize();
		return super.toArray(a);
	}

	@Override
	public Iterator<EntityRenderState.ShadowPiece> iterator() {
		if (this.fastMode) materialize();
		return super.iterator();
	}

	@Override
	public ListIterator<EntityRenderState.ShadowPiece> listIterator() {
		if (this.fastMode) materialize();
		return super.listIterator();
	}

	@Override
	public ListIterator<EntityRenderState.ShadowPiece> listIterator(int index) {
		if (this.fastMode) materialize();
		return super.listIterator(index);
	}

	@Override
	public Spliterator<EntityRenderState.ShadowPiece> spliterator() {
		if (this.fastMode) materialize();
		return super.spliterator();
	}

	@Override
	public void forEach(Consumer<? super EntityRenderState.ShadowPiece> action) {
		if (this.fastMode) materialize();
		super.forEach(action);
	}

	@Override
	public List<EntityRenderState.ShadowPiece> subList(int fromIndex, int toIndex) {
		if (this.fastMode) materialize();
		return super.subList(fromIndex, toIndex);
	}

	@Override
	public boolean equals(Object o) {
		if (this.fastMode) materialize();
		return super.equals(o);
	}

	@Override
	public int hashCode() {
		if (this.fastMode) materialize();
		return super.hashCode();
	}

	@Override
	public EntityRenderState.ShadowPiece removeFirst() {
		if (this.fastMode) materialize();
		return super.removeFirst();
	}

	@Override
	public EntityRenderState.ShadowPiece removeLast() {
		if (this.fastMode) materialize();
		return super.removeLast();
	}

	@Override
	public Object clone() {
		if (this.fastMode) materialize();
		ShadowPieceList copy = (ShadowPieceList) super.clone();
		copy.data = Arrays.copyOf(this.data, this.data.length);
		return copy;
	}

	@Override
	public String toString() {
		if (this.fastMode) materialize();
		return super.toString();
	}
}
