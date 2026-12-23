package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.terrain.SpriteGrid;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/**
 * Knows which animated block and item textures are in sight. The game draws every one of them into its
 * atlas on each tick, once per mipmap level, even if nothing uses it.
 *
 * <p>Section builders look up the textures of a mesh once. On each tick the visible sections say which of
 * them are needed. Everything else that draws with one of the two atlases is looked at in the first frame
 * after a tick. A texture that comes into sight catches up on the next tick.
 */
public final class VisibleSpriteTracker {
	/** Ticks that something seen outside of the terrain counts for. */
	private static final int KEEP = 6;
	private static final int ITEMS = 1 << 16;
	/** These draw the world or batch draws in their own way. */
	private static final boolean OTHER_RENDERER = TerrainShaders.otherRenderer() || FabricLoader.getInstance().isModLoaded("immediatelyfast");

	private static final class Atlas {
		final SpriteGrid grid;
		final GpuTexture texture;
		final int[] seen;
		final boolean[] inTerrain;

		Atlas(SpriteGrid grid, GpuTexture texture) {
			this.grid = grid;
			this.texture = texture;
			this.seen = new int[grid.count()];
			this.inTerrain = new boolean[grid.count()];
			Arrays.fill(this.seen, -KEEP);
		}
	}

	private static volatile @Nullable Atlas blocks, items;
	private static int tick;
	/** The first frame after a tick. */
	private static boolean looking;
	private static boolean unknownTerrain;

	private VisibleSpriteTracker() {}

	private static boolean enabled() {
		var config = EphemeraCommon.config();
		return !OTHER_RENDERER && config.terrainEngineEnabled && config.terrainAnimateOnlyVisibleTextures;
	}

	public static boolean tracks(Identifier atlas) {
		return TextureAtlas.LOCATION_BLOCKS.equals(atlas) || TextureAtlas.LOCATION_ITEMS.equals(atlas);
	}

	/** The atlas has new contents. */
	public static void uploaded(Identifier location, List<TextureAtlasSprite> sprites, GpuTexture texture, int width, int height) {
		boolean isItems = TextureAtlas.LOCATION_ITEMS.equals(location);
		List<SpriteGrid.Area> areas = new ArrayList<>();
		for (TextureAtlasSprite sprite : sprites) {
			if (!(sprite.contents() instanceof AnimatedSpriteHandle handle)) continue;
			handle.ephemera$setAnimId(-1);
			if (!sprite.contents().isAnimated() || areas.size() >= Short.MAX_VALUE) continue;
			handle.ephemera$setAnimId(areas.size() | (isItems ? ITEMS : 0));
			areas.add(new SpriteGrid.Area(Math.round(sprite.getU0() * width), Math.round(sprite.getV0() * height),
				sprite.contents().width(), sprite.contents().height()));
		}
		Atlas atlas = new Atlas(new SpriteGrid(width, height, areas), texture);
		if (isItems) items = atlas;
		else blocks = atlas;
	}

	public static void cleared(Identifier location) {
		if (TextureAtlas.LOCATION_ITEMS.equals(location)) items = null;
		else blocks = null;
	}

	/** Which atlas section builders have to use. The setting can be turned on later, so it does not matter here. */
	public static @Nullable Object terrainAtlas() {
		return OTHER_RENDERER ? null : blocks;
	}

	/** The animated textures of a built section, or null if that cannot be told. On the section builder. */
	public static int @Nullable [] find(Object atlas, Map<ChunkSectionLayer, MeshData> layers) {
		SpriteGrid grid = ((Atlas) atlas).grid;
		int[] marks = new int[grid.count()];
		for (MeshData mesh : layers.values()) {
			if (!mark(grid, mesh, marks, 1)) return null;
		}
		int size = 0;
		for (int id = 0; id < marks.length; id++) if (marks[id] != 0) marks[size++] = id;
		return Arrays.copyOf(marks, size);
	}

	private static boolean mark(SpriteGrid grid, MeshData mesh, int[] marks, int mark) {
		MeshData.DrawState state = mesh.drawState();
		VertexFormat format = state.format();
		if (state.mode() != VertexFormat.Mode.QUADS || !format.contains(VertexFormatElement.UV0)) return false;
		grid.mark(mesh.vertexBuffer(), format.getVertexSize(), format.getOffset(VertexFormatElement.UV0), marks, mark);
		return true;
	}

	/** Before the textures of a tick are drawn. */
	public static void beginTick() {
		tick++;
		looking = true;
		unknownTerrain = false;
		Atlas atlas = blocks;
		if (atlas == null || !enabled()) return;
		Arrays.fill(atlas.inTerrain, false);
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.level == null || minecraft.levelRenderer == null) return;
		List<RenderSection> sections = minecraft.levelRenderer.getVisibleSections();
		for (int i = 0, size = sections.size(); i < size; i++) {
			SectionMesh mesh = sections.get(i).getSectionMesh();
			if (!(mesh instanceof SectionSprites section)) {
				if (!mesh.hasRenderableLayers()) continue;
				unknownTerrain = true;
				return;
			}
			int[] sprites = section.ephemera$sprites();
			if (sprites == null || section.ephemera$spriteAtlas() != atlas) {
				unknownTerrain = true;
				return;
			}
			for (int id : sprites) atlas.inTerrain[id] = true;
		}
	}

	/** A new frame begins, before its ticks. */
	public static void beginFrame() {
		looking = false;
	}

	/** Something other than terrain is drawn with this texture. */
	public static void drawn(GpuTexture texture, MeshData mesh) {
		// Item icons are not redrawn in every frame, so each time counts.
		if (!looking && RenderSystem.outputColorTextureOverride == null) return;
		Atlas atlas = blocks;
		if (atlas == null || atlas.texture != texture) atlas = items;
		if (atlas != null && atlas.texture == texture && atlas.grid.count() > 0) mark(atlas.grid, mesh, atlas.seen, tick);
	}

	/** This texture is drawn by itself. */
	public static void drawn(@Nullable TextureAtlasSprite sprite) {
		if (sprite == null || !(sprite.contents() instanceof AnimatedSpriteHandle handle)) return;
		int id = handle.ephemera$animId();
		Atlas atlas = id < ITEMS ? blocks : items;
		if (id >= 0 && atlas != null && (id & ITEMS - 1) < atlas.seen.length) atlas.seen[id & ITEMS - 1] = tick;
	}

	/** Whether the texture with this id has to move in this tick. */
	public static boolean shouldAnimate(int id) {
		boolean isItem = id >= ITEMS;
		Atlas atlas = isItem ? items : blocks;
		int at = id & ITEMS - 1;
		if (id < 0 || atlas == null || at >= atlas.seen.length || atlas.grid.shared(at) || !enabled()) return true;
		return !isItem && (unknownTerrain || atlas.inTerrain[at]) || tick - atlas.seen[at] < KEEP;
	}
}
