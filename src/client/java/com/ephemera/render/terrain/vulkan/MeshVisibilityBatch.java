package com.ephemera.render.terrain.vulkan;

import java.util.Arrays;

/** Reused by the render thread. Rejected frames must leave the previous GPU values intact. */
public final class MeshVisibilityBatch {
	private VulkanMeshSectionHandle[] handles = new VulkanMeshSectionHandle[128];
	private float[] values = new float[128];
	private int size;

	public void clear() {
		if (size == 0) return;
		Arrays.fill(handles, 0, size, null);
		size = 0;
	}

	public void add(VulkanMeshSectionHandle handle, float visibility) {
		// A section encountered twice must not produce overlapping Vulkan copy destinations.
		int index = handle.visibilityIndex;
		if (index < size && handles[index] == handle) {
			values[index] = visibility;
			return;
		}
		if (handle.lastVisibility == visibility) return;
		if (size == handles.length) {
			handles = Arrays.copyOf(handles, size * 2);
			values = Arrays.copyOf(values, size * 2);
		}
		handle.visibilityIndex = size;
		handles[size] = handle;
		values[size++] = visibility;
	}

	int size() { return size; }
	int slot(int index) { return handles[index].slot; }
	float value(int index) { return values[index]; }

	void uploaded() {
		for (int i = 0; i < size; i++) {
			handles[i].lastVisibility = values[i];
			handles[i] = null;
		}
		size = 0;
	}
}
