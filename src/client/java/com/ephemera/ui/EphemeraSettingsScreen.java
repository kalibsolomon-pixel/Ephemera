package com.ephemera.ui;

import com.ephemera.EphemeraClient;
import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.ConfigStore;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.pacing.FrameRateLimitPolicy;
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
import net.minecraft.client.OptionInstance;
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
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Full-page settings screen that replaces vanilla Video Settings, laid out like Reese's Sodium
 * Options: a 16:9 frame with a search bar on top, a rail of Minecraft and Ephemera pages on the
 * left, flush option rows on the right, a delayed description tooltip under the hovered or
 * keyboard-focused row, and a toolbar below. Changes apply live; Done (or Esc) saves them, Undo
 * restores what the screen opened with.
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
	private static final int RAIL_FADE_H = 10;
	private static final int SCROLLBAR_W = 8;
	private static final int CLEAR_SIZE = 12;
	private static final int TOOLTIP_LINE_H = 12;
	private static final long TOOLTIP_DELAY_MS = 350;
	private static final int EMPTY_CARD_H = 52;

	private static SettingsTab lastTab = SettingsTab.GENERAL;
	private static boolean openingVanilla;
	/** Shader-backed visuals as of the last completed reload; survives closing the screen. */
	private static ShaderSettings appliedShaders;

	private final Screen parent;
	private final EphemeraConfig cfg = EphemeraCommon.config();
	private final EphemeraConfig openingConfig = copyOf(cfg);
	private final VanillaVideoOptions vanilla;
	private final GpuWarnlistManager gpuWarnings;
	private final Map<SettingsTab, Integer> matches = new EnumMap<>(SettingsTab.class);

	private SettingsTab tab = lastTab;
	private List<SettingRow> rows;
	private EditBox searchBox;
	private String query = "";
	/** Rendered scroll offset, eased toward {@link #targetScroll}. */
	private double scrollPos;
	private int targetScroll;
	private long lastFrameNs;
	/** Rendered rail scroll offset, eased toward {@link #railTargetScroll}. */
	private double railScrollPos;
	private int railTargetScroll;
	private boolean railInitialized;
	/** Seconds since the previous frame, driving row and tooltip easing. */
	private double frameDt = 1.0;
	private boolean scrollDragging;
	private int scrollGrab;
	private boolean resetArmed;
	private boolean shadersDirty;
	private boolean lastAppliedMailbox = cfg.backendVulkanMailboxUncapped;
	private boolean dirty;
	private boolean watching;
	/** Inside Reset Page or Undo: per-row side effects wait for {@link #afterBulkChange()}. */
	private boolean bulk;
	private boolean bulkVanilla;
	private Map<OptionInstance<?>, Object> vanillaBeforeVisit;
	private SettingRow dragged;
	private SettingRow focusedRow;
	/** Page whose results the rail jumped to during a search. */
	private SettingsTab jumpedTab;
	private SettingRow tooltipRow;
	private long tooltipSince;
	/** Eased tooltip opacity, 0..1, for the ~120 ms fade-in after the hover delay. */
	private double tooltipAlpha;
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
		RestartGate.capture(cfg);
		if (appliedShaders == null) {
			appliedShaders = ShaderSettings.from(cfg);
		}
		this.vanilla = new VanillaVideoOptions(minecraft);
		this.gpuWarnings = minecraft.getGpuWarnlistManager();
		gpuWarnings.resetWarnings();
		if (vanilla.options.improvedTransparency().get()) {
			gpuWarnings.dismissWarning();
		}
		this.rows = tab.rows(cfg, vanilla);
		this.shadersDirty = shaderReloadPending();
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
		// Short windows drop the version line from group headers first, then shrink the tabs, and
		// finally let the rail scroll on its own (GUI scale 4 on 1080p).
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

		EditBox box = new EditBox(font, frameX + 6, searchY + 6, searchBoxW(), font.lineHeight, searchBox,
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
		if (vanillaBeforeVisit != null) {
			// Back from vanilla Video Settings, which saved its changes itself.
			vanilla.adoptChangesSince(vanillaBeforeVisit);
			vanillaBeforeVisit = null;
		}
		recomputeDirty();
		clampScroll();
		clampRailScroll();
		if (!searching()) {
			revealTab(tab);
		}
		if (!railInitialized) {
			// Snap the rail to its target on first layout instead of sliding in from the top.
			railScrollPos = railTargetScroll;
			railInitialized = true;
		}
	}

	private int railHeight() {
		int groups = SettingsTab.Group.values().length;
		return groups * groupH + (groups - 1) * GROUP_GAP + SettingsTab.values().length * tabH;
	}

	private int maxRailScroll() {
		return Math.max(0, railHeight() - frameH);
	}

	private void clampRailScroll() {
		railTargetScroll = Math.max(0, Math.min(maxRailScroll(), railTargetScroll));
		railScrollPos = Math.max(0, Math.min(maxRailScroll(), railScrollPos));
	}

	/** Scrolls the rail just enough to show {@code t}. */
	private void revealTab(SettingsTab t) {
		int top = navY(t) - frameY;
		if (top < railTargetScroll) {
			railTargetScroll = top;
		} else if (top + tabH > railTargetScroll + frameH) {
			railTargetScroll = top + tabH - frameH;
		}
		clampRailScroll();
	}

	/** Rows use the full width right of the rail, leaving room for the scrollbar only when it shows. */
	private void layoutRows() {
		int right = frameX + frameW;
		rowsW = right - rowsX - (scrollable() ? SCROLLBAR_W + 4 : 0);
	}

	private int searchW() {
		return frameW - (font.width(VisualsDiagnostics.backendName()) + 14) - BUTTON_GAP;
	}

	/** Edit box width: the search field minus padding, the clear button, and the match count. */
	private int searchBoxW() {
		int w = searchW() - 12 - CLEAR_SIZE - 4;
		if (searching()) {
			// Reserve a two-digit count so typing 9 <-> 10 matches does not jitter the box width;
			// only a third digit (100+ matches) widens the reservation.
			w -= Math.max(font.width("00"), font.width(matchCount())) + 6;
		}
		return Math.max(20, w);
	}

	private String matchCount() {
		int total = 0;
		for (int n : matches.values()) {
			total += n;
		}
		return Integer.toString(total);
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
		bulk = true;
		try {
			for (SettingRow row : rows) {
				if (row instanceof SettingRow.OptionRow<?> option) {
					option.reset(this);
				}
			}
		} finally {
			bulk = false;
		}
		afterBulkChange();
	}

	private boolean pageModified() {
		for (SettingRow row : rows) {
			if (row instanceof SettingRow.OptionRow<?> option && option.enabled() && option.binding.modified()) {
				return true;
			}
		}
		return false;
	}

	private boolean undoable() {
		return dirty;
	}

	private void onUndo() {
		copyInto(cfg, openingConfig);
		vanilla.revert();
		afterBulkChange();
	}

	/** One pass of the side effects {@link #changed} would run per row. */
	private void afterBulkChange() {
		ConfigStore.sanitize(cfg);
		GuiFeatures.init();
		VisualsRuntime.invalidate();
		shadersDirty = shaderReloadPending();
		RenderPlatform.refreshBlockAtlasAnisotropy();
		applyDisplayRuntime();
		recomputeDirty();
		layoutRows();
		clampScroll();
		if (bulkVanilla) {
			bulkVanilla = false;
			showGpuWarningIfNeeded();
		}
	}

	private void recomputeDirty() {
		dirty = !sameConfig(cfg, openingConfig) || vanilla.changedSinceOpen();
	}

	/** The shader-backed visuals that only take effect when shaders reload. */
	record ShaderSettings(boolean smoothFog, boolean dithering, float ditherStrength,
						  boolean atmosphericHorizon, boolean heldWorldLight) {
		static ShaderSettings from(EphemeraConfig cfg) {
			return new ShaderSettings(cfg.visualSmoothFog, cfg.visualGradientDithering, cfg.visualDitherStrength,
				cfg.visualAtmosphericHorizon, cfg.visualHeldWorldLight);
		}

		/**
		 * Whether {@code current} needs a shader reload over {@code applied}. Held World Light is
		 * gated by a live uniform, so only enabling it needs one, and never when Vulkan mesh shaders
		 * draw the terrain (they pick their shader module per frame).
		 */
		static boolean needsReload(ShaderSettings applied, ShaderSettings current, boolean meshShadersActive) {
			if (applied.smoothFog != current.smoothFog || applied.dithering != current.dithering
				|| Float.compare(applied.ditherStrength, current.ditherStrength) != 0
				|| applied.atmosphericHorizon != current.atmosphericHorizon) {
				return true;
			}
			return current.heldWorldLight && !applied.heldWorldLight && !meshShadersActive;
		}

		/** Whether {@code fieldId} specifically differs from {@code applied} in a way needing a reload. */
		static boolean fieldNeedsReload(ShaderSettings applied, ShaderSettings current, boolean meshShadersActive, String fieldId) {
			return switch (fieldId) {
				case "visualSmoothFog" -> applied.smoothFog != current.smoothFog;
				case "visualGradientDithering" -> applied.dithering != current.dithering;
				case "visualDitherStrength" -> Float.compare(applied.ditherStrength, current.ditherStrength) != 0;
				case "visualAtmosphericHorizon" -> applied.atmosphericHorizon != current.atmosphericHorizon;
				case "visualHeldWorldLight" -> current.heldWorldLight && !applied.heldWorldLight && !meshShadersActive;
				default -> false;
			};
		}
	}

	private boolean meshShadersActive() {
		try {
			return RenderPlatform.isVulkanMeshShaderActive();
		} catch (RuntimeException | LinkageError e) {
			return false;
		}
	}

	private boolean shaderReloadPending() {
		return ShaderSettings.needsReload(appliedShaders, ShaderSettings.from(cfg), meshShadersActive());
	}

	@Override
	public void reloadShaders() {
		ShaderSettings requested = ShaderSettings.from(cfg);
		minecraft.reloadResourcePacks().thenRunAsync(() -> {
			appliedShaders = requested;
			shadersDirty = shaderReloadPending();
		}, minecraft);
	}

	@Override
	public boolean shadersDirty() {
		return shadersDirty;
	}

	@Override
	public boolean restartPending(String fieldId) {
		if ("guiHudFrameCache".equals(fieldId)) {
			if (isHudCacheBlockedByMod()) {
				return false;
			}
			if (cfg.guiHudFrameCache && "config".equals(MixinHealth.stoodDown().get("GuiRendererRetainedFrameMixin"))) {
				return true;
			}
		}
		return RestartGate.changedSinceStartup(cfg).contains(fieldId);
	}

	@Override
	public boolean shaderPending(String fieldId) {
		return shadersDirty && ShaderSettings.fieldNeedsReload(appliedShaders, ShaderSettings.from(cfg), meshShadersActive(), fieldId);
	}

	@Override
	public double frameDtSeconds() {
		return frameDt;
	}

	@Override
	public int targetFpsCap() {
		// With VSync on the cap is the monitor's refresh rate, which the frametime graph does not
		// know, so only a real FPS limit draws its reference line.
		if (vanilla.options.enableVsync().get()) {
			return 0;
		}
		return Math.max(0, FrameRateLimitPolicy.resolveEffectiveLimit(vanilla.options.framerateLimit().get(), cfg.extendedFpsLimit));
	}

	@Override
	public String highlight() {
		return query;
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
		vanillaBeforeVisit = vanilla.values();
		openingVanilla = true;
		try {
			minecraft.gui.setScreen(new VideoSettingsScreen(this, minecraft, minecraft.options));
		} finally {
			openingVanilla = false;
		}
	}

	/**
	 * Picking a page leaves search results for it; during a search, a page with matches first
	 * scrolls the results to its section, and a second click opens the page.
	 */
	private void selectTab(SettingsTab next) {
		boolean searching = searching();
		if (searching && matches.containsKey(next) && jumpedTab != next) {
			jumpedTab = next;
			jumpToResults(next);
			click();
			return;
		}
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
		revealTab(next);
		click();
	}

	private void jumpToResults(SettingsTab t) {
		int offset = 0;
		for (SettingRow row : rows) {
			if (row instanceof SettingRow.Header header && header.title.getContents() instanceof TranslatableContents tc
				&& tc.getKey().equals(t.titleKey())) {
				scrollTo(offset);
				return;
			}
			offset += row.height();
		}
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
		focusedRow = null;
		jumpedTab = null;
		matches.clear();
		rows = searching() ? SettingsTab.search(query, cfg, vanilla, matches) : tab.rows(cfg, vanilla);
		scrollPos = 0;
		targetScroll = 0;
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
		if (bulk) {
			bulkVanilla |= binding.isVanilla();
			return;
		}
		recomputeDirty();
		if (binding.isVanilla()) {
			showGpuWarningIfNeeded();
			return;
		}
		String field = binding.id();
		VisualsRuntime.invalidate();
		if (GUI_FEATURE_FIELDS.contains(field)) {
			GuiFeatures.init();
		}
		shadersDirty = shaderReloadPending();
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
		long now = System.nanoTime();
		double dt = lastFrameNs == 0 ? 1.0 : Math.min(0.25, (now - lastFrameNs) / 1.0e9);
		lastFrameNs = now;
		frameDt = dt;
		scrollPos = scrollDragging ? targetScroll : UiTheme.approach(scrollPos, targetScroll, dt);
		railScrollPos = UiTheme.approach(railScrollPos, railTargetScroll, dt);

		g.fill(0, 0, width, height, UiTheme.BACKDROP);
		renderTopRow(g, mouseX, mouseY);
		renderRail(g, mouseX, mouseY);
		SettingRow hovered = rowAt(mouseX, mouseY);
		renderRows(g, mouseX, mouseY);
		renderToolbar(g, mouseX, mouseY);
		super.extractRenderState(g, mouseX, mouseY, partialTick);
		SettingRow described = hovered != null ? hovered : focusedRow;
		renderRowTooltip(g, dragged != null || scrollDragging ? null : described);
	}

	private void renderTopRow(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		int sw = searchW();
		int boxW = searchBoxW();
		if (searchBox.getWidth() != boxW) {
			searchBox.setWidth(boxW);
		}
		boolean focused = searchBox.isFocused();
		boolean hover = inside(mouseX, mouseY, frameX, searchY, sw, TOP_ROW_H);
		UiTheme.box(g, frameX, searchY, sw, TOP_ROW_H, focused || hover ? UiTheme.PANEL_HOVER : UiTheme.PANEL);
		if (focused) {
			UiTheme.outline(g, frameX, searchY, sw, TOP_ROW_H, UiTheme.ACCENT);
		}
		if (searching()) {
			int cx = clearX();
			int cy = searchY + (TOP_ROW_H - CLEAR_SIZE) / 2;
			boolean over = inside(mouseX, mouseY, cx, cy, CLEAR_SIZE, CLEAR_SIZE);
			g.text(font, "x", cx + (CLEAR_SIZE - font.width("x")) / 2, UiTheme.centerY(font, cy, CLEAR_SIZE),
				over ? UiTheme.TEXT : UiTheme.TEXT_DIM, false);
			String count = matchCount();
			g.text(font, count, cx - 4 - font.width(count), UiTheme.centerY(font, searchY, TOP_ROW_H),
				matches.isEmpty() ? UiTheme.TEXT_FAINT : UiTheme.TEXT_DIM, false);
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
		int railScroll = (int) Math.round(railScrollPos);
		g.enableScissor(frameX, contentTop, frameX + railW, contentBottom);
		boolean overRail = mouseY >= contentTop && mouseY < contentBottom;
		SettingsTab.Group group = null;
		for (SettingsTab t : SettingsTab.values()) {
			if (t.group != group) {
				group = t.group;
				renderGroupHeader(g, group, groupY(group) - railScroll);
			}
			int y = navY(t) - railScroll;
			if (y + tabH <= contentTop || y >= contentBottom) {
				continue;
			}
			boolean selected = searching() ? t == jumpedTab : t == tab;
			boolean hover = overRail && inside(mouseX, mouseY, frameX, y, railW, tabH);
			UiTheme.box(g, frameX, y, railW, tabH, hover ? UiTheme.PANEL_HOVER : UiTheme.PANEL);
			if (selected) {
				UiTheme.box(g, frameX, y, railW, tabH, UiTheme.ACCENT_SOFT);
				g.fill(frameX, y, frameX + 2, y + tabH, UiTheme.ACCENT);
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
				g.text(font, count, frameX + railW - 6 - font.width(count), ty, UiTheme.ACCENT_TEXT, false);
			}
			if (hover) {
				g.setTooltipForNextFrame(font, Component.translatable(t.subtitleKey()), mouseX, mouseY);
			}
		}
		// Clipped rails fade out at the cut edge with a small arrow pointing at the hidden tabs.
		int mid = frameX + railW / 2;
		if (railScroll > 0) {
			g.fillGradient(frameX, contentTop, frameX + railW, contentTop + RAIL_FADE_H, 0xE0000000, 0x00000000);
			for (int i = 0; i < 3; i++) {
				g.fill(mid - i, contentTop + 1 + i, mid + i + 1, contentTop + 2 + i, UiTheme.TEXT_DIM);
			}
		}
		if (railScroll < maxRailScroll()) {
			g.fillGradient(frameX, contentBottom - RAIL_FADE_H, frameX + railW, contentBottom, 0x00000000, 0xE0000000);
			for (int i = 0; i < 3; i++) {
				g.fill(mid - i, contentBottom - 2 - i, mid + i + 1, contentBottom - 1 - i, UiTheme.TEXT_DIM);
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

	/** Unscrolled top of {@code group}'s header; subtract the drawn rail scroll to place. */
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

	/** Unscrolled top of {@code t}'s rail tab; subtract the drawn rail scroll to place. */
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
			renderEmptyState(g, mouseX, mouseY);
			return;
		}
		g.enableScissor(rowsX, contentTop, frameX + frameW, contentBottom);
		int y = contentTop - scroll();
		for (SettingRow row : rows) {
			int h = row.height();
			if (y + h > contentTop && y < contentBottom) {
				// No hover highlight while the scrollbar is being dragged: the rows are moving
				// under a still cursor, so a highlight would flicker across them.
				boolean hovered = dragged == row || dragged == null && !scrollDragging && isHover(mouseX, mouseY, y, h);
				row.render(this, g, rowsX, y, rowsW, mouseX, mouseY, hovered);
				if (row == focusedRow) {
					UiTheme.outline(g, rowsX, y, rowsW, h, UiTheme.ACCENT);
				}
			}
			y += h;
		}
		g.disableScissor();

		// Fade the cut edges of the scrolled option list, mirroring the sidebar rail's fades.
		if (scroll() > 0) {
			g.fillGradient(rowsX, contentTop, rowsX + rowsW, contentTop + RAIL_FADE_H, 0xE0000000, 0x00000000);
		}
		if (scroll() < maxScroll()) {
			g.fillGradient(rowsX, contentBottom - RAIL_FADE_H, rowsX + rowsW, contentBottom, 0x00000000, 0xE0000000);
		}
		if (scrollable()) {
			int barX = scrollbarX();
			int view = contentBottom - contentTop;
			int thumb = thumbHeight();
			int thumbY = thumbY();
			boolean over = scrollDragging || inside(mouseX, mouseY, barX, thumbY, SCROLLBAR_W, thumb);
			UiTheme.outline(g, barX, contentTop, SCROLLBAR_W, view, UiTheme.BORDER);
			UiTheme.box(g, barX + 2, thumbY + 2, SCROLLBAR_W - 4, thumb - 4, over ? UiTheme.TEXT : UiTheme.SCROLLBAR);
		}
	}

	private record Rect(int x, int y, int w, int h) {
		boolean contains(double mx, double my) {
			return inside(mx, my, x, y, w, h);
		}
	}

	private Rect emptyCard() {
		int w = Math.min(rowsW - 16, 260);
		return new Rect(rowsX + (rowsW - w) / 2, contentTop + 16, w, EMPTY_CARD_H);
	}

	private Rect emptyClearButton() {
		Rect card = emptyCard();
		Component label = UiTheme.tr("ephemera.ui.clearSearch", "Clear Search");
		int w = font.width(label) + 20;
		return new Rect(card.x() + (card.w() - w) / 2, card.y() + card.h() - TOOLBAR_H - 6, w, TOOLBAR_H);
	}

	/** No search results: a card with the message and a Clear Search button. */
	private void renderEmptyState(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		if (!searching()) {
			return;
		}
		Rect card = emptyCard();
		UiTheme.box(g, card.x(), card.y(), card.w(), card.h(), UiTheme.PANEL);
		UiTheme.outline(g, card.x(), card.y(), card.w(), card.h(), UiTheme.BORDER);
		String text = UiTheme.fit(font, Component.translatable("ephemera.ui.noResults", query).getString(), card.w() - 12);
		g.text(font, text, card.x() + (card.w() - font.width(text)) / 2, card.y() + 8, UiTheme.TEXT_DIM, false);
		Rect b = emptyClearButton();
		boolean over = b.contains(mouseX, mouseY);
		UiTheme.box(g, b.x(), b.y(), b.w(), b.h(), over ? UiTheme.ACCENT_HOVER : UiTheme.ACCENT);
		Component label = UiTheme.tr("ephemera.ui.clearSearch", "Clear Search");
		g.text(font, label, b.x() + (b.w() - font.width(label)) / 2, UiTheme.centerY(font, b.y(), b.h()), UiTheme.ON_ACCENT, false);
	}

	/**
	 * Reese's option tooltip: after a short hover, the description and default sit in a box as wide
	 * as the row, directly under it, or above it when that has more room, always on screen, fading
	 * in over ~120 ms instead of popping. A modified option that still waits on a restart or
	 * shader reload carries an amber status tag so its toolbar warning is traceable.
	 */
	private void renderRowTooltip(GuiGraphicsExtractor g, SettingRow hovered) {
		long now = System.currentTimeMillis();
		if (hovered != tooltipRow) {
			tooltipRow = hovered;
			tooltipSince = now;
			tooltipAlpha = 0.0;
			return;
		}
		boolean due = hovered != null && hovered.hasTooltip() && now - tooltipSince >= TOOLTIP_DELAY_MS;
		tooltipAlpha = UiTheme.approach(tooltipAlpha, due ? 1.0 : 0.0, frameDt, 0.02);
		if (!due || tooltipAlpha <= 0.0) {
			return;
		}
		int wrapW = Math.max(60, rowsW - 8);
		Component description = hovered.description();
		Component defaults = hovered.defaultText();
		String hint = hovered instanceof SettingRow.OptionRow<?> option && option.enabled() && option.binding.modified()
			? UiTheme.tr("ephemera.ui.resetHint", "Shift+Right-Click to reset").getString() : null;
		String gateTag = gateTag(hovered);
		List<FormattedCharSequence> body = description == null ? List.of() : font.split(description, wrapW);
		String footer = defaults == null ? null : defaults.getString();
		if (footer != null && hint != null && font.width(footer + "  ·  " + hint) <= wrapW) {
			footer = footer + "  ·  " + hint;
			hint = null;
		}
		int lines = body.size() + (footer != null ? 1 : 0) + (hint != null ? 1 : 0) + (gateTag != null ? 1 : 0);
		if (lines == 0) {
			return;
		}
		int boxH = lines * TOOLTIP_LINE_H + 3;
		int top = rowTop(hovered);
		int y = UiTheme.popupY(top, top + hovered.height(), boxH, contentTop, contentBottom, height);
		g.nextStratum();
		UiTheme.box(g, rowsX, y, rowsW, boxH, UiTheme.withAlpha(UiTheme.TOOLTIP_BACK, tooltipAlpha));
		UiTheme.outline(g, rowsX, y, rowsW, boxH, UiTheme.withAlpha(UiTheme.TOOLTIP_BORDER, tooltipAlpha));
		int ty = y + 3;
		for (FormattedCharSequence line : body) {
			g.text(font, line, rowsX + 4, ty, UiTheme.withAlpha(UiTheme.TEXT, tooltipAlpha), false);
			ty += TOOLTIP_LINE_H;
		}
		if (footer != null) {
			g.text(font, UiTheme.fit(font, footer, wrapW), rowsX + 4, ty, UiTheme.withAlpha(UiTheme.TEXT_DIM, tooltipAlpha), false);
			ty += TOOLTIP_LINE_H;
		}
		if (hint != null) {
			g.text(font, UiTheme.fit(font, hint, wrapW), rowsX + 4, ty, UiTheme.withAlpha(UiTheme.TEXT_FAINT, tooltipAlpha), false);
			ty += TOOLTIP_LINE_H;
		}
		if (gateTag != null) {
			g.text(font, UiTheme.fit(font, gateTag, wrapW), rowsX + 4, ty, UiTheme.withAlpha(UiTheme.WARN, tooltipAlpha), false);
		}
	}

	/** "Restart required" / "Shader reload" for a modified option still waiting on its gate. */
	private String gateTag(SettingRow row) {
		if (!(row instanceof SettingRow.OptionRow<?> option) || !option.gatePending(this)) {
			return null;
		}
		return option.gate() == SettingRow.OptionRow.Gate.RESTART
			? UiTheme.tr("ephemera.ui.gate.restart", "Restart required").getString()
			: UiTheme.tr("ephemera.ui.gate.shader", "Shader reload").getString();
	}

	// --- toolbar ---

	private record ToolbarButton(int x, int w, Component label, boolean left, boolean primary, boolean warn, boolean enabled, Runnable action) {}

	/**
	 * Done, Undo, Reset Page (and Reload while shaders are stale) right-aligned under the frame,
	 * and the vanilla-screen link on the left, shortened to "Vanilla" when space is tight.
	 */
	private List<ToolbarButton> toolbarButtons() {
		Component done = Component.translatable("ephemera.ui.done");
		Component undo = Component.translatable("ephemera.ui.undo");
		Component reset = Component.translatable(resetArmed ? "ephemera.ui.resetConfirm" : "ephemera.ui.resetPage");
		int right = frameX + frameW;
		List<ToolbarButton> buttons = new ArrayList<>(5);
		int doneW = buttonWidth(done);
		buttons.add(new ToolbarButton(right - doneW, doneW, done, false, true, false, true, this::onClose));
		right -= doneW + BUTTON_GAP;
		int undoW = buttonWidth(undo);
		buttons.add(new ToolbarButton(right - undoW, undoW, undo, false, false, false, undoable(), this::onUndo));
		right -= undoW + BUTTON_GAP;
		int resetW = buttonWidth(reset);
		boolean resettable = !searching() && pageModified();
		buttons.add(new ToolbarButton(right - resetW, resetW, reset, false, false, resetArmed, resettable || resetArmed, this::onResetPage));
		right -= resetW + BUTTON_GAP;
		if (shadersDirty) {
			Component reload = UiTheme.tr("ephemera.ui.reloadShort", "Reload");
			int reloadW = Math.min(font.width(reload) + 16, Math.max(0, right - frameX));
			// The stale-shader Reload button always stays visible: it is placed before the vanilla
			// link, which shortens to "Vanilla" and then yields its space entirely rather than
			// pushing the reload warning off the toolbar on narrow or GUI-scale-4 windows.
			if (reloadW >= 24) {
				buttons.add(new ToolbarButton(right - reloadW, reloadW, reload, false, false, true, true, this::reloadShaders));
				right -= reloadW + BUTTON_GAP;
			}
		}
		Component vanillaLink = Component.translatable("ephemera.ui.vanillaScreen");
		int linkW = buttonWidth(vanillaLink);
		if (frameX + linkW > right) {
			vanillaLink = UiTheme.tr("ephemera.ui.vanillaShort", "Vanilla");
			linkW = font.width(vanillaLink) + 12;
		}
		if (frameX + linkW <= right) {
			buttons.add(new ToolbarButton(frameX, linkW, vanillaLink, true, false, false, true, this::openVanilla));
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
			if (b.left()) {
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
		return RestartGate.required(cfg, MixinHealth.stoodDown().get("GuiRendererRetainedFrameMixin"), isHudCacheBlockedByMod())
			|| videoRestartRequired();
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

	/**
	 * Config fields read once while mixins apply, so a change only takes effect after a restart,
	 * and the values they had when the game started.
	 */
	public static final class RestartGate {
		public static final Set<String> RESTART_REQUIRED_FIELDS = Set.of(
			"terrainEngineEnabled", "terrainVulkanMeshShaders", "terrainAsyncGraphUpdates",
			"backendGlDispatchCache", "backendGlNoErrorContext", "backendVulkanDispatchCache",
			"backendVulkanBufferViewCache", "backendVulkanModernGpu", "guiHudFrameCache",
			"memoryCompactBlockStates", "memoryFreeSpriteMipmaps", "memoryDeduplicateShapes",
			"memoryDeduplicateModels", "memoryTrimNativeBuffers", "loadingNonBlockingReload",
			"engineFastMath", "engineFastChunkLookup", "engineFastLighting", "engineFastCollisions",
			"engineFastPalettedStorage", "engineFastWorldgenNoise", "engineFastBiomeLookup",
			"engineLightmapCaching", "engineIdleShortCircuits",
			"engineWorkerPriorityIsolation", "networkFlushConsolidation", "networkFastVarInt",
			"modStandDownEnabled");
		private static final Field[] FIELDS = resolve();
		private static EphemeraConfig startupConfig;

		private RestartGate() {}

		/** Records the startup values once; later calls are ignored. */
		public static synchronized void capture(EphemeraConfig cfg) {
			if (startupConfig == null) {
				startupConfig = copyGated(cfg);
			}
		}

		public static boolean requiresRestart(String field) {
			return RESTART_REQUIRED_FIELDS.contains(field);
		}

		/** Restart-gated fields whose value in {@code cfg} differs from startup. */
		public static synchronized List<String> changedSinceStartup(EphemeraConfig cfg) {
			return startupConfig == null ? List.of() : changed(startupConfig, cfg);
		}

		/**
		 * Single source of truth for whether {@code cfg} needs a restart over startup: any
		 * restart-gated field changed, except the HUD cache when another mod blocks it (it never
		 * applies anyway), plus the HUD cache turned on while its mixin stood down for config
		 * reasons at startup. {@code hudCacheStandDown} is the GuiRendererRetainedFrameMixin
		 * stand-down reason, or null when it applied.
		 */
		public static synchronized boolean required(EphemeraConfig cfg, String hudCacheStandDown, boolean hudCacheBlockedByMod) {
			for (String field : changedSinceStartup(cfg)) {
				if (!field.equals("guiHudFrameCache") || !hudCacheBlockedByMod) {
					return true;
				}
			}
			return cfg.guiHudFrameCache && "config".equals(hudCacheStandDown) && !hudCacheBlockedByMod;
		}

		static List<String> changed(EphemeraConfig startup, EphemeraConfig current) {
			List<String> changed = new ArrayList<>(0);
			for (Field f : FIELDS) {
				try {
					if (!Objects.equals(f.get(startup), f.get(current))) {
						changed.add(f.getName());
					}
				} catch (IllegalAccessException e) {
					throw new IllegalStateException(e);
				}
			}
			return changed;
		}

		/** A config holding {@code source}'s restart-gated values (the only ones compared). */
		static EphemeraConfig copyGated(EphemeraConfig source) {
			EphemeraConfig copy = new EphemeraConfig();
			for (Field f : FIELDS) {
				try {
					f.set(copy, f.get(source));
				} catch (IllegalAccessException e) {
					throw new IllegalStateException(e);
				}
			}
			return copy;
		}

		private static Field[] resolve() {
			List<Field> fields = new ArrayList<>();
			for (String name : RESTART_REQUIRED_FIELDS) {
				try {
					fields.add(EphemeraConfig.class.getField(name));
				} catch (NoSuchFieldException e) {
					throw new IllegalStateException("Unknown restart-gated config field: " + name, e);
				}
			}
			return fields.toArray(new Field[0]);
		}
	}

	// --- row geometry ---

	private int scroll() {
		return (int) Math.round(scrollPos);
	}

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

	private int maxScroll() {
		return Math.max(0, totalHeight() - (contentBottom - contentTop));
	}

	private void clampScroll() {
		int max = maxScroll();
		targetScroll = Math.max(0, Math.min(max, targetScroll));
		scrollPos = Math.max(0, Math.min(max, scrollPos));
	}

	/** Eases the rows to {@code offset}. */
	private void scrollTo(int offset) {
		targetScroll = offset;
		clampScroll();
	}

	/** Moves the rows to {@code offset} at once (scrollbar dragging). */
	private void jumpTo(int offset) {
		targetScroll = offset;
		clampScroll();
		scrollPos = targetScroll;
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
		return contentTop + (int) ((long) travel * scroll() / Math.max(1, totalHeight() - view));
	}

	private void scrollToThumb(double mouseY) {
		int view = contentBottom - contentTop;
		int travel = Math.max(1, view - thumbHeight());
		jumpTo((int) Math.round((mouseY - scrollGrab - contentTop) * (totalHeight() - view) / travel));
	}

	private static boolean inside(double mouseX, double mouseY, int x, int y, int w, int h) {
		return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
	}

	private boolean isHover(double mouseX, double mouseY, int y, int h) {
		return mouseX >= rowsX && mouseX < rowsX + rowsW
			&& mouseY >= Math.max(y, contentTop) && mouseY < Math.min(y + h, contentBottom);
	}

	private SettingRow rowAt(double mouseX, double mouseY) {
		int y = contentTop - scroll();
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
		return contentTop - scroll() + rowOffset(rows.indexOf(target));
	}

	/** Unscrolled offset of row {@code index} from the top of the list. */
	private int rowOffset(int index) {
		int y = 0;
		for (int i = 0; i < index; i++) {
			y += rows.get(i).height();
		}
		return y;
	}

	// --- input ---

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		focusedRow = null;
		boolean wasArmed = resetArmed;
		try {
			if (super.mouseClicked(event, doubleClick)) {
				return true;
			}
			return handleClick(event.x(), event.y(), event.button(), event.hasShiftDown());
		} finally {
			if (wasArmed) {
				// The click after arming either confirmed Reset Page or cancels it.
				resetArmed = false;
			}
		}
	}

	private boolean handleClick(double mx, double my, int button, boolean shift) {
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
			int railScroll = (int) Math.round(railScrollPos);
			for (SettingsTab t : SettingsTab.values()) {
				if (inside(mx, my, frameX, navY(t) - railScroll, railW, tabH)) {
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
			if (rows.isEmpty() && searching() && emptyClearButton().contains(mx, my)) {
				clearSearch();
				click();
				return true;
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
		if (row instanceof SettingRow.OptionRow<?> option && (button == 2 || button == 1 && shift)) {
			if (option.reset(this)) {
				click();
			}
			return true;
		}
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
		if (mouseY >= contentTop && mouseY < contentBottom) {
			if (mouseX >= frameX && mouseX < frameX + railW) {
				if (maxRailScroll() > 0) {
					railTargetScroll -= (int) Math.round(scrollY * tabH * 2);
					clampRailScroll();
				}
				return true;
			}
			if (mouseX >= rowsX && mouseX < frameX + frameW) {
				scrollTo(targetScroll - (int) Math.round(scrollY * SettingRow.HEIGHT * 2));
				return true;
			}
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
			focusedRow = null;
			setFocused(searchBox);
			searchBox.moveCursorToEnd(false);
			searchBox.setHighlightPos(0);
			return true;
		}
		if (key == InputConstants.KEY_Z && event.hasControlDown() && !typing) {
			if (undoable()) {
				onUndo();
				click();
			}
			return true;
		}
		if (searching() && key == InputConstants.KEY_TAB) {
			moveRowFocus(event.hasShiftDown() ? -1 : 1);
			return true;
		}
		if (typing) {
			focusedRow = null;
			if (searching() && (key == InputConstants.KEY_DOWN || key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER)) {
				focusedRow = null;
				moveRowFocus(1);
				return true;
			}
			if (searchBox.keyPressed(event)) {
				return true;
			}
			// Cursor keys belong to the search field, never to the row under the mouse.
			if (key == InputConstants.KEY_LEFT || key == InputConstants.KEY_RIGHT
				|| key == InputConstants.KEY_HOME || key == InputConstants.KEY_END || key == InputConstants.KEY_UP) {
				return true;
			}
		}
		if (key == InputConstants.KEY_TAB) {
			SettingsTab[] tabs = SettingsTab.values();
			int step = event.hasShiftDown() ? tabs.length - 1 : 1;
			selectTab(tabs[(tab.ordinal() + step) % tabs.length]);
			return true;
		}
		if (key == InputConstants.KEY_DOWN || key == InputConstants.KEY_UP) {
			moveRowFocus(key == InputConstants.KEY_DOWN ? 1 : -1);
			return true;
		}
		if (focusedRow != null && event.isSelection() && focusedRow.activate(this)) {
			click();
			return true;
		}
		if (key == InputConstants.KEY_LEFT || key == InputConstants.KEY_RIGHT) {
			SettingRow row = focusedRow != null ? focusedRow : rowAt(lastMouseX, lastMouseY);
			if (row != null && row.nudge(this, key == InputConstants.KEY_RIGHT ? 1 : -1, event.hasShiftDown())) {
				click();
				return true;
			}
		}
		int page = contentBottom - contentTop;
		switch (key) {
			case InputConstants.KEY_PAGEDOWN -> scrollTo(targetScroll + page);
			case InputConstants.KEY_PAGEUP -> scrollTo(targetScroll - page);
			case InputConstants.KEY_HOME -> scrollTo(0);
			case InputConstants.KEY_END -> scrollTo(maxScroll());
			default -> {
				return super.keyPressed(event);
			}
		}
		return true;
	}

	/**
	 * Moves keyboard focus to the next interactive row in {@code step}'s direction, starting from
	 * the focused row or else the first row in view, and scrolls it into view. In search results,
	 * stepping past either end returns focus to the search field.
	 */
	private void moveRowFocus(int step) {
		int start = focusedRow != null ? rows.indexOf(focusedRow) : -1;
		int index = start >= 0 ? start + step : firstVisibleRow(step);
		for (; index >= 0 && index < rows.size(); index += step) {
			SettingRow row = rows.get(index);
			if (row.interactive()) {
				setFocused(null);
				focusedRow = row;
				revealRow(index);
				return;
			}
		}
		if (searching()) {
			focusedRow = null;
			setFocused(searchBox);
		}
	}

	/** First row in view (or last, when moving up); the row a fresh Down/Up press starts from. */
	private int firstVisibleRow(int step) {
		int view = contentBottom - contentTop;
		int y = 0;
		int last = -1;
		for (int i = 0; i < rows.size(); i++) {
			int h = rows.get(i).height();
			boolean visible = y + h > targetScroll && y < targetScroll + view;
			if (visible && step > 0) {
				return i;
			}
			if (visible) {
				last = i;
			}
			y += h;
		}
		return step > 0 ? rows.size() : last;
	}

	/** Scrolls just enough to show row {@code index}, plus its section header when directly above. */
	private void revealRow(int index) {
		int view = contentBottom - contentTop;
		int top = rowOffset(index);
		int bottom = top + rows.get(index).height();
		if (index > 0 && rows.get(index - 1) instanceof SettingRow.Header header) {
			top -= header.height();
		}
		if (top < targetScroll) {
			scrollTo(top);
		} else if (bottom > targetScroll + view) {
			scrollTo(bottom - view);
		}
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

	private static boolean sameConfig(EphemeraConfig a, EphemeraConfig b) {
		for (Field f : EphemeraConfig.class.getFields()) {
			if (Modifier.isStatic(f.getModifiers()) || Modifier.isFinal(f.getModifiers())) {
				continue;
			}
			try {
				if (!Objects.deepEquals(f.get(a), f.get(b))) {
					return false;
				}
			} catch (IllegalAccessException e) {
				throw new IllegalStateException(e);
			}
		}
		return true;
	}
}
