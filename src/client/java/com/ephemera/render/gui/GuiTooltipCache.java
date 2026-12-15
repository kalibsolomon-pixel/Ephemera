package com.ephemera.render.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import org.jspecify.annotations.Nullable;

/**
 * Zero-stream tooltip component builder with a 1-slot render-thread cache for repeating
 * {@link Component}-list tooltips (e.g. hovered inventory/chest/PvP menu slots cached within the
 * current tick by {@code AbstractContainerScreenTooltipMixin}).
 *
 * <p>Replaces vanilla's {@code components.stream().map(...).map(...).collect(Util.toMutableList())}
 * pipeline in {@code GuiGraphicsExtractor.setTooltipForNextFrame} (~1.8 MB / 6 s of
 * {@code ReferencePipeline} + {@code ClientTextTooltip} churn in {@code gui_pvp_hud}).
 */
public final class GuiTooltipCache {
	private static final int MAX_CACHED_LINES = 64;

	private static final Component[] PREV_LINES = new Component[MAX_CACHED_LINES];
	private static int prevCount = -1;
	private static @Nullable Optional<TooltipComponent> prevImage;
	private static @Nullable List<ClientTooltipComponent> prevResult;
	private static volatile @Nullable Thread renderThread;

	private GuiTooltipCache() {}

	private static boolean isRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == renderThread) {
			return true;
		}
		if (renderThread == null && RenderSystem.isOnRenderThread()) {
			renderThread = cur;
			return true;
		}
		return false;
	}

	private static boolean sameImage(Optional<TooltipComponent> a, @Nullable Optional<TooltipComponent> b) {
		if (b == null) {
			return false;
		}
		if (a == b) {
			return true;
		}
		boolean aPresent = a.isPresent();
		if (aPresent != b.isPresent()) {
			return false;
		}
		return !aPresent || a.get() == b.get();
	}

	public static List<ClientTooltipComponent> convertComponents(
		List<Component> lines,
		Optional<TooltipComponent> image
	) {
		int n = lines.size();
		boolean onRt = isRenderThread();
		if (onRt && prevResult != null && n == prevCount && n <= MAX_CACHED_LINES && sameImage(image, prevImage)) {
			boolean match = true;
			for (int i = 0; i < n; i++) {
				if (lines.get(i) != PREV_LINES[i]) {
					match = false;
					break;
				}
			}
			if (match) {
				return prevResult;
			}
		}

		boolean hasImage = image.isPresent();
		ArrayList<ClientTooltipComponent> out = new ArrayList<>(n + (hasImage ? 1 : 0));
		for (int i = 0; i < n; i++) {
			out.add(ClientTooltipComponent.create(lines.get(i).getVisualOrderText()));
		}
		if (hasImage) {
			out.add(out.isEmpty() ? 0 : 1, ClientTooltipComponent.create(image.get()));
		}

		if (onRt) {
			if (n <= MAX_CACHED_LINES) {
				for (int i = 0; i < n; i++) {
					PREV_LINES[i] = lines.get(i);
				}
				if (prevCount > n) {
					Arrays.fill(PREV_LINES, n, prevCount, null);
				}
				prevCount = n;
				prevImage = image;
				prevResult = out;
			} else {
				clearInternal();
			}
		}
		return out;
	}

	public static List<ClientTooltipComponent> convertSequences(
		List<? extends FormattedCharSequence> lines,
		@Nullable Optional<TooltipComponent> image
	) {
		int n = lines.size();
		boolean hasImage = image != null && image.isPresent();
		ArrayList<ClientTooltipComponent> out = new ArrayList<>(n + (hasImage ? 1 : 0));
		for (int i = 0; i < n; i++) {
			out.add(ClientTooltipComponent.create(lines.get(i)));
		}
		if (hasImage) {
			out.add(out.isEmpty() ? 0 : 1, ClientTooltipComponent.create(image.get()));
		}
		return out;
	}

	public static void clear() {
		if (isRenderThread()) {
			clearInternal();
		}
	}

	private static void clearInternal() {
		if (prevCount > 0) {
			Arrays.fill(PREV_LINES, 0, Math.min(prevCount, MAX_CACHED_LINES), null);
		}
		prevCount = -1;
		prevImage = null;
		prevResult = null;
	}

	static void bindRenderThreadForTest(@Nullable Thread t) {
		renderThread = t;
	}

	static void resetForTest() {
		Arrays.fill(PREV_LINES, null);
		prevCount = -1;
		prevImage = null;
		prevResult = null;
	}
}
