package com.ephemera.render.instancing;

import com.ephemera.engine.common.GameNames;
import com.ephemera.core.render.InstanceRecordLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

/**
 * Immutable local-space geometry of a vanilla {@link ModelPart} tree, baked for instanced drawing.
 *
 * <p>Parts are listed in the depth-first pre-order of {@code ModelPart.render}: a part's cubes come
 * before its children, and children follow {@code children.values()}. Every part with cubes gets
 * a drawable index; its vertices carry that index and the face's normal code. Vertices are the
 * cube polygons' own {@code worldX/Y/Z} and UVs, so inflation, face subsets and mirrored winding
 * are reproduced exactly. A tree with a {@code Cube} subclass or a non-quad or non-axis polygon is
 * not baked and keeps the CPU path.
 */
public final class ModelGeometry {
	/** {@code Position RGB32_FLOAT, UV0 RG32_FLOAT, PartFace RG16_SINT}. */
	public static final int VERTEX_BYTES = 24;
	/** Parts with more drawable parts than this stay on the CPU path. */
	public static final int MAX_DRAWABLE_PARTS = 1024;

	private static final VarHandle CUBES;
	private static final VarHandle CHILDREN;

	static {
		try {
			MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(ModelPart.class, MethodHandles.lookup());
			CUBES = lookup.findVarHandle(ModelPart.class, GameNames.member("cubes"), List.class);
			CHILDREN = lookup.findVarHandle(ModelPart.class, GameNames.member("children"), Map.class);
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	final ModelPart root;
	/** Depth-first pre-order. */
	final ModelPart[] parts;
	final int[] depth;
	/** Exclusive end of each part's subtree in {@link #parts}. */
	final int[] subtreeEnd;
	/** Drawable index of each part, or {@code -1} when it has no cubes. */
	final int[] drawable;
	/**
	 * Semantic humanoid limb code for exact-value pose sharing:
	 * {@code 0=root, 1=head(depth 1), 2=hat(depth 2 under head), 3=body(depth 1),
	 * 4=right_arm(depth 1), 5=left_arm(depth 1), 6=right_leg(depth 1), 7=left_leg(depth 1), -1=other}.
	 */
	final byte[] semanticPart;
	final boolean hasSemanticLimbs;
	final int drawableParts;
	final int vertexCount;
	final int quadCount;
	/** Little-endian vertex data, {@link #VERTEX_BYTES} per vertex. */
	final ByteBuffer vertices;

	// Identity snapshot for mutation detection.
	private final List<?>[] cubeLists;
	private final Map<?, ?>[] childMaps;
	private final ModelPart[][] children;
	private final ModelPart.Cube[] cubes;
	private final ModelPart.Polygon[][] polygonArrays;
	private final ModelPart.Polygon[] polygons;
	private final ModelPart.Vertex[][] vertexArrays;
	private final ModelPart.Vertex[] vertexFlat;

	/** Arena placement, owned by {@link ModelGeometryCache}. */
	int baseVertex = -1;
	private long validatedStamp;

	private static final ModelPart[] EMPTY_PARTS = new ModelPart[0];
	private static final int[] EMPTY_INTS = new int[0];
	private static final byte[] EMPTY_BYTES = new byte[0];

	private ModelGeometry(ModelPart root, ModelPart[] parts, int[] depth, int[] subtreeEnd, int[] drawable,
			byte[] semanticPart, boolean hasSemanticLimbs, int drawableParts,
			List<?>[] cubeLists, Map<?, ?>[] childMaps, ModelPart[][] children, ModelPart.Cube[] cubes,
			ModelPart.Polygon[][] polygonArrays, ModelPart.Polygon[] polygons, ModelPart.Vertex[][] vertexArrays, ByteBuffer vertices) {
		this.root = root;
		this.parts = parts;
		this.depth = depth;
		this.subtreeEnd = subtreeEnd;
		this.drawable = drawable;
		this.semanticPart = semanticPart;
		this.hasSemanticLimbs = hasSemanticLimbs;
		this.drawableParts = drawableParts;
		this.cubeLists = cubeLists;
		this.childMaps = childMaps;
		this.children = children;
		this.cubes = cubes;
		this.polygonArrays = polygonArrays;
		this.polygons = polygons;
		this.vertexArrays = vertexArrays;
		this.vertexFlat = new ModelPart.Vertex[polygons.length * 4];
		for (int q = 0; q < polygons.length; q++) {
			System.arraycopy(vertexArrays[q], 0, vertexFlat, q * 4, 4);
		}
		this.vertices = vertices;
		this.vertexCount = polygons.length * 4;
		this.quadCount = polygons.length;
	}

	/** Single-part geometry descriptor for a static baked held item stored in the shared vertex arena. */
	private ModelGeometry(int quadCount, int baseVertex) {
		this.root = null;
		this.parts = EMPTY_PARTS;
		this.depth = EMPTY_INTS;
		this.subtreeEnd = EMPTY_INTS;
		this.drawable = EMPTY_INTS;
		this.semanticPart = EMPTY_BYTES;
		this.hasSemanticLimbs = false;
		this.drawableParts = 1;
		this.cubeLists = null;
		this.childMaps = null;
		this.children = null;
		this.cubes = null;
		this.polygonArrays = null;
		this.polygons = null;
		this.vertexArrays = null;
		this.vertexFlat = null;
		this.vertices = null;
		this.vertexCount = quadCount * 4;
		this.quadCount = quadCount;
		this.baseVertex = baseVertex;
	}

	/** Creates a single-part geometry handle for an immutable item quad run already placed in the arena. */
	public static ModelGeometry forItem(int quadCount, int baseVertex) {
		return new ModelGeometry(quadCount, baseVertex);
	}

	public int drawableParts() {
		return drawableParts;
	}

	public int vertexCount() {
		return vertexCount;
	}

	public int quadCount() {
		return quadCount;
	}

	public int baseVertex() {
		return baseVertex;
	}

	public int instanceTexels() {
		return InstanceRecordLayout.instanceTexels(drawableParts);
	}

	/** Bakes {@code root}, or returns {@code null} when the tree has anything the shader cannot reproduce. */
	public static @Nullable ModelGeometry bake(ModelPart root) {
		ArrayList<ModelPart> order = new ArrayList<>();
		ArrayList<Integer> depths = new ArrayList<>();
		ArrayList<Byte> semantics = new ArrayList<>();
		collect(root, 0, (byte) 0, order, depths, semantics);
		int n = order.size();
		ModelPart[] parts = order.toArray(new ModelPart[0]);
		int[] depth = new int[n];
		int[] subtreeEnd = new int[n];
		int[] drawable = new int[n];
		byte[] semanticPart = new byte[n];
		boolean hasSemanticLimbs = false;
		List<?>[] cubeLists = new List<?>[n];
		Map<?, ?>[] childMaps = new Map<?, ?>[n];
		ModelPart[][] children = new ModelPart[n][];
		ArrayList<ModelPart.Cube> cubes = new ArrayList<>();
		ArrayList<ModelPart.Polygon> polygons = new ArrayList<>();
		ArrayList<Integer> polygonPart = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			depth[i] = depths.get(i);
			byte sem = semantics.get(i);
			semanticPart[i] = sem;
			if (sem >= 1) {
				hasSemanticLimbs = true;
			}
		}
		for (int i = 0; i < n; i++) {
			int end = i + 1;
			while (end < n && depth[end] > depth[i]) {
				end++;
			}
			subtreeEnd[i] = end;
		}
		int drawableParts = 0;
		for (int i = 0; i < n; i++) {
			ModelPart part = parts[i];
			List<?> list = (List<?>) CUBES.get(part);
			Map<?, ?> map = (Map<?, ?>) CHILDREN.get(part);
			cubeLists[i] = list;
			childMaps[i] = map;
			children[i] = childArray(map);
			drawable[i] = list.isEmpty() ? -1 : drawableParts++;
			for (Object o : list) {
				if (o == null || o.getClass() != ModelPart.Cube.class) {
					return null;
				}
				ModelPart.Cube cube = (ModelPart.Cube) o;
				cubes.add(cube);
				for (ModelPart.Polygon polygon : cube.polygons) {
					if (polygon == null || polygon.vertices().length != 4) {
						return null;
					}
					Vector3fc normal = polygon.normal();
					if (InstanceRecordLayout.normalCode(normal.x(), normal.y(), normal.z()) < 0) {
						return null;
					}
					polygons.add(polygon);
					polygonPart.add(drawable[i]);
				}
			}
		}
		if (drawableParts == 0 || drawableParts > MAX_DRAWABLE_PARTS) {
			return null;
		}
		int quads = polygons.size();
		ByteBuffer data = ByteBuffer.allocate(quads * 4 * VERTEX_BYTES).order(ByteOrder.LITTLE_ENDIAN);
		ModelPart.Polygon[][] polygonArrays = new ModelPart.Polygon[cubes.size()][];
		for (int c = 0; c < cubes.size(); c++) {
			polygonArrays[c] = cubes.get(c).polygons;
		}
		ModelPart.Vertex[][] vertexArrays = new ModelPart.Vertex[quads][];
		for (int q = 0; q < quads; q++) {
			ModelPart.Polygon polygon = polygons.get(q);
			ModelPart.Vertex[] verts = polygon.vertices();
			vertexArrays[q] = verts;
			Vector3fc normal = polygon.normal();
			int code = InstanceRecordLayout.normalCode(normal.x(), normal.y(), normal.z());
			int part = polygonPart.get(q);
			for (ModelPart.Vertex v : verts) {
				data.putFloat(v.worldX()).putFloat(v.worldY()).putFloat(v.worldZ());
				data.putFloat(v.u()).putFloat(v.v());
				data.putShort((short) part).putShort((short) code);
			}
		}
		data.flip();
		return new ModelGeometry(root, parts, depth, subtreeEnd, drawable, semanticPart, hasSemanticLimbs, drawableParts,
			cubeLists, childMaps, children, cubes.toArray(new ModelPart.Cube[0]), polygonArrays,
			polygons.toArray(new ModelPart.Polygon[0]), vertexArrays, data);
	}

	private static byte semanticForChild(int childDepth, byte parentSemantic, Object key) {
		if (!(key instanceof String name)) {
			return -1;
		}
		if (childDepth == 1 && parentSemantic == 0) {
			return switch (name) {
				case "head" -> 1;
				case "body" -> 3;
				case "right_arm" -> 4;
				case "left_arm" -> 5;
				case "right_leg" -> 6;
				case "left_leg" -> 7;
				default -> -1;
			};
		}
		if (childDepth == 2 && parentSemantic == 1 && "hat".equals(name)) {
			return 2;
		}
		return -1;
	}

	private static void collect(ModelPart part, int depth, byte semantic, List<ModelPart> order,
			List<Integer> depths, List<Byte> semantics) {
		order.add(part);
		depths.add(depth);
		semantics.add(semantic);
		Map<?, ?> map = (Map<?, ?>) CHILDREN.get(part);
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			byte childSem = semanticForChild(depth + 1, semantic, entry.getKey());
			collect((ModelPart) entry.getValue(), depth + 1, childSem, order, depths, semantics);
		}
	}

	private static ModelPart[] childArray(Map<?, ?> map) {
		Collection<?> values = map.values();
		ModelPart[] out = new ModelPart[values.size()];
		int i = 0;
		for (Object child : values) {
			out[i++] = (ModelPart) child;
		}
		return out;
	}

	/**
	 * True when the tree, its cubes, polygons and vertices are still the baked objects. Checked
	 * once per {@code stamp}, so shared models such as 40 pigs validate once per group.
	 */
	public boolean validate(long stamp) {
		if (stamp != 0L && validatedStamp == stamp) {
			return true;
		}
		for (int i = 0; i < parts.length; i++) {
			ModelPart part = parts[i];
			if (CUBES.get(part) != cubeLists[i]) {
				return false;
			}
			Map<?, ?> map = (Map<?, ?>) CHILDREN.get(part);
			ModelPart[] expected = children[i];
			if (map != childMaps[i] || map.size() != expected.length) {
				return false;
			}
			// Leaf parts are common on armor and held models. Identity and size already
			// prove that the empty child sequence is unchanged.
			if (expected.length == 0) continue;
			int c = 0;
			for (Object child : map.values()) {
				if (child != expected[c++]) {
					return false;
				}
			}
		}
		int cube = 0;
		int polygon = 0;
		for (int i = 0; i < parts.length; i++) {
			List<?> list = cubeLists[i];
			int listSize = list.size();
			if (listSize + cube > cubes.length) {
				return false;
			}
			if (list instanceof RandomAccess) {
				for (int j = 0; j < listSize; j++) {
					ModelPart.Cube current = cubes[cube];
					if (list.get(j) != current) {
						return false;
					}
					ModelPart.Polygon[] array = current.polygons;
					if (array != polygonArrays[cube] || polygon + array.length > polygons.length) {
						return false;
					}
					for (ModelPart.Polygon p : array) {
						if (p != polygons[polygon]) {
							return false;
						}
						ModelPart.Vertex[] verts = p.vertices();
						int v = polygon * 4;
						if (verts != vertexArrays[polygon] || verts[0] != vertexFlat[v] || verts[1] != vertexFlat[v + 1]
								|| verts[2] != vertexFlat[v + 2] || verts[3] != vertexFlat[v + 3]) {
							return false;
						}
						polygon++;
					}
					cube++;
				}
			} else {
				for (Object o : list) {
					ModelPart.Cube current = cubes[cube];
					if (o != current) {
						return false;
					}
					ModelPart.Polygon[] array = current.polygons;
					if (array != polygonArrays[cube] || polygon + array.length > polygons.length) {
						return false;
					}
					for (ModelPart.Polygon p : array) {
						if (p != polygons[polygon]) {
							return false;
						}
						ModelPart.Vertex[] verts = p.vertices();
						int v = polygon * 4;
						if (verts != vertexArrays[polygon] || verts[0] != vertexFlat[v] || verts[1] != vertexFlat[v + 1]
								|| verts[2] != vertexFlat[v + 2] || verts[3] != vertexFlat[v + 3]) {
							return false;
						}
						polygon++;
					}
					cube++;
				}
			}
		}
		if (cube != cubes.length || polygon != polygons.length) {
			return false;
		}
		validatedStamp = stamp;
		return true;
	}
}
