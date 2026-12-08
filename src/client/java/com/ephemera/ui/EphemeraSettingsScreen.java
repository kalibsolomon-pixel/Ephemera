package com.ephemera.ui;

import com.ephemera.EphemeraClient;
import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.ConfigStore;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.mixin.client.ui.OptionsStartupAccessor;
import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.platform.Win32BufferedRawMouse;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.visuals.VisualsDiagnostics;
import com.ephemera.visuals.VisualsRuntime;
import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.UnsupportedGraphicsWarningScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.GpuWarnlistManager;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Full-page settings screen that replaces vanilla Video Settings, laid out like Reese's Sodium
 * Options: a 16:9 frame with a search bar on top, a rail of Minecraft and Ephemera pages on the
 * left, flush option rows on the right, a delayed description tooltip under the hovered row, and a
 * toolbar below. Changes apply live; Done (or Esc) saves them, Undo restores what the screen opened with.
 */
public final class EphemeraSettingsScreen extends Screen implements SettingRow.Host {
	private static final Set<String> DISPLAY_RUNTIME_FIELDS = Set.of(
		"borderlessFlipOptimization", "windowsLowLatencyRuntime", "windowsBufferedRawMouseInput",
		"captureOptimizationMode");
	private static final Set<String> GUI_FEATURE_FIELDS = Set.of(
		"guiLayerIndexing", "guiFastLtrText", "guiMergeTextDecorations",
		"guiFontAtlasResizing", "guiFontAtlasSize", "guiAnimatedItemBaking",
		"guiGlintRateLimit", "guiGlintFps", "guiSkipTextTranslucencySort",
		"guiHudFrameCache", "unfocusedFpsLimitEnabled", "unfocusedFpsLimit");
	private static final String[] HUD_CACHE_CONFLICT_MODS = {
		"immediatelyfast", "modernui", "gnetum", "exordium", "vulkanmod"};
	private static final String VERSION = modVersion(EphemeraCommon.MOD_ID);
	private static final String MC_VERSION = modVersion("minecraft");
	private static final int TOP_ROW_H = 20;
	private static final int TOOLBAR_H = 20;
	private static final int BUTTON_MIN_W = 65;
	private static final int BUTTON_GAP = 4;
	private static final int TAB_H = 18;
	private static final int GROUP_H = 22;
	private static final int COMPACT_H = 16;
	private static final int GROUP_GAP = 4;
	private static final int RAIL_MIN_W = 120;
	private static final int RAIL_MAX_W = 220;
	private static final int SCROLLBAR_W = 8;
	private static final int CLEAR_SIZE = 12;
	private static final int TOOLTIP_LINE_H = 12;
	private static final long TOOLTIP_DELAY_MS = 350;

	private static SettingsTab lastTab = SettingsTab.GENERAL;
	private static boolean openingVanilla;

	private final Screen parent;
	private final EphemeraConfig cfg = EphemeraCommon.config();
	private final EphemeraConfig openingConfig = copyOf(cfg);
	private ShaderSettings appliedShaders = ShaderSettings.from(cfg);
	private final VanillaVideoOptions vanilla;
	private final GpuWarnlistManager gpuWarnings;
	private final Map<SettingsTab, Integer> matches = new EnumMap<>(SettingsTab.class);

	private SettingsTab tab = lastTab;
	private List<SettingRow> rows;
	private EditBox searchBox;
	private String query = "";
	private int scroll;
	private boolean scrollDragging;
	private int scrollGrab;
	private boolean resetArmed;
	private boolean shadersDirty;
	private boolean lastAppliedMailbox = cfg.backendVulkanMailboxUncapped;
	private boolean dirty;
	private boolean watching;
	private SettingRow dragged;
	private SettingRow focusedResult;
	private SettingRow tooltipRow;
	private long tooltipSince;
	private int lastMouseX;
	private int lastMouseY;

	// layout, recomputed in init()
	private int frameX;
	private int frameY;
	private int frameW;
	private int frameH;
	private int searchY;
	private int toolbarY;
	private int railW;
	private int groupH;
	private int tabH;
	private int rowsX;
	private int rowsW;
	private int contentTop;
	private int contentBottom;

	public EphemeraSettingsScreen(Screen parent) {
		super(Component.translatable("ephemera.settings.title"));
		this.parent = parent;
		this.vanilla = new VanillaVideoOptions(minecraft);
		this.gpuWarnings = minecraft.getGpuWarnlistManager();
		gpuWarnings.resetWarnings();
		if (vanilla.options.improvedTransparency().get()) {
			gpuWarnings.dismissWarning();
		}
		this.rows = tab.rows(cfg, vanilla);
	}

	/** True while the screen deliberately opens vanilla Video Settings, so it is not replaced. */
	public static boolean openingVanilla() {
		return openingVanilla;
	}

	private static String modVersion(String modId) {
		return FabricLoader.getInstance().getModContainer(modId)
			.map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("");
	}

	// --- layout ---

	/**
	 * Reese's frame: at most 16:9 wide and centered, inset 1/40 of that width per side, with the
	 * search row above and the toolbar below mirroring each other's margins.
	 */
	@Override
	protected void init() {
		int full = Math.min(width, (int) (height * 16.0 / 9.0));
		frameX = (width - full) / 2 + full / 40;
		frameW = full - full / 20;
		frameY = Math.max(TOP_ROW_H + 8, height / 8);
		searchY = frameY - TOP_ROW_H - 6;
		toolbarY = height - searchY - TOOLBAR_H;
		frameH = toolbarY - 5 - frameY;
		contentTop = frameY;
		contentBottom = frameY + frameH;

		int labelW = 0;
		for (SettingsTab t : SettingsTab.values()) {
			labelW = Math.max(labelW, font.width(Component.translatable(t.titleKey())));
		}
		for (SettingsTab.Group group : SettingsTab.Group.values()) {
			labelW = Math.max(labelW, font.width(Component.translatable(group.titleKey())) + 16);
		}
		int maxRail = Math.max(RAIL_MIN_W, Math.min(RAIL_MAX_W, frameW * 35 / 100));
		railW = Math.max(RAIL_MIN_W, Math.min(maxRail, labelW + 24));
		// Short windows drop the version line from group headers first, then shrink the tabs.
		groupH = GROUP_H;
		tabH = TAB_H;
		if (railHeight() > frameH) {
			groupH = COMPACT_H;
		}
		if (railHeight() > frameH) {
			tabH = COMPACT_H;
		}
		rowsX = frameX + railW + 4;
		layoutRows();

		EditBox box = new EditBox(font, frameX + 6, searchY + 6, searchW() - 12 - CLEAR_SIZE - 4, font.lineHeight, searchBox,
			Component.translatable("ephemera.ui.search"));
		boolean focused = searchBox != null && searchBox.isFocused();
		box.setBordered(false);
		box.setMaxLength(64);
		box.setTextShadow(false);
		box.setTextColor(UiTheme.TEXT);
		box.setHint(Component.translatable("ephemera.ui.search").withStyle(ChatFormatting.GRAY));
		box.setResponder(this::onSearch);
		searchBox = addRenderableWidget(box);
		if (focused) {
			setFocused(searchBox);
		}

		if (!watching) {
			watching = true;
			VisualsDiagnostics.acquire();
		}
		clampScroll();
	}

	private int railHeight() {
		int groups = SettingsTab.Group.values().length;
		return groups * groupH + (groups - 1) * GROUP_GAP + SettingsTab.values().length * tabH;
	}

	/** Rows use the full width right of the rail, leaving room for the scrollbar only when it shows. */
	private void layoutRows() {
		int right = frameX + frameW;
		rowsW = right - rowsX - (scrollable() ? SCROLLBAR_W + 4 : 0);
	}

	private int searchW() {
		return frameW - (font.width(VisualsDiagnostics.backendName()) + 14) - BUTTON_GAP;
	}

	@Override
	public void removed() {
		if (watching) {
			watching = false;
			VisualsDiagnostics.release();
		}
		super.removed();
	}

	@Override
	public void onClose() {
		ConfigStore.sanitize(cfg);
		GuiFeatures.init();
		EphemeraCommon.saveConfig();
		RenderPlatform.refreshBlockAtlasAnisotropy();
		vanilla.apply();
		minecraft.gui.setScreen(parent);
	}

	// --- actions ---

	private void onResetPage() {
		if (!resetArmed) {
			resetArmed = true;
			return;
		}
		resetArmed = false;
		for (SettingRow row : rows) {
			if (row instanceof SettingRow.OptionRow<?> option) {
				resetRow(option);
			}
		}
		afterBulkChange();
	}

	private <T> void resetRow(SettingRow.OptionRow<T> row) {
		row.set(this, row.binding.defaultValue());
	}

	private void onUndo() {
		copyInto(cfg, openingConfig);
		vanilla.revert();
		dirty = false;
		afterBulkChange();
	}

	private void afterBulkChange() {
		ConfigStore.sanitize(cfg);
		GuiFeatures.init();
		VisualsRuntime.invalidate();
		shadersDirty = !appliedShaders.equals(ShaderSettings.from(cfg));
		RenderPlatform.refreshBlockAtlasAnisotropy();
		applyDisplayRuntime();
		clampScroll();
	}

	private record ShaderSettings(boolean smoothFog, boolean dithering, float ditherStrength,
								  boolean atmosphericHorizon, boolean heldWorldLight) {
		static ShaderSettings from(EphemeraConfig cfg) {
			return new ShaderSettings(cfg.visualSmoothFog, cfg.visualGradientDithering, cfg.visualDitherStrength,
				cfg.visualAtmosphericHorizon, cfg.visualHeldWorldLight);
		}
	}

	@Override
	public void reloadShaders() {
		ShaderSettings requested = ShaderSettings.from(cfg);
		minecraft.reloadResourcePacks().thenRunAsync(() -> {
			appliedShaders = requested;
			shadersDirty = !appliedShaders.equals(ShaderSettings.from(cfg));
		}, minecraft);
	}

	/** Applies the display and capture options live; borderless and surface mode only re-apply on change. */
	private void applyDisplayRuntime() {
		Win32DisplayRuntime.applyRuntimeSettings();
		Win32BufferedRawMouse.applySettingsLive(minecraft);
		CaptureOptimizationService.refreshNow();
		if (Win32DisplayRuntime.isBorderlessActive()
			&& Win32DisplayRuntime.isExactBorderlessActive() != cfg.borderlessFlipOptimization
			&& (Object) minecraft.getWindow() instanceof BorderlessFlipWindow window) {
			window.ephemera$reapplyBorderlessFlip();
		}
		if (lastAppliedMailbox != cfg.backendVulkanMailboxUncapped) {
			lastAppliedMailbox = cfg.backendVulkanMailboxUncapped;
			RenderPlatform.invalidateSurfaceConfiguration(minecraft);
		}
	}

	private void openVanilla() {
		openingVanilla = true;
		try {
			minecraft.gui.setScreen(new VideoSettingsScreen(this, minecraft, minecraft.options));
		} finally {
			openingVanilla = false;
		}
	}

	/** Picking a page while searching leaves the results for that page. */
	private void selectTab(SettingsTab next) {
		boolean searching = searching();
		if (next == tab && !searching) {
			return;
		}
		tab = next;
		lastTab = next;
		if (searching) {
			query = "";
			searchBox.setValue("");
			setFocused(null);
		}
		rebuildRows();
		click();
	}

	private void onSearch(String value) {
		String next = value.strip();
		if (!next.equals(query)) {
			query = next;
			rebuildRows();
		}
	}

	private boolean searching() {
		return !query.isEmpty();
	}

	private void rebuildRows() {
		focusedResult = null;
		matches.clear();
		rows = searching() ? SettingsTab.search(query, cfg, vanilla, matches) : tab.rows(cfg, vanilla);
		scroll = 0;
		dragged = null;
		tooltipRow = null;
		resetArmed = false;
		layoutRows();
		clampScroll();
	}

	private void clearSearch() {
		searchBox.setValue("");
		setFocused(null);
	}

	private void click() {
		minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
	}

	@Override
	public Font font() {
		return font;
	}

	@Override
	public void changed(Binding<?> binding) {
		dirty = true;
		if (binding.isVanilla()) {
			showGpuWarningIfNeeded();
			return;
		}
		String field = binding.id();
		VisualsRuntime.invalidate();
		if (GUI_FEATURE_FIELDS.contains(field)) {
			GuiFeatures.init();
		}
		shadersDirty = !appliedShaders.equals(ShaderSettings.from(cfg));
		if (DISPLAY_RUNTIME_FIELDS.contains(field) || field.equals("backendVulkanMailboxUncapped")) {
			applyDisplayRuntime();
		}
		if (field.equals("visualCrispMipmaps") || field.equals("visualAnisotropicLevel")) {
			try {
				RenderPlatform.refreshBlockAtlasAnisotropy();
			} catch (RuntimeException e) {
				EphemeraClient.LOGGER.warn("Could not refresh anisotropic filtering: {}", e.toString());
			}
		}
	}

	/** Vanilla's warning when Improved Transparency is enabled on a GPU with known problems. */
	private void showGpuWarningIfNeeded() {
		if (!gpuWarnings.isShowingWarning()) {
			return;
		}
		List<Component> lines = new ArrayList<>();
		lines.add(Component.translatable("options.graphics.warning.message", Component.translatable("options.improvedTransparency").withStyle(ChatFormatting.ITALIC)));
		lines.add(CommonComponents.NEW_LINE);
		addWarning(lines, "options.graphics.warning.renderer", gpuWarnings.getRendererWarnings());
		addWarning(lines, "options.graphics.warning.vendor", gpuWarnings.getVendorWarnings());
		addWarning(lines, "options.graphics.warning.version", gpuWarnings.getVersionWarnings());
		ImmutableList<UnsupportedGraphicsWarningScreen.ButtonOption> buttons = ImmutableList.of(
			new UnsupportedGraphicsWarningScreen.ButtonOption(Component.translatable("options.graphics.warning.accept"), b -> {
				vanilla.options.improvedTransparency().set(true);
				minecraft.levelExtractor.allChanged();
				gpuWarnings.dismissWarning();
				minecraft.gui.setScreen(this);
			}),
			new UnsupportedGraphicsWarningScreen.ButtonOption(Component.translatable("options.graphics.warning.cancel"), b -> {
				gpuWarnings.dismissWarning();
				vanilla.options.improvedTransparency().set(false);
				minecraft.gui.setScreen(this);
			}));
		minecraft.gui.setScreen(new UnsupportedGraphicsWarningScreen(
			Component.translatable("options.graphics.warning.title").withStyle(ChatFormatting.RED), lines, buttons) {});
	}

	private static void addWarning(List<Component> lines, String key, String warning) {
		if (warning != null) {
			lines.add(CommonComponents.NEW_LINE);
			lines.add(Component.translatable(key, warning).withStyle(ChatFormatting.GRAY));
		}
	}

	// --- rendering ---

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
		lastMouseX = mouseX;
		lastMouseY = mouseY;
		g.fill(0, 0, width, height, UiTheme.BACKDROP);
		renderTopRow(g, mouseX, mouseY);
		renderRail(g, mouseX, mouseY);
		SettingRow hovered = rowAt(mouseX, mouseY);
		renderRows(g, mouseX, mouseY);
		renderToolbar(g, mouseX, mouseY);
		super.extractRenderState(g, mouseX, mouseY, partialTick);
		renderRowTooltip(g, hovered);
	}

	private void renderTopRow(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		int sw = searchW();
		boolean focused = searchBox.isFocused();
		boolean hover = inside(mouseX, mouseY, frameX, searchY, sw, TOP_ROW_H);
		UiTheme.box(g, frameX, searchY, sw, TOP_ROW_H, focused || hover ? UiTheme.PANEL_HOVER : UiTheme.PANEL);
		if (focused) {
			UiTheme.outline(g, frameX, searchY, sw, TOP_ROW_H, UiTheme.TEXT_DIM);
		}
		if (searching()) {
			int cx = clearX();
			int cy = searchY + (TOP_ROW_H - CLEAR_SIZE) / 2;
			boolean over = inside(mouseX, mouseY, cx, cy, CLEAR_SIZE, CLEAR_SIZE);
			g.text(font, "x", cx + (CLEAR_SIZE - font.width("x")) / 2, UiTheme.centerY(font, cy, CLEAR_SIZE),
				over ? UiTheme.TEXT : UiTheme.TEXT_DIM, false);
		}

		String backend = VisualsDiagnostics.backendName();
		int chipW = frameW - sw - BUTTON_GAP;
		int chipX = frameX + frameW - chipW;
		UiTheme.box(g, chipX, searchY, chipW, TOP_ROW_H, UiTheme.PANEL);
		g.text(font, backend, chipX + (chipW - font.width(backend)) / 2, UiTheme.centerY(font, searchY, TOP_ROW_H), UiTheme.TEXT, false);
	}

	private int clearX() {
		return frameX + searchW() - CLEAR_SIZE - 4;
	}

	private void renderRail(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		g.enableScissor(frameX, contentTop, frameX + railW, contentBottom);
		SettingsTab.Group group = null;
		for (SettingsTab t : SettingsTab.values()) {
			if (t.group != group) {
				group = t.group;
				renderGroupHeader(g, group, groupY(group));
			}
			int y = navY(t);
			boolean selected = t == tab && !searching();
			boolean hover = inside(mouseX, mouseY, frameX, y, railW, tabH) && mouseY < contentBottom;
			UiTheme.box(g, frameX, y, railW, tabH, hover ? UiTheme.PANEL_HOVER : UiTheme.PANEL);
			if (selected) {
				g.fill(frameX, y, frameX + 2, y + tabH, UiTheme.TEXT);
			}
			Integer found = matches.get(t);
			String count = found == null ? "" : Integer.toString(found);
			int countW = count.isEmpty() ? 0 : font.width(count) + 6;
			int room = railW - 16 - countW;
			Component full = Component.translatable(t.titleKey());
			String label = UiTheme.fit(font, (font.width(full) <= room ? full : Component.translatable(t.shortKey())).getString(), room);
			int color = selected || hover ? UiTheme.TEXT : searching() && found == null ? UiTheme.TEXT_FAINT : UiTheme.TEXT_DIM;
			int ty = UiTheme.centerY(font, y, tabH);
			g.text(font, label, frameX + 10, ty, color, false);
			if (!count.isEmpty()) {
				g.text(font, count, frameX + railW - 6 - font.width(count), ty, UiTheme.TEXT_DIM, false);
			}
			if (hover) {
				g.setTooltipForNextFrame(font, Component.translatable(t.subtitleKey()), mouseX, mouseY);
			}
		}
		g.disableScissor();
	}

	/** Reese's mod header: the name, and its version underneath when there is room. */
	private void renderGroupHeader(GuiGraphicsExtractor g, SettingsTab.Group group, int y) {
		UiTheme.box(g, frameX, y, railW, groupH, UiTheme.PANEL_HEADER);
		int textX = frameX + 5;
		if (group == SettingsTab.Group.EPHEMERA) {
			int logo = groupH - 8;
			UiTheme.drawLogo(g, frameX + 4, y + 4, logo);
			textX = frameX + 8 + logo;
		}
		Component name = Component.translatable(group.titleKey());
		String version = group == SettingsTab.Group.EPHEMERA ? (VERSION.isEmpty() ? "" : "v" + VERSION) : MC_VERSION;
		int room = frameX + railW - textX - 4;
		if (groupH >= GROUP_H && !version.isEmpty()) {
			g.text(font, UiTheme.fit(font, name.getString(), room), textX, y + 2, UiTheme.TEXT, false);
			g.text(font, UiTheme.fit(font, version, room), textX, y + 12, UiTheme.TEXT_DIM, false);
		} else {
			g.text(font, UiTheme.fit(font, name.getString(), room), textX, UiTheme.centerY(font, y, groupH), UiTheme.TEXT, false);
		}
	}

	private int groupY(SettingsTab.Group group) {
		int y = frameY;
		for (SettingsTab.Group other : SettingsTab.Group.values()) {
			if (other == group) {
				return y;
			}
			y += groupH + GROUP_GAP + tabsIn(other) * tabH;
		}
		return y;
	}

	private int navY(SettingsTab t) {
		int y = groupY(t.group) + groupH;
		for (SettingsTab other : SettingsTab.values()) {
			if (other == t) {
				return y;
			}
			if (other.group == t.group) {
				y += tabH;
			}
		}
		return y;
	}

	private static int tabsIn(SettingsTab.Group group) {
		int n = 0;
		for (SettingsTab t : SettingsTab.values()) {
			if (t.group == group) {
				n++;
			}
		}
		return n;
	}

	private void renderRows(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		if (rows.isEmpty()) {
			Component empty = Component.translatable("ephemera.ui.noResults", query);
			String text = UiTheme.fit(font, empty.getString(), rowsW - 8);
			g.text(font, text, rowsX + (rowsW - font.width(text)) / 2, contentTop + 24, UiTheme.TEXT_DIM, false);
			return;
		}
		g.enableScissor(rowsX, contentTop, frameX + frameW, contentBottom);
		int y = contentTop - scroll;
		for (SettingRow row : rows) {
			int h = row.height();
			if (y + h > contentTop && y < contentBottom) {
				boolean hovered = dragged == row || dragged == null && isHover(mouseX, mouseY, y, h);
				row.render(this, g, rowsX, y, rowsW, mouseX, mouseY, hovered);
				if (row == focusedResult) {
					UiTheme.outline(g, rowsX, y, rowsW, h, UiTheme.TEXT);
				}
			}
			y += h;
		}
		g.disableScissor();

		if (scrollable()) {
			int barX = scrollbarX();
			int view = contentBottom - contentTop;
			int thumb = thumbHeight();
			int thumbY = thumbY();
			boolean over = scrollDragging || inside(mouseX, mouseY, barX, thumbY, SCROLLBAR_W, thumb);
			UiTheme.outline(g, barX, contentTop, SCROLLBAR_W, view, UiTheme.SCROLLBAR);
			UiTheme.box(g, barX + 2, thumbY + 2, SCROLLBAR_W - 4, thumb - 4, over ? UiTheme.TEXT : UiTheme.SCROLLBAR);
		}
	}

	/**
	 * Reese's option tooltip: after a short hover, the description and default sit in a box as wide
	 * as the row, directly under it (or above it when it would run off the bottom of the frame).
	 */
	private void renderRowTooltip(GuiGraphicsExtractor g, SettingRow hovered) {
		long now = System.currentTimeMillis();
		if (hovered != tooltipRow) {
			tooltipRow = hovered;
			tooltipSince = now;
			return;
		}
		if (hovered == null || hovered.title() == null || now - tooltipSince < TOOLTIP_DELAY_MS) {
			return;
		}
		Component description = hovered.description();
		Component defaults = hovered.defaultText();
		List<FormattedCharSequence> body = description == null ? List.of() : font.split(description, rowsW - 8);
		int lines = body.size() + (defaults != null ? 1 : 0);
		if (lines == 0) {
			return;
		}
		int boxH = lines * TOOLTIP_LINE_H + 3;
		int top = rowTop(hovered);
		int y = top + hovered.height();
		if (y + boxH > contentBottom) {
			y = top - boxH;
		}
		if (y < 0) {
			y = top + hovered.height();
		}
		g.nextStratum();
		UiTheme.box(g, rowsX, y, rowsW, boxH, UiTheme.TOOLTIP_BACK);
		UiTheme.outline(g, rowsX, y, rowsW, boxH, UiTheme.TOOLTIP_BORDER);
		int ty = y + 3;
		for (FormattedCharSequence line : body) {
			g.text(font, line, rowsX + 4, ty, UiTheme.TEXT, false);
			ty += TOOLTIP_LINE_H;
		}
		if (defaults != null) {
			g.text(font, UiTheme.fit(font, defaults.getString(), rowsW - 8), rowsX + 4, ty, UiTheme.TEXT_DIM, false);
		}
	}

	// --- toolbar ---

	private record ToolbarButton(int x, int w, Component label, boolean primary, boolean warn, boolean enabled, Runnable action) {}

	/** Done, Undo, Reset Page right-aligned under the frame, and the vanilla-screen link on the left. */
	private List<ToolbarButton> toolbarButtons() {
		Component done = Component.translatable("ephemera.ui.done");
		Component undo = Component.translatable("ephemera.ui.undo");
		Component reset = Component.translatable(resetArmed ? "ephemera.ui.resetConfirm" : "ephemera.ui.resetPage");
		Component vanillaLink = Component.translatable("ephemera.ui.vanillaScreen");
		int right = frameX + frameW;
		List<ToolbarButton> buttons = new ArrayList<>(4);
		int doneW = buttonWidth(done);
		buttons.add(new ToolbarButton(right - doneW, doneW, done, true, false, true, this::onClose));
		right -= doneW + BUTTON_GAP;
		int undoW = buttonWidth(undo);
		boolean undoable = dirty || vanilla.changedSinceOpen();
		buttons.add(new ToolbarButton(right - undoW, undoW, undo, false, false, undoable, this::onUndo));
		right -= undoW + BUTTON_GAP;
		int resetW = buttonWidth(reset);
		boolean resettable = !searching() && rows.stream().anyMatch(r -> r instanceof SettingRow.OptionRow<?>);
		buttons.add(new ToolbarButton(right - resetW, resetW, reset, false, resetArmed, resettable, this::onResetPage));
		right -= resetW + BUTTON_GAP;
		int linkW = buttonWidth(vanillaLink);
		if (frameX + linkW <= right) {
			buttons.add(new ToolbarButton(frameX, linkW, vanillaLink, false, false, true, this::openVanilla));
		}
		return buttons;
	}

	private int buttonWidth(Component label) {
		return Math.max(BUTTON_MIN_W, font.width(label) + 16);
	}

	private void renderToolbar(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		int leftEnd = frameX;
		int rightStart = frameX + frameW;
		for (ToolbarButton b : toolbarButtons()) {
			boolean hover = b.enabled() && inside(mouseX, mouseY, b.x(), toolbarY, b.w(), TOOLBAR_H);
			int fill = !b.enabled() ? UiTheme.ROW
				: b.primary() ? (hover ? UiTheme.ACCENT_HOVER : UiTheme.ACCENT)
				: hover ? UiTheme.PANEL_HOVER : UiTheme.PANEL;
			UiTheme.box(g, b.x(), toolbarY, b.w(), TOOLBAR_H, fill);
			if (b.warn()) {
				UiTheme.outline(g, b.x(), toolbarY, b.w(), TOOLBAR_H, UiTheme.WARN);
			}
			int color = !b.enabled() ? UiTheme.TEXT_FAINT : b.primary() ? UiTheme.ON_ACCENT : b.warn() ? UiTheme.WARN : UiTheme.TEXT;
			g.text(font, b.label(), b.x() + (b.w() - font.width(b.label())) / 2, UiTheme.centerY(font, toolbarY, TOOLBAR_H), color, false);
			if (b.x() == frameX) {
				leftEnd = b.x() + b.w();
			} else {
				rightStart = Math.min(rightStart, b.x());
			}
		}

		Component status = status();
		if (status != null) {
			int sx = leftEnd + 8;
			int room = rightStart - sx - 8;
			String full = status.getString();
			String text = UiTheme.fit(font, full, room);
			g.text(font, text, sx, UiTheme.centerY(font, toolbarY, TOOLBAR_H), statusColor(), false);
			if (!text.equals(full) && inside(mouseX, mouseY, sx, toolbarY, room, TOOLBAR_H)) {
				g.setTooltipForNextFrame(font, status, mouseX, mouseY);
			}
		}
	}

	private Component status() {
		if (restartRequired()) {
			return Component.translatable("options.restartRequired");
		}
		if (shadersDirty) {
			return Component.translatable("ephemera.ui.shaderReload");
		}
		return dirty ? Component.translatable("ephemera.ui.unsaved") : null;
	}

	private int statusColor() {
		return restartRequired() || shadersDirty ? UiTheme.WARN : UiTheme.TEXT_DIM;
	}

	private boolean restartRequired() {
		boolean hudCacheNeedsRestart = cfg.guiHudFrameCache
			&& "config".equals(MixinHealth.stoodDown().get("GuiRendererRetainedFrameMixin"))
			&& !isHudCacheBlockedByMod();
		return videoRestartRequired() || hudCacheNeedsRestart;
	}

	/**
	 * Vanilla treats any exclusive-fullscreen change as restart-required, but Ephemera's window
	 * modes apply it live (FullscreenModeBinding plus the borderless flip window), so the pinned
	 * "Restart required" vanilla computes after cycling modes would only shadow the shader-reload
	 * warning. Only the graphics backend genuinely needs a restart; exclusive fullscreen counts
	 * again when the live window path is not in control of the frame.
	 */
	private boolean videoRestartRequired() {
		if (!vanilla.options.isRestartRequiredToApplyVideoSettings()) {
			return false;
		}
		if ((Object) minecraft.getWindow() instanceof BorderlessFlipWindow
			&& vanilla.options instanceof OptionsStartupAccessor startup) {
			// Ephemera's window modes apply exclusive fullscreen live, so on 26.2 (where vanilla's
			// restart check also covers the exclusive toggle) only a backend change truly needs a
			// restart. 26.3 dropped the exclusive term from vanilla's check entirely.
			return vanilla.options.preferredGraphicsBackend().get() != startup.ephemera$backendFromStartup();
		}
		return true;
	}

	private static boolean isHudCacheBlockedByMod() {
		FabricLoader loader = FabricLoader.getInstance();
		for (String modId : HUD_CACHE_CONFLICT_MODS) {
			if (loader.isModLoaded(modId)) {
				return true;
			}
		}
		return false;
	}

	// --- row geometry ---

	private int totalHeight() {
		int total = 0;
		for (SettingRow row : rows) {
			total += row.height();
		}
		return total;
	}

	private boolean scrollable() {
		return totalHeight() > contentBottom - contentTop;
	}

	private void clampScroll() {
		int max = Math.max(0, totalHeight() - (contentBottom - contentTop));
		scroll = Math.max(0, Math.min(max, scroll));
	}

	private int scrollbarX() {
		return frameX + frameW - SCROLLBAR_W;
	}

	private int thumbHeight() {
		int view = contentBottom - contentTop;
		return Math.max(16, view * view / Math.max(1, totalHeight()));
	}

	private int thumbY() {
		int view = contentBottom - contentTop;
		int travel = view - thumbHeight();
		return contentTop + (int) ((long) travel * scroll / Math.max(1, totalHeight() - view));
	}

	private void scrollToThumb(double mouseY) {
		int view = contentBottom - contentTop;
		int travel = Math.max(1, view - thumbHeight());
		scroll = (int) Math.round((mouseY - scrollGrab - contentTop) * (totalHeight() - view) / travel);
		clampScroll();
	}

	private static boolean inside(double mouseX, double mouseY, int x, int y, int w, int h) {
		return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
	}

	private boolean isHover(double mouseX, double mouseY, int y, int h) {
		return mouseX >= rowsX && mouseX < rowsX + rowsW
			&& mouseY >= Math.max(y, contentTop) && mouseY < Math.min(y + h, contentBottom);
	}

	private SettingRow rowAt(double mouseX, double mouseY) {
		int y = contentTop - scroll;
		for (SettingRow row : rows) {
			int h = row.height();
			if (isHover(mouseX, mouseY, y, h)) {
				return row;
			}
			y += h;
		}
		return null;
	}

	private int rowTop(SettingRow target) {
		int y = contentTop - scroll;
		for (SettingRow row : rows) {
			if (row == target) {
				return y;
			}
			y += row.height();
		}
		return y;
	}

	// --- input ---

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		focusedResult = null;
		if (super.mouseClicked(event, doubleClick)) {
			return true;
		}
		boolean wasArmed = resetArmed;
		boolean handled = handleClick(event.x(), event.y(), event.button());
		if (wasArmed) {
			// The click after arming either confirmed Reset Page or cancels it.
			resetArmed = false;
		}
		return handled;
	}

	private boolean handleClick(double mx, double my, int button) {
		int sw = searchW();
		if (inside(mx, my, frameX, searchY, sw, TOP_ROW_H)) {
			if (button == 0 && searching() && mx >= clearX()) {
				clearSearch();
				click();
			} else {
				// The edit box only covers the text line; the padding around it focuses it too.
				setFocused(searchBox);
			}
			return true;
		}
		if (getFocused() == searchBox) {
			setFocused(null);
		}
		if (inside(mx, my, frameX, contentTop, railW, contentBottom - contentTop)) {
			for (SettingsTab t : SettingsTab.values()) {
				if (inside(mx, my, frameX, navY(t), railW, tabH)) {
					selectTab(t);
					return true;
				}
			}
			return false;
		}
		if (button == 0) {
			for (ToolbarButton b : toolbarButtons()) {
				if (b.enabled() && inside(mx, my, b.x(), toolbarY, b.w(), TOOLBAR_H)) {
					click();
					b.action().run();
					return true;
				}
			}
			if (scrollable() && inside(mx, my, scrollbarX(), contentTop, SCROLLBAR_W, contentBottom - contentTop)) {
				int thumbY = thumbY();
				int thumb = thumbHeight();
				// Grabbing the thumb keeps it under the cursor; clicking the track centers it there.
				scrollGrab = my >= thumbY && my < thumbY + thumb ? (int) my - thumbY : thumb / 2;
				scrollDragging = true;
				scrollToThumb(my);
				return true;
			}
		}
		SettingRow row = rowAt(mx, my);
		if (row != null && row.mouseClicked(this, rowsX, rowTop(row), rowsW, mx, my, button)) {
			dragged = row;
			click();
			return true;
		}
		return false;
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		if (scrollDragging) {
			scrollToThumb(event.y());
			return true;
		}
		if (dragged != null && dragged.mouseDragged(this, rowsX, rowsW, event.x())) {
			return true;
		}
		return super.mouseDragged(event, dx, dy);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		scrollDragging = false;
		if (dragged != null) {
			SettingRow row = dragged;
			dragged = null;
			row.mouseReleased(this);
		}
		return super.mouseReleased(event);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		if (mouseX >= rowsX && mouseX < frameX + frameW && mouseY >= contentTop && mouseY < contentBottom) {
			scroll -= (int) Math.round(scrollY * SettingRow.HEIGHT * 2);
			clampScroll();
			return true;
		}
		return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		int key = event.key();
		boolean typing = getFocused() == searchBox;
		if (event.isEscape() && (typing || searching())) {
			clearSearch();
			return true;
		}
		if (key == InputConstants.KEY_F && event.hasControlDown()) {
			focusedResult = null;
			setFocused(searchBox);
			return true;
		}
		if (searching() && key == InputConstants.KEY_TAB) {
			moveResultFocus(event.hasShiftDown() ? -1 : 1);
			return true;
		}
		if (typing && searchBox.keyPressed(event)) {
			return true;
		}
		if (key == InputConstants.KEY_TAB) {
			SettingsTab[] tabs = SettingsTab.values();
			int step = event.hasShiftDown() ? tabs.length - 1 : 1;
			selectTab(tabs[(tab.ordinal() + step) % tabs.length]);
			return true;
		}
		if (focusedResult != null && event.isSelection() && focusedResult.activate(this)) {
			click();
			return true;
		}
		if (key == InputConstants.KEY_LEFT || key == InputConstants.KEY_RIGHT) {
			SettingRow row = focusedResult != null ? focusedResult : rowAt(lastMouseX, lastMouseY);
			if (row != null && row.nudge(this, key == InputConstants.KEY_RIGHT ? 1 : -1)) {
				click();
				return true;
			}
		}
		int page = contentBottom - contentTop;
		switch (key) {
			case InputConstants.KEY_DOWN -> scroll += SettingRow.HEIGHT;
			case InputConstants.KEY_UP -> scroll -= SettingRow.HEIGHT;
			case InputConstants.KEY_PAGEDOWN -> scroll += page;
			case InputConstants.KEY_PAGEUP -> scroll -= page;
			case InputConstants.KEY_HOME -> scroll = 0;
			case InputConstants.KEY_END -> scroll = Integer.MAX_VALUE / 2;
			default -> {
				return super.keyPressed(event);
			}
		}
		clampScroll();
		return true;
	}

	private void moveResultFocus(int step) {
		int index = focusedResult != null ? rows.indexOf(focusedResult) : step > 0 ? -1 : rows.size();
		for (index += step; index >= 0 && index < rows.size(); index += step) {
			SettingRow row = rows.get(index);
			if (row.interactive()) {
				setFocused(null);
				focusedResult = row;
				int top = rowTop(row);
				if (top < contentTop) {
					scroll += top - contentTop;
				} else if (top + row.height() > contentBottom) {
					scroll += top + row.height() - contentBottom;
				}
				clampScroll();
				return;
			}
		}
		focusedResult = null;
		setFocused(searchBox);
	}

	// --- config copying ---

	private static EphemeraConfig copyOf(EphemeraConfig source) {
		EphemeraConfig copy = new EphemeraConfig();
		copyInto(copy, source);
		return copy;
	}

	private static void copyInto(EphemeraConfig target, EphemeraConfig source) {
		for (Field f : EphemeraConfig.class.getFields()) {
			if (Modifier.isStatic(f.getModifiers()) || Modifier.isFinal(f.getModifiers())) {
				continue;
			}
			try {
				f.set(target, f.get(source));
			} catch (IllegalAccessException e) {
				throw new IllegalStateException(e);
			}
		}
	}
}
