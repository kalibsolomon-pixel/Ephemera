package com.ephemera.render.backend;

import java.nio.ByteBuffer;
import java.util.AbstractList;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.RandomAccess;

/**
 * Reusable single-element {@link java.util.List} of {@link ByteBuffer} with a reusable
 * {@link Iterator}, avoiding {@code List.of(data)} ({@code ImmutableCollections$List12}) and
 * {@code ListItr} allocations on every render-thread {@code VulkanCommandEncoder.writeToBuffer}.
 * Always clear via {@link #clearRef()} in a {@code finally} block so no buffer reference is retained.
 */
public final class SingleByteBufferList extends AbstractList<ByteBuffer> implements RandomAccess, Iterator<ByteBuffer> {
	private ByteBuffer item;
	private boolean iterHasNext;

	public void setRef(ByteBuffer buf) {
		this.item = buf;
		this.iterHasNext = false;
	}

	public void clearRef() {
		this.item = null;
		this.iterHasNext = false;
	}

	@Override
	public ByteBuffer get(int index) {
		if (index != 0) {
			throw new IndexOutOfBoundsException(index);
		}
		return this.item;
	}

	@Override
	public int size() {
		return 1;
	}

	@Override
	public Iterator<ByteBuffer> iterator() {
		this.iterHasNext = true;
		return this;
	}

	@Override
	public boolean hasNext() {
		return this.iterHasNext;
	}

	@Override
	public ByteBuffer next() {
		if (!this.iterHasNext) {
			throw new NoSuchElementException();
		}
		this.iterHasNext = false;
		return this.item;
	}
}
