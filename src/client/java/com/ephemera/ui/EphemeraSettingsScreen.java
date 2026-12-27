package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.EphemeraClient;
import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.ConfigStore;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.mixin.client.ui.OptionsStartupAccessor;
import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.platform.Win32BufferedRawMouse;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.visuals.TerrainFilterPreview;
import com.ephemera.visuals.VisualsDiagnostics;
import com.ephemera.visuals.VisualsRuntime;
import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.UnsupportedGraphicsWarningScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.GpuWarnlistManager;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Left-aligned video settings with delayed option tooltips. Changes apply live and Done or Esc saves them.
 */
public final class EphemeraSettingsScreen extends Screen implements SettingRow.Host {
	private static final SettingsTab[] TABS = SettingsTab.values();
	private static final SettingsTab.Group[] GROUPS = SettingsTab.Group.values();
	private static final Set<String> DISPLAY_RUNTIME_FIELDS = Set.of(
		"borderlessFlipOptimization", "windowsLowLatencyRuntime", "windowsBufferedRawMouseInput",
		"captureOptimizationMode");
	private static final Set<String> GUI_FEATURE_FIELDS = Set.of(
		"guiLayerIndexing", "guiFastLtrText", "guiMergeTextDecorations",
		"guiFontAtlasResizing", "guiFontAtlasSize", "guiAnimatedItemBaking",
		"guiGlintRateLimit", "guiGlintFps", "guiSkipTextTranslucencySort",
		"guiHudLayerReplay", "guiHudFrameCache", "unfocusedFpsLimitEnabled", "unfocusedFpsLimit");
	private static final String[] HUD_CACHE_CONFLICT_MODS = {
		"immediatelyfast", "modernui", "gnetum", "exordium", "vulkanmod"};
	private static final String VERSION = modVersion(EphemeraCommon.MOD_ID);
	private static final String VERSION_TAG = VERSION.isEmpty() ? "" : "v" + VERSION;
	private static final String MC_VERSION = modVersion("minecraft");
	private static final int TOP_ROW_H = 20;
	private static final int TOOLBAR_H = 20;
	private static final int BUTTON_MIN_W = 48;
	private static final int BUTTON_GAP = 4;
	private static final int TAB_H = 24;
	private static final int GROUP_H = 24;
	private static final int COMPACT_H = 15;
	private static final int GROUP_GAP = 4;
	private static final int RAIL_MIN_W = 112;
	private static final Component DONE = Component.translatable("ephemera.ui.done");
	private static final Component VIDEO_TITLE = Component.translatable("options.videoTitle");
	private static final Component RESULTS_TITLE = Component.translatable("ephemera.ui.resultsTitle");
	private static final Component RESULTS_HELP = Component.translatable("ephemera.ui.resultsHelp");
	private static final int RAIL_FADE_H = 10;
	private static final int SCROLLBAR_W = 8;
	private static final int CLEAR_SIZE = 12;
	/** Magnifying glass left of the search text, and the gap between them. */
	private static final int SEARCH_ICON = 13;
	private static final int SEARCH_ICON_GAP = 2;
	private static final int TOOLTIP_LINE_H = 12;
	private static final long TOOLTIP_DELAY_NS = 115_000_000L;
	private static final int EMPTY_CARD_H = 74;
	private static final int CHIP_H = 14;
	private static final int CHIP_GAP = 4;
	/** Reserved search filters listing modified, restart-pending, or shader-reload-pending options. */
	static final String MODIFIED_QUERY = ":modified";
	static final String RESTART_QUERY = ":restart";
	static final String SHADERS_QUERY = ":shaders";
	static final List<String> FILTER_TOKENS = List.of(MODIFIED_QUERY, RESTART_QUERY, SHADERS_QUERY);
	private static final int MAX_UNDO_STEPS = 64;
	private static final MutableComponent SEARCH_LABEL = Component.translatable("ephemera.ui.search");
	/** Faint keyboard shortcut shown inside an empty, unfocused search bar. */
	private static final Component SEARCH_HINT = Component.translatable("ephemera.ui.searchHint");
	private static final Component CHANGED_ONLY = Component.translatable("ephemera.ui.changedOnly");

	private static SettingsTab lastTab = SettingsTab.GENERAL;
	private static boolean openingVanilla;
	/** Shader-backed visuals as of the last completed reload; survives closing the screen. */
	private static ShaderSettings appliedShaders;

	record UndoState(EphemeraConfig cfg, Map<OptionInstance<?>, Object> vanilla) {
		@SuppressWarnings("unchecked")
		<T> T valueOf(OptionInstance<T> option) {
			return vanilla.containsKey(option) ? (T) vanilla.get(option) : option.get();
		}
	}

	private final Screen parent;
	private final EphemeraConfig cfg = EphemeraCommon.config();
	private final EphemeraConfig openingConfig = copyOf(cfg);
	private final VanillaVideoOptions vanilla;
	private final GpuWarnlistManager gpuWarnings;
	private final Map<SettingsTab, Integer> matches = new EnumMap<>(SettingsTab.class);
	private final Deque<UndoState> undoStack = new ArrayDeque<>();
	private final Deque<UndoState> redoStack = new ArrayDeque<>();
	/** What the sidebar counts changes against, also on pages first built after an edit. */
	private final UndoState openingState;
	private UndoState lastCommittedState;
	private UndoState dragStartState;

	private SettingsTab tab = lastTab;
	private SettingsTab railFocus;
	private boolean refreshFilter;
	private static boolean reducedMotion;
	private static final String EDITED_QUERY = ":edited";
	private List<SettingRow> rows;
	private record ReturnPoint(List<SettingRow> rows, int offset, SettingRow focus) {}
	private final Deque<ReturnPoint> detailStack = new ArrayDeque<>();

	/** The full page remains the source for search, badges, setup and reset. */
	static List<SettingRow> visibleRows(List<SettingRow> page) {
		List<SettingRow> visible = new ArrayList<>(page.size());
		boolean collapsed = false;
		for (SettingRow row : page) {
			if (row instanceof SettingRow.Header header) {
				collapsed = header.collapsed;
			} else if (collapsed) continue;
			visible.add(row);
		}
		return visible;
	}

	@Override public void fold(SettingRow.Header header) {
		int offset = rowOffset(rows.indexOf(header)) - scroll();
		rows = visibleRows(tabRowsFor(tab));
		layoutRows();
		jumpTo(rowOffset(rows.indexOf(header)) - offset);
	}

	@Override public void details(List<SettingRow> body) {
		SettingRow source = focusedRow != null ? focusedRow : rowAt(lastMouseX, lastMouseY);
		detailStack.push(new ReturnPoint(rows, scroll(), source));
		rows = new ArrayList<>(body.size() + 1);
		rows.add(new SettingRow.Action("back", SettingRow.Host::back));
		rows.addAll(body);
		setFocused(null);
		focusedRow = keyboardNavActive ? rows.getFirst() : null;
		focusedToolbar = null;
		tooltipRow = null;
		cachedToolbarButtons = null;
		layoutRows();
		jumpTo(0);
	}

	@Override public void back() {
		if (detailStack.isEmpty()) return;
		var saved = detailStack.pop();
		rows = saved.rows();
		focusedRow = keyboardNavActive ? saved.focus() : null;
		focusedToolbar = null;
		tooltipRow = null;
		cachedToolbarButtons = null;
		layoutRows();
		jumpTo(saved.offset());
	}

	@Override public void confirmClear(Runnable action) {
		details(List.of(new SettingRow.Note(Component.translatable("ephemera.note.clear")),
			new SettingRow.Action("clearHistory", h -> { back(); action.run(); })));
	}

	@Override public void jump(SettingsTab next, String field) {
		if (searching()) clearSearch();
		detailStack.clear();
		tab = lastTab = next;
		SettingRow target = null;
		SettingRow.Header group = null;
		for (SettingRow row : tabRowsFor(next)) {
			if (row instanceof SettingRow.Header header) group = header;
			if (row instanceof SettingRow.Header h && h.title.getContents() instanceof TranslatableContents key
					&& key.getKey().equals(field) || row instanceof SettingRow.OptionRow<?> option &&
					(option.binding.id().equals(field) || option.title().getContents() instanceof TranslatableContents caption
						&& caption.getKey().equals(field))) {
				if (group != null) group.collapsed = false;
				target = row;
				break;
			}
		}
		rebuildRows();
		revealTab(tab);
		if (target != null) {
			jumpTo(rowOffset(rows.indexOf(target)));
			if (target.focusable()) {
				focusedRow = target;
				keyboardNavActive = true;
			}
		}
	}

	private void filter(String token) {
		while (!detailStack.isEmpty()) back();
		searchBox.setValue(token);
		setFocused(null);
	}

	@Override public void previewHud() {
		if (minecraft.level != null && cfg.diagnosticsHudOverlay) beginPreview(PREVIEW_TOGGLE);
		else details(List.of(new SettingRow.Note(Component.translatable("ephemera.note.hud"))));
	}

	@Override public boolean appliesOnClose(Binding<?> binding) {
		if (!(binding instanceof Binding.Vanilla<?> v)) return false;
		var options = vanilla.options;
		return (v.option == options.mipmapLevels() || v.option == options.textureFiltering()
			|| v.option == options.maxAnisotropyBit() || v.id().equals("options.fullscreen.resolution"))
			&& !v.equalsValue(v.valueIn(openingState));
	}

	private void showTools() {
		while (!detailStack.isEmpty()) back();
		var actions = new ArrayList<SettingRow>();
		actions.add(new SettingRow.Note(Component.translatable("ephemera.note.keys")));
		int edited = 0;
		List<SettingRow> onClose = new ArrayList<>();
		for (SettingsTab page : TABS) {
			for (SettingRow row : tabRowsFor(page)) {
				if (row instanceof SettingRow.OptionRow<?> option && appliesOnClose(option.binding)) {
					onClose.add(new SettingRow.Action("parent", h -> jump(page, option.binding.id())).labelledBy(option::title));
				}
			}
			tabChanges.get(page).refresh();
			Integer badge = tabBadge(page);
			if (badge != null) edited += badge;
		}
		Component editedLabel = Component.translatable("ephemera.action.edited", edited);
		actions.add(new SettingRow.Action("edited", h -> filter(EDITED_QUERY)).labelledBy(() -> editedLabel));
		for (String token : FILTER_TOKENS) {
			int total = SettingsTab.searchFiltered(filterForQuery(token), this::tabRowsFor, new EnumMap<>(SettingsTab.class),
				this::restartPending, this::shaderPending).stream().mapToInt(row -> row instanceof SettingRow.OptionRow<?> ? 1 : 0).sum();
			actions.add(new SettingRow.Action(token.substring(1), h -> filter(token))
				.labelledBy(() -> Component.translatable("ephemera.action." + token.substring(1), total)));
		}
		if (!onClose.isEmpty()) actions.add(new SettingRow.Action("onClose", h -> h.details(onClose))
			.labelledBy(() -> Component.translatable("ephemera.action.onClose", onClose.size())));
		if (searching()) actions.add(new SettingRow.Action("clearSearch", h -> filter("")));
		actions.add(new SettingRow.Action("diagnostics", h -> jump(SettingsTab.DIAGNOSTICS, "ephemera.section.health")));
		actions.add(new SettingRow.Action("motion", h -> reducedMotion = !reducedMotion)
			.labelledBy(() -> Component.translatable(reducedMotion ? "ephemera.action.motionOn" : "ephemera.action.motionOff")));
		actions.add(new SettingRow.Action("vanilla", h -> { back(); openVanilla(); }));
		if (minecraft.level != null) actions.add(new SettingRow.Action("preview", h -> { back(); beginPreview(PREVIEW_TOGGLE); }));
		if (redoable()) actions.add(new SettingRow.Action("redo", h -> { back(); onRedo(); }));
		if (shadersDirty) actions.add(new SettingRow.Action("reloadShaders", h -> { back(); reloadShaders(); }));
		if (FrameRateLimitBinding.canMatch(displayHz())) {
			actions.add(new SettingRow.Action("matchHz", h -> {
				for (SettingRow row : tabRowsFor(SettingsTab.GENERAL)) {
					if (FrameRateLimitBinding.matchDisplay(row, this)) break;
				}
				back();
			}).labelledBy(() -> Component.translatable("ephemera.action.matchHz", displayHz())));
		}
		details(actions);
	}

	private void inspect(SettingRow row) {
		if (row instanceof SettingRow.Action action && action.review(this)) return;
		List<SettingRow> info = new ArrayList<>();
		if (row.title() != null) info.add(new SettingRow.Header(row.title()));
		if (row.description() != null) info.add(new SettingRow.Note(row.description()));
		if (row instanceof SettingRow.OptionRow<?> option) {
			if (option.requiresNote() != null) info.add(new SettingRow.Note(Component.literal(option.requiresNote())));
			info.add(new SettingRow.Note(option.defaultText()));
			if (option.gate() != SettingRow.OptionRow.Gate.NONE)
				info.add(new SettingRow.Note(Component.translatable(option.gate() == SettingRow.OptionRow.Gate.RESTART
					? "ephemera.ui.gate.restart" : "ephemera.ui.gate.shader")));
			if (appliesOnClose(option.binding)) info.add(new SettingRow.Note(Component.translatable("ephemera.ui.onClose")));
			if (option.enabled() && option instanceof SettingRow.Choice<?> choice) choice.addChoices(info);
			if (option.enabled() && option instanceof SettingRow.Slider<?> slider) slider.addEntry(info);
			if (option.parentId() != null) {
				for (SettingsTab t : TABS) {
					if (tabRowsFor(t).stream().anyMatch(r -> r instanceof SettingRow.OptionRow<?> parent && parent.binding.id().equals(option.parentId()))) {
						info.add(new SettingRow.Action("parent", h -> jump(t, option.parentId())));
						break;
					}
				}
			}
			if (option.enabled() && option.binding.modified()) info.add(new SettingRow.Action("resetRow", h -> { back(); option.reset(this); }));
		}
		details(info);
	}

	private void speakRow(SettingRow row) {
		if (row == null) return;
		Component spoken = row.narration();
		if (spoken != null) minecraft.getNarrator().saySystemNow(spoken);
	}

	private static final int PREVIEW_TOGGLE = -9;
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
	private boolean shadersDirty;
	private boolean lastAppliedTearFree = cfg.backendVulkanTearFreeUncapped;
	private boolean lastAppliedMailbox = cfg.backendVulkanMailboxUncapped;
	private boolean dirty;
	private boolean watching;
	/** Inside Reset Page or Undo: per-row side effects wait for {@link #afterBulkChange()}. */
	private boolean bulk;
	private boolean bulkVanilla;
	private Map<OptionInstance<?>, Object> vanillaBeforeVisit;
	private SettingRow dragged;
	private SettingRow focusedRow;
	/** Keyboard-focused bottom toolbar button slot, or null when focus is on rows/search. */
	private ToolbarSlot focusedToolbar;
	// Keep the settings screen mounted and paused. Only the initiating input ends the hold.
	private static final int NO_PREVIEW = -1;
	private static final int PREVIEW_MOUSE = -2; // 0 is SDL's unknown scancode
	private int previewInput = NO_PREVIEW;
	private TerrainFilterPreview terrainPreview;
	private String currentFilterLabel;
	private String comparisonFilterLabel;
	private String terrainFilterNotice;
	/** Page whose results the rail jumped to during a search. */
	private SettingsTab jumpedTab;
	private SettingRow tooltipRow;
	private long tooltipSince;
	/** Eased tooltip opacity, 0..1, for the ~120 ms fade-in after the hover delay. */
	private double tooltipAlpha;
	/** Flat mini-tooltip state for the rail tab subtitles, backend health chip, and toolbar status. */
	private final MiniTip railTip = new MiniTip();
	private final MiniTip healthTip = new MiniTip();
	private final MiniTip statusTip = new MiniTip();
	/** Tab whose subtitle mini-tooltip is visible this frame, drawn late so rows never cover it. */
	private SettingsTab railTipShown;
	private boolean healthTipShown;
	/** Per-screen cached gate and modified state (recomputed on init / setting changes, never per frame). */
	private final Set<String> pendingRestartFields = new HashSet<>();
	private boolean restartRequiredCached;
	private ShaderSettings cachedCurrentShaders = ShaderSettings.from(cfg);
	private boolean cachedMeshShadersActive;
	private final Map<SettingsTab, List<SettingRow>> tabRows = new EnumMap<>(SettingsTab.class);
	private final Map<SettingsTab, SettingsTab.Changes> tabChanges = new EnumMap<>(SettingsTab.class);
	private int cachedTotalHeight;
	private boolean lastRowsScrollable;
	private Language cachedUiLang;
	private String cachedSearchLabel = "";
	private SettingsTab placeholderTab;
	private String cachedChangedOnly = "";
	private String cachedResetHint = "";
	private String cachedGateRestart = "";
	private String cachedGateShader = "";
	private String cachedMatchCountText = "0";
	private int cachedMatchTotal = -1;
	private List<ToolbarButton> cachedToolbarButtons;
	private int cachedToolbarFrameW = -1;
	private boolean cachedToolbarShadersDirty;
	private boolean cachedToolbarSearching;
	private boolean cachedToolbarDirty;
	private int cachedToolbarUndoCount;
	private int toolbarStatusX;
	private int toolbarStatusW;
	private boolean toolbarStatusClickable;
	private String toolbarStatusFilter = MODIFIED_QUERY;
	private SettingRow cachedTipRow;
	private int cachedTipWrapW = -1;
	private Component cachedTipDesc;
	private List<FormattedCharSequence> cachedTipBody = List.of();
	/** Per-tab eased hover highlight, parallel to {@link SettingsTab#values()}. */
	private final double[] tabHoverAnim = new double[TABS.length];
	/** Per-toolbar-button eased hover highlight, parallel to {@link ToolbarSlot#values()}. */
	private final double[] toolbarHover = new double[ToolbarSlot.values().length];
	/** Eased Y of the gliding sidebar selection indicator, in unscrolled rail coordinates. */
	private double tabIndicatorY;
	private boolean indicatorSnapped;
	private SettingsTab indicatorTab;
	private int lastMouseX;
	private int lastMouseY;
	private boolean keyboardNavActive;

	// layout, recomputed in init()
	private int frameX;
	private int frameY;
	private int frameW;
	private int panelRight;
	private int frameH;
	private int searchY;
	private int titleY;
	private boolean expanded;
	private int toolbarY;
	private int railW;
	private int listRight;
	private final OptionHelp optionHelp = new OptionHelp();
	private final RailLabel[] railLabels = new RailLabel[TABS.length];
	private record RailLabel(Integer count, String badge, int badgeWidth, String title) {}
	private String displayLabel;
	private int displayHz;
	private int groupH;
	private int tabH;
	private int rowsX;
	private int rowsW;
	private int contentTop;
	private int contentBottom;

	public EphemeraSettingsScreen(Screen parent) {
		super(Minecraft.getInstance(), VideoFont.create(Minecraft.getInstance().font), Component.translatable("ephemera.settings.title"));
		this.parent = parent;
		RestartGate.capture(cfg);
		if (appliedShaders == null) {
			appliedShaders = ShaderSettings.from(cfg);
		}
		this.vanilla = new VanillaVideoOptions(minecraft);
		this.openingState = new UndoState(openingConfig, vanilla.values());
		this.gpuWarnings = minecraft.getGpuWarnlistManager();
		gpuWarnings.resetWarnings();
		if (vanilla.options.improvedTransparency().get()) {
			gpuWarnings.dismissWarning();
		}
		// The Window Mode pill compares against the mode the screen opened with, not the factory
		// default, so fullscreen players are not permanently "modified".
		FullscreenModeBinding.captureOpeningMode(minecraft);
		this.rows = visibleRows(tabRowsFor(tab));
		this.lastCommittedState = captureState();
		refreshCachedGates();
	}

	private List<SettingRow> tabRowsFor(SettingsTab t) {
		List<SettingRow> cached = tabRows.get(t);
		if (cached == null) {
			cached = t.rows(cfg, vanilla);
			tabRows.put(t, cached);
			tabChanges.put(t, new SettingsTab.Changes(cached, openingState));
		}
		return cached;
	}

	private Integer tabBadge(SettingsTab t) {
		SettingsTab.Changes changes = tabChanges.get(t);
		return changes == null ? null : changes.badge();
	}

	private void ensureUiStrings() {
		Language lang = Language.getInstance();
		if (cachedUiLang != lang) {
			cachedUiLang = lang;
			placeholderTab = null;
			cachedChangedOnly = CHANGED_ONLY.getString();
			cachedResetHint = UiTheme.tr("ephemera.ui.resetHint", "Shift+Right-Click or Del to reset").getString();
			cachedGateRestart = UiTheme.tr("ephemera.ui.gate.restart", "Restart required").getString();
			cachedGateShader = UiTheme.tr("ephemera.ui.gate.shader", "Shader reload").getString();
		}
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

	@Override
	protected void init() {
		VideoFont.refresh(font);
		endPreview();
		java.util.Arrays.fill(railLabels, null);
		displayLabel = null;
		placeholderTab = null;
		VideoPalette.refresh();
		int labelW = 0;
		for (SettingsTab t : TABS) {
			labelW = Math.max(labelW, font.width(t.titleComponent()));
		}
		for (SettingsTab.Group group : GROUPS) {
			labelW = Math.max(labelW, font.width(group.titleComponent()) + 16);
		}
		VideoLayout layout = VideoLayout.measure(width, Math.max(RAIL_MIN_W, labelW + 27));
		expanded = layout.width() >= 400 && height >= 316;
		titleY = expanded ? 12 : 8;
		searchY = titleY + (expanded ? 26 : 0);
		frameY = searchY + TOP_ROW_H + (expanded ? 2 : 5);
		toolbarY = height - titleY - TOOLBAR_H;
		frameH = toolbarY - titleY - frameY;
		contentTop = frameY;
		contentBottom = frameY + frameH;
		frameW = layout.width();
		frameX = layout.inset();
		panelRight = layout.panelWidth();
		railW = layout.railWidth();
		// Short windows drop the version line from group headers first, then shrink the tabs, and
		// finally let the rail scroll on its own (GUI scale 4 on 1080p).
		groupH = GROUP_H;
		tabH = TAB_H;
		if (railHeight() > frameH) {
			groupH = COMPACT_H;
		}
		if (railHeight() > frameH) {
			tabH = Math.clamp((frameH - GROUPS.length * groupH - GROUP_GAP) / TABS.length, COMPACT_H, TAB_H);
		}
		rowsX = frameX + railW + VideoLayout.GAP;
		listRight = rowsX + layout.listWidth();
		layoutRows();

		EditBox box = new EditBox(font, frameX + 6 + SEARCH_ICON + SEARCH_ICON_GAP, searchY + 6, searchBoxW(),
			font.lineHeight, searchBox, SEARCH_LABEL);
		boolean focused = searchBox != null && searchBox.isFocused();
		box.setBordered(false);
		box.setMaxLength(64);
		box.setTextShadow(false);
		box.setTextColor(colors.text);
		box.setResponder(this::onSearch);
		box.setSuggestion(filterSuggestion(box.getValue()));
		searchBox = addRenderableWidget(box);
		if (focused) {
			setFocused(searchBox);
		}

		if (!watching) {
			watching = true;
			VisualsDiagnostics.acquire();
		}
		if (returningFromIris) {
			returningFromIris = false;
			VisualsRuntime.refreshShaderPack();
			tabRows.clear();
			tabChanges.clear();
			rebuildRows();
		}
		if (vanillaBeforeVisit != null) {
			// Back from vanilla Video Settings, which saved its changes itself.
			vanilla.adoptChangesSince(vanillaBeforeVisit);
			vanillaBeforeVisit = null;
			undoStack.clear();
			lastCommittedState = captureState();
		}
		recomputeDirty();
		refreshCachedGates();
		refreshChangeBadges();
		cachedToolbarButtons = null;
		cachedTipRow = null;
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
		// Snap the selection indicator on every init (first open, resize, or GUI-scale change).
		SettingsTab activeTab = indicatorTab != null ? indicatorTab : tab;
		tabIndicatorY = navY(activeTab);
		indicatorSnapped = true;
		indicatorTab = activeTab;
	}

	private int railHeight() {
		int groups = GROUPS.length;
		return groups * groupH + (groups - 1) * GROUP_GAP + TABS.length * tabH;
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
		int fullW = listRight - rowsX;
		int narrowW = fullW - SCROLLBAR_W - 4;
		int viewH = contentBottom - contentTop;
		int initialW = lastRowsScrollable ? narrowW : fullW;
		rowsW = initialW;
		int total = measureRows(rowsW);
		boolean needsScroll = total > viewH;
		if (needsScroll != lastRowsScrollable) {
			rowsW = needsScroll ? narrowW : fullW;
			total = measureRows(rowsW);
			needsScroll = total > viewH;
			// Handle rare wrap-induced height crossover cleanly without double-looping.
			if (needsScroll && rowsW != narrowW) {
				rowsW = narrowW;
				total = measureRows(rowsW);
			}
		}
		lastRowsScrollable = needsScroll;
		cachedTotalHeight = total;
	}

	private int measureRows(int width) {
		int total = 0;
		for (int i = 0, n = rows.size(); i < n; i++) {
			SettingRow row = rows.get(i);
			row.measure(this, width);
			total += row.height();
		}
		return total;
	}

	private int searchW() {
		return expanded ? railW : frameW - chipWidth() - BUTTON_GAP;
	}

	private int chipWidth() {
		return Math.min(frameW / 3, 104);
	}

	private int chipLeft() {
		return frameX + frameW - chipWidth() - (expanded ? buttonWidth(DONE) + BUTTON_GAP : 0);
	}

	/**
	 * Edit box width: the search field minus the icon and its gap, both 6 px text pads, the 6 px
	 * gap before the clear button, the clear button, and the match count.
	 */
	private int searchBoxW() {
		int w = searchW() - (SEARCH_ICON + SEARCH_ICON_GAP + 6) - 6 - CLEAR_SIZE - 4;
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
		if (total != cachedMatchTotal) {
			cachedMatchTotal = total;
			cachedMatchCountText = Integer.toString(total);
		}
		return cachedMatchCountText;
	}

	@Override
	public void removed() {
		VideoFont.release(font);
		endPreview();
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
		boolean shouldReload = VisualsRuntime.needsShaderRestore() || shouldReloadOnClose(
			appliedShaders, ShaderSettings.from(cfg), meshShadersActive(),
			VisualsRuntime.externalShadersActive(), VisualsRuntime.heldWorldLightBlocker() != null);
		minecraft.gui.setScreen(parent);
		if (shouldReload) {
			reloadShaders();
		}
	}

	// --- actions ---

	@Override public void resetDistances() {
		reviewReset(true);
	}

	private void onResetPage() {
		reviewReset(false);
	}

	private void reviewReset(boolean distances) {
		var review = new ArrayList<SettingRow>();
		var edits = new ArrayList<SettingRow.OptionRow<?>>();
		int skipped = 0;
		for (SettingRow row : tabRowsFor(distances ? SettingsTab.CULLING : tab)) {
			if (row instanceof SettingRow.OptionRow<?> option && option.binding.modified()) {
				if (distances && (!option.binding.id().startsWith("drawDistance") || option.binding.id().equals("drawDistanceLimits"))) continue;
				if (!option.enabled()) { skipped++; continue; }
				edits.add(option);
				review.add(new SettingRow.Note(Component.literal(option.titleText() + " · " + option.defaultText().getString())));
				if ("stutterRecorder".equals(option.binding.id()) && VisualsDiagnostics.pinned()) {
					review.add(new SettingRow.Note(Component.translatable("ephemera.note.clear")));
				}
			}
		}
		review.addFirst(new SettingRow.Note(Component.translatable("ephemera.note.reset", distances ? Component.translatable("ephemera.section.drawDistances") : tab.titleComponent(), edits.size(), skipped)));
		if (!edits.isEmpty()) review.add(new SettingRow.Action("confirmReset", h -> {
			back();
			bulkEdit(() -> edits.forEach(o -> o.resetReviewed(this)));
		}));
		details(review);
	}

	@Override
	public void bulkEdit(Runnable edit) {
		UndoState before = captureState();
		bulk = true;
		try {
			edit.run();
		} finally {
			bulk = false;
		}
		if (!sameState(before, cfg, vanilla)) {
			pushUndo(before);
		}
		lastCommittedState = captureState();
		afterBulkChange();
	}

	private boolean pageCanReset() {
		if (!detailStack.isEmpty()) return false;
		for (SettingRow row : tabRowsFor(tab)) {
			if (row instanceof SettingRow.OptionRow<?> option && option.enabled() && option.binding.modified()) {
				return true;
			}
		}
		return false;
	}

	private boolean undoable() {
		return !undoStack.isEmpty() || dirty;
	}

	private boolean redoable() {
		return !redoStack.isEmpty();
	}

	/** Steps back one edit (Ctrl+Z / Undo button); pushes current state to Redo so nothing is lost. */
	private void onUndo() {
		while (!detailStack.isEmpty()) back();
		UndoState current = captureState();
		UndoState prev = undoStack.pollLast();
		if (prev != null) {
			copyInto(cfg, prev.cfg());
			vanilla.restore(prev.vanilla());
		} else {
			copyInto(cfg, openingConfig);
			vanilla.revert();
		}
		if (!sameState(current, cfg, vanilla)) {
			if (redoStack.size() >= MAX_UNDO_STEPS) {
				redoStack.pollFirst();
			}
			redoStack.addLast(current);
		}
		lastCommittedState = captureState();
		afterBulkChange();
	}

	/** Steps forward one undone edit (Ctrl+Shift+Z / Ctrl+Y). */
	private void onRedo() {
		while (!detailStack.isEmpty()) back();
		UndoState next = redoStack.pollLast();
		if (next == null) {
			return;
		}
		UndoState current = captureState();
		copyInto(cfg, next.cfg());
		vanilla.restore(next.vanilla());
		if (!sameState(current, cfg, vanilla)) {
			if (undoStack.size() >= MAX_UNDO_STEPS) {
				undoStack.pollFirst();
			}
			undoStack.addLast(current);
		}
		lastCommittedState = captureState();
		afterBulkChange();
	}

	private UndoState captureState() {
		return new UndoState(copyOf(cfg), vanilla.values());
	}

	private void pushUndo(UndoState state) {
		redoStack.clear();
		if (undoStack.size() >= MAX_UNDO_STEPS) {
			undoStack.pollFirst();
		}
		undoStack.addLast(state);
	}

	private static boolean sameState(UndoState a, EphemeraConfig currentCfg, VanillaVideoOptions currentVanilla) {
		return sameConfig(a.cfg(), currentCfg) && Objects.equals(a.vanilla(), currentVanilla.values());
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
		refreshCachedGates();
		refreshChangeBadges();
		cachedToolbarButtons = null;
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

		/**
		 * Whether closing the settings screen should trigger a shader reload to apply pending visual
		 * edits. Skips when an external shader pack owns shaders, and ignores Held World Light
		 * activation when a competing mod blocks it from running.
		 */
		static boolean shouldReloadOnClose(ShaderSettings applied, ShaderSettings current,
										   boolean meshShadersActive, boolean externalShadersActive,
										   boolean heldWorldLightBlocked) {
			if (externalShadersActive) {
				return false;
			}
			ShaderSettings effective = heldWorldLightBlocked
				? new ShaderSettings(current.smoothFog, current.dithering, current.ditherStrength,
					current.atmosphericHorizon, applied.heldWorldLight)
				: current;
			return needsReload(applied, effective, meshShadersActive);
		}
	}

	static boolean shouldReloadOnClose(ShaderSettings applied, ShaderSettings current,
									   boolean meshShadersActive, boolean externalShadersActive,
									   boolean heldWorldLightBlocked) {
		return ShaderSettings.shouldReloadOnClose(applied, current, meshShadersActive, externalShadersActive, heldWorldLightBlocked);
	}

	private boolean meshShadersActive() {
		try {
			return RenderPlatform.isVulkanMeshShaderActive();
		} catch (RuntimeException | LinkageError e) {
			return false;
		}
	}

	/** Recomputes restart-gate, shader-gate, and mesh-shader caches outside the per-frame render loop. */
	private void refreshCachedGates() {
		String override = SettingsTab.terrainFilterOverride(vanilla);
		terrainFilterNotice = override != null && cfg.visualCrispMipmaps && cfg.visualAnisotropicLevel > 1
			? Component.translatable(override + ".notice").getString() : null;
		cachedMeshShadersActive = meshShadersActive();
		cachedCurrentShaders = ShaderSettings.from(cfg);
		shadersDirty = VisualsRuntime.needsShaderRestore() || ShaderSettings.needsReload(appliedShaders, cachedCurrentShaders, cachedMeshShadersActive);
		pendingRestartFields.clear();
		boolean hudBlocked = isHudCacheBlockedByMod();
		String hudStandDown = MixinHealth.stoodDown().get("GuiRendererRetainedFrameMixin");
		for (String field : RestartGate.changedSinceStartup(cfg)) {
			if (!"guiHudFrameCache".equals(field) || !hudBlocked) {
				pendingRestartFields.add(field);
			}
		}
		if (cfg.guiHudFrameCache && "config".equals(hudStandDown) && !hudBlocked) {
			pendingRestartFields.add("guiHudFrameCache");
		}
		if (videoRestartRequired()) pendingRestartFields.add("options.graphicsApi");
		restartRequiredCached = !pendingRestartFields.isEmpty();
	}

	/** A preset or a search result can change options on other tabs. */
	private void refreshChangeBadges() {
		refreshFilter = filterForQuery(query) != null || EDITED_QUERY.equalsIgnoreCase(query);
		// Pages are built on first visit to open quickly, but one changed from elsewhere needs its count now.
		if (tabChanges.size() < TABS.length && !sameState(openingState, cfg, vanilla)) {
			for (SettingsTab t : TABS) tabRowsFor(t);
		}
		for (SettingsTab.Changes changes : tabChanges.values()) {
			changes.refresh();
		}
	}

	private boolean shaderReloadPending() {
		return VisualsRuntime.needsShaderRestore() || ShaderSettings.needsReload(appliedShaders, ShaderSettings.from(cfg), meshShadersActive());
	}

	@Override
	public void reloadShaders() {
		ShaderSettings requested = ShaderSettings.from(cfg);
		minecraft.reloadResourcePacks().thenRunAsync(() -> {
			VisualsRuntime.shaderReloadComplete();
			appliedShaders = requested;
			refreshCachedGates();
			cachedToolbarButtons = null;
		}, minecraft);
	}

	@Override
	public void copyDiagnosticsReport() {
		minecraft.keyboardHandler.setClipboard(SettingsTab.buildDiagnosticsReport(cfg));
	}

	@Override
	public boolean shadersDirty() {
		return shadersDirty;
	}

	@Override
	public boolean restartPending(String fieldId) {
		return pendingRestartFields.contains(fieldId);
	}

	@Override
	public boolean shaderPending(String fieldId) {
		return shadersDirty && ShaderSettings.fieldNeedsReload(appliedShaders, cachedCurrentShaders, cachedMeshShadersActive, fieldId);
	}

	@Override
	public double frameDtSeconds() {
		return frameDt;
	}

	@Override
	public int targetFpsCap() {
		return VisualsDiagnostics.targetFps(minecraft);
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
		if (lastAppliedMailbox != cfg.backendVulkanMailboxUncapped || lastAppliedTearFree != cfg.backendVulkanTearFreeUncapped) {
			boolean rebuild = (lastAppliedMailbox != cfg.backendVulkanMailboxUncapped && VulkanModernCapabilities.canSwitchMailbox())
				|| (lastAppliedTearFree != cfg.backendVulkanTearFreeUncapped && VulkanModernCapabilities.canSwitchTearFree());
			lastAppliedTearFree = cfg.backendVulkanTearFreeUncapped;
			lastAppliedMailbox = cfg.backendVulkanMailboxUncapped;
			if (rebuild) {
				RenderPlatform.invalidateSurfaceConfiguration(minecraft);
			}
		}
	}

	private boolean returningFromIris;

	void openShaderPacks() {
		Object screen = com.ephemera.visuals.IrisCompatService.INSTANCE.shaderMenu(this);
		if (screen instanceof Screen picker) {
			returningFromIris = true;
			minecraft.gui.setScreen(picker);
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
		if (next == tab && !searching && detailStack.isEmpty()) {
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
		searchBox.setSuggestion(filterSuggestion(value));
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
		refreshFilter = false;
		railFocus = null;
		detailStack.clear();
		focusedRow = null;
		focusedToolbar = null;
		keyboardNavActive = false;
		jumpedTab = null;
		matches.clear();
		SettingsTab.FilterKind filter = filterForQuery(query);
		if (EDITED_QUERY.equalsIgnoreCase(query)) {
			rows = new ArrayList<>();
			for (SettingsTab t : TABS) {
				int n = 0;
				for (SettingRow row : tabRowsFor(t)) {
					if (row instanceof SettingRow.OptionRow<?> o && !o.binding.equalsValue(o.binding.valueIn(openingState))) {
						if (n++ == 0) rows.add(new SettingRow.Header(t.titleComponent()));
						rows.add(row);
					}
				}
				if (n > 0) matches.put(t, n);
			}
		} else if (filter != null) {
			rows = SettingsTab.searchFiltered(filter, this::tabRowsFor, matches, this::restartPending, this::shaderPending);
		} else {
			rows = searching() ? SettingsTab.search(query, this::tabRowsFor, matches) : visibleRows(tabRowsFor(tab));
		}
		scrollPos = 0;
		targetScroll = 0;
		if (dragStartState != null) {
			UndoState before = dragStartState;
			dragStartState = null;
			if (!sameState(before, cfg, vanilla)) {
				pushUndo(before);
				lastCommittedState = captureState();
			}
		}
		if (dragged != null) dragged.dragCancelled();
		dragged = null;
		tooltipRow = null;
		cachedTipRow = null;
		cachedToolbarButtons = null;
		layoutRows();
		clampScroll();
	}

	private void clearSearch() {
		searchBox.setValue("");
		setFocused(null);
	}

	private void toggleModified() {
		searchBox.setValue(MODIFIED_QUERY.equalsIgnoreCase(query) ? "" : MODIFIED_QUERY);
		setFocused(null);
		click();
	}

	private void click() {
		minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
	}

	@Override
	public Font font() {
		return font;
	}

	@Override
	public int displayHz() {
		return displayHz;
	}

	@Override
	public void changed(Binding<?> binding) {
		SettingsTab.resolveShortcutReset(cfg, binding.id());
		if (bulk) {
			bulkVanilla |= binding.isVanilla();
			return;
		}
		if (dragStartState == null && lastCommittedState != null && !sameState(lastCommittedState, cfg, vanilla)) {
			pushUndo(lastCommittedState);
			lastCommittedState = captureState();
		}
		recomputeDirty();
		refreshChangeBadges();
		cachedToolbarButtons = null;
		if (binding.isVanilla()) {
			refreshCachedGates();
			showGpuWarningIfNeeded();
			return;
		}
		String field = binding.id();
		VisualsRuntime.invalidate();
		if (GUI_FEATURE_FIELDS.contains(field)) {
			GuiFeatures.init();
		}
		refreshCachedGates();
		if (DISPLAY_RUNTIME_FIELDS.contains(field) || field.equals("backendVulkanMailboxUncapped")
				|| field.equals("backendVulkanTearFreeUncapped")) {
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

	/**
	 * Picks the row whose description tooltip should show: keyboard navigation takes precedence while
	 * the pointer stays still so a stationary cursor never steals the tooltip from the focused row.
	 */
	static <T> T selectDescribedRow(T hovered, T focused, boolean keyboardActive) {
		if (keyboardActive && focused != null) {
			return focused;
		}
		return hovered != null ? hovered : focused;
	}

	private TerrainFilterPreview availableTerrainPreview() {
		if (tab == SettingsTab.QUALITY && !searching() && minecraft.level != null
				&& !shadersDirty && !vanilla.needsTextureReload()
				&& (Object) minecraft.levelRenderer instanceof TerrainFilterPreview.Access access) {
			TerrainFilterPreview preview = access.ephemera$terrainFilterPreview();
			if (preview.available()) return preview;
		}
		return null;
	}

	private void beginPreview(int input) {
		previewInput = input;
		terrainPreview = availableTerrainPreview();
		if (terrainPreview != null) {
			currentFilterLabel = filterLabel("ephemera.ui.enhancedTerrain", terrainPreview.enhancedLevel());
			comparisonFilterLabel = filterLabel("ephemera.ui.minecraftTerrain", terrainPreview.minecraftLevel());
		}
	}

	private String filterLabel(String key, int level) {
		Component filter = level <= 1 ? Component.translatable("ephemera.filter.standard")
			: Component.translatable("ephemera.filter.anisotropic", level);
		return UiTheme.fit(font, Component.translatable(key, filter).getString(), width - 24);
	}

	private void endPreview() {
		if (terrainPreview != null) {
			terrainPreview.compare(false);
			terrainPreview = null;
		}
		previewInput = NO_PREVIEW;
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
		if (!minecraft.isWindowActive() || minecraft.level == null) endPreview();
		if (previewInput != NO_PREVIEW) return;
		if (minecraft.level == null) extractPanorama(g, partialTick);
		extractBlurredBackground(g);
		g.fill(0, 0, width, height, colors.backdrop);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
		if (VideoPalette.refresh()) {
			searchBox.setTextColor(colors.text);
		}
		if (refreshFilter && detailStack.isEmpty() && dragged == null && dragStartState == null) {
			int y = scroll();
			var selected = focusedRow;
			rebuildRows();
			jumpTo(y);
			if (selected != null && rows.contains(selected)) {
				focusedRow = selected;
				keyboardNavActive = true;
			}
		}
		if (previewInput != NO_PREVIEW) {
			String label = null;
			if (shadersDirty || vanilla.needsTextureReload()) {
				label = UiTheme.fit(font, Component.translatable("ephemera.ui.previewPending").getString(), width - 20);
			} else if (terrainPreview != null && terrainPreview.available()) {
				label = terrainPreview.comparing() ? comparisonFilterLabel : currentFilterLabel;
			}
			if (label != null) {
				int x = (width - font.width(label)) / 2;
				VideoSurface.draw(g, x - 5, 5, width - 2 * x + 10, font.lineHeight + 8, 5, colors.raised, colors.border);
				g.text(font, label, x, 9, colors.text, false);
			}
			return;
		}
		if (lastFrameNs != 0 && (mouseX != lastMouseX || mouseY != lastMouseY)) {
			keyboardNavActive = false;
		}
		lastMouseX = mouseX;
		lastMouseY = mouseY;
		long now = System.nanoTime();
		double dt = lastFrameNs == 0 ? 1.0 : Math.min(0.25, (now - lastFrameNs) / 1.0e9);
		lastFrameNs = now;
		if (reducedMotion) dt = 1.0;
		frameDt = dt;
		scrollPos = scrollDragging ? targetScroll : UiTheme.approach(scrollPos, targetScroll, dt);
		railScrollPos = UiTheme.approach(railScrollPos, railTargetScroll, dt);

		int split = rowsX - VideoLayout.GAP / 2;
		g.fill(0, 0, panelRight, height, colors.window);
		g.fill(0, expanded ? 0 : frameY, split, toolbarY - titleY / 2, UiTheme.withAlpha(colors.sunken, .28));
		g.fill(split, expanded ? 0 : frameY, split + 1, toolbarY - titleY / 2, colors.divider);
		g.fill(0, toolbarY - titleY / 2, panelRight, toolbarY - titleY / 2 + 1, colors.divider);
		SettingRow hovered = rowAt(mouseX, mouseY);
		// Once the pointer takes over another row, Delete and arrows must target the row
		// described by the tooltip, never a stale keyboard selection elsewhere in the list.
		if (!keyboardNavActive && hovered != null && hovered != focusedRow) focusedRow = null;
		SettingRow described = selectDescribedRow(hovered, focusedRow, keyboardNavActive);
		// The row description box outranks the rail and toolbar mini-tooltips so they never stack.
		boolean rowTipPending = dragged == null && !scrollDragging && described != null && described.hasTooltip();
		renderTopRow(g, mouseX, mouseY, rowTipPending);
		renderRail(g, mouseX, mouseY, rowTipPending);
		renderRows(g, mouseX, mouseY);
		renderToolbar(g, mouseX, mouseY, rowTipPending);
		super.extractRenderState(g, mouseX, mouseY, partialTick);
		renderRowTooltip(g, dragged != null || scrollDragging ? null : described);
		if (railTipShown != null) {
			renderMiniTip(g, mouseX, mouseY, railTipShown.subtitleComponent(), railTip.alpha);
		} else if (healthTipShown) {
			Component healthText = Component.literal(VisualsDiagnostics.backendName() + "\n").append(Component.translatable("ephemera.status.mixins",
				MixinHealth.confirmedApplied().size(), MixinHealth.stoodDown().size(), MixinHealth.failed().size()));
			renderMiniTip(g, mouseX, mouseY, healthText, healthTip.alpha);
		}

	}

	private void heading(GuiGraphicsExtractor g, Component text, int x, int y, int room) {
		Component title = VideoFont.heading(font, text);
		g.text(font, Language.getInstance().getVisualOrder(font.substrByWidth(title, room)), x, y + 5, colors.text, false);
	}

	private void renderTopRow(GuiGraphicsExtractor g, int mouseX, int mouseY, boolean rowTipPending) {
		ensureUiStrings();
		int sw = searchW();
		if (expanded) {
			UiTheme.drawLogo(g, frameX + 4, titleY + 2, 16, colors.marker, colors.panel);
			heading(g, VIDEO_TITLE, frameX + 26, titleY, railW - 28);
			heading(g, searching() ? RESULTS_TITLE : tab.titleComponent(),
				rowsX, titleY, chipLeft() - rowsX - 6);
			String subtitle = (searching() ? RESULTS_HELP : tab.subtitleComponent()).getString();
			g.text(font, UiTheme.fit(font, subtitle, frameX + frameW - rowsX), rowsX, titleY + 26, colors.secondary, false);
			g.fill(rowsX, titleY + 41, frameX + frameW, titleY + 42, colors.fieldBorder);
		}
		int boxW = searchBoxW();
		if (searchBox.getWidth() != boxW) {
			searchBox.setWidth(boxW);
		}
		boolean focused = searchBox.isFocused();
		boolean hover = inside(mouseX, mouseY, frameX, searchY, sw, TOP_ROW_H);
		VideoSurface.draw(g, frameX, searchY, sw, TOP_ROW_H, 10, colors.sunken,
			focused ? colors.ink : hover ? colors.scroll : colors.fieldBorder);
		VideoFont.centered(g, font, RailIcons.SEARCH, frameX + 3, searchY, 14, TOP_ROW_H,
			focused ? colors.text : colors.secondary);
		if (!focused && searchBox.getValue().isEmpty()) {
			if (placeholderTab != tab) {
				placeholderTab = tab;
				cachedSearchLabel = expanded ? SEARCH_LABEL.getString() : tab.titleComponent().getString() + " · " + SEARCH_LABEL.getString();
			}
			g.text(font, UiTheme.fit(font, cachedSearchLabel, boxW), searchBox.getX(),
				UiTheme.centerY(font, searchY, TOP_ROW_H), colors.muted, false);
			// Unfocused and empty: a faint shortcut hint inside the right edge of the field.
			int hintW = font.width(SEARCH_HINT);
			int hintX = frameX + sw - 6 - hintW;
			if (hintX > frameX + 6 + SEARCH_ICON + SEARCH_ICON_GAP + font.width(cachedSearchLabel) + 6) {
				g.text(font, SEARCH_HINT, hintX, UiTheme.centerY(font, searchY, TOP_ROW_H), colors.muted, false);
			}
		}
		if (searching()) {
			int cx = clearX();
			int cy = searchY + (TOP_ROW_H - CLEAR_SIZE) / 2;
			boolean over = inside(mouseX, mouseY, cx, cy, CLEAR_SIZE, CLEAR_SIZE);
			g.text(font, "x", cx + (CLEAR_SIZE - font.width("x")) / 2, UiTheme.centerY(font, cy, CLEAR_SIZE),
				over ? colors.text : colors.secondary, false);
			String count = matchCount();
			g.text(font, count, cx - 4 - font.width(count), UiTheme.centerY(font, searchY, TOP_ROW_H),
				matches.isEmpty() ? colors.muted : colors.secondary, false);
		}

		int hz = EphemeraPacerRuntime.detectedRefreshRate(minecraft);
		if (displayLabel == null || displayHz != hz) {
			displayHz = hz;
			String api = RenderPlatform.deviceBackendName();
			displayLabel = hz > 0 && api != null ? api + " · " + hz + " Hz" : VisualsDiagnostics.backendName();
		}
		int chipW = chipWidth();
		int chipX = chipLeft();
		boolean chipHover = inside(mouseX, mouseY, chipX, titleY, chipW, TOP_ROW_H);
		VideoSurface.draw(g, chipX, titleY, chipW, TOP_ROW_H, 10, chipHover ? colors.hover : colors.card, colors.divider);
		String backend = font.width(displayLabel) <= chipW - 16 ? displayLabel
			: UiTheme.fit(font, VisualsDiagnostics.backendName(), chipW - 16);
		int nameW = font.width(backend);
		int dot = 4;
		int startX = chipX + (chipW - nameW - dot - 4) / 2;
		// Live health dot: red while a mixin failed, amber under external shader packs, else green.
		int dotColor = MixinHealth.hasAnyFailure() ? UiTheme.BAD
			: VisualsRuntime.externalShadersActive() ? UiTheme.WARN : UiTheme.GOOD;
		int dotY = titleY + (TOP_ROW_H - dot) / 2;
		VideoSurface.draw(g, startX, dotY, dot, dot, 2, dotColor, 0);
		g.text(font, backend, startX + dot + 4, UiTheme.centerY(font, titleY, TOP_ROW_H), colors.text, false);
		healthTipShown = healthTip.update(rowTipPending || !chipHover ? null : "health", System.nanoTime(), frameDt);
	}

	private int clearX() {
		return frameX + searchW() - CLEAR_SIZE - 4;
	}

	private void renderRail(GuiGraphicsExtractor g, int mouseX, int mouseY, boolean rowTipPending) {
		int railScroll = (int) Math.round(railScrollPos);
		g.enableScissor(frameX, contentTop, frameX + railW, contentBottom);
		boolean overRail = mouseY >= contentTop && mouseY < contentBottom;
		SettingsTab.Group group = null;
		SettingsTab railTipTab = null;
		for (SettingsTab t : TABS) {
			if (t.group != group) {
				group = t.group;
				renderGroupHeader(g, group, groupY(group) - railScroll);
			}
			int y = navY(t) - railScroll;
			boolean visible = y + tabH > contentTop && y < contentBottom;
			boolean hover = visible && overRail && inside(mouseX, mouseY, frameX, y, railW, tabH);
			double anim = tabHoverAnim[t.ordinal()];
			tabHoverAnim[t.ordinal()] = UiTheme.approach(anim, hover ? 1.0 : 0.0, frameDt, 0.005);
			if (!visible) {
				continue;
			}
			boolean selected = searching() ? t == jumpedTab : t == tab;
			if (selected || anim > 0 || railFocus == t) {
				VideoSurface.draw(g, frameX, y + 1, railW, tabH - 2, 8,
					selected ? colors.selection : UiTheme.withAlpha(colors.card, anim),
					railFocus == t ? colors.ink : selected ? colors.selectionBorder : 0);
			}
			Integer found = searching() ? matches.get(t) : tabBadge(t);
			RailLabel cached = railLabels[t.ordinal()];
			if (cached == null || !Objects.equals(cached.count(), found)) {
				String badge = found == null ? "" : Integer.toString(found);
				int badgeWidth = font.width(badge);
				int room = railW - 30 - (found == null ? 0 : badgeWidth + 10);
				Component full = t.titleComponent();
				String title = (font.width(full) <= room ? full : t.shortComponent()).getString();
				railLabels[t.ordinal()] = cached = new RailLabel(found, badge, badgeWidth, UiTheme.fit(font, title, room));
			}
			int base = searching() && found == null ? colors.muted : colors.secondary;
			int color = selected ? colors.ink : UiTheme.lerpColor(base, colors.ink, anim);
			int ty = UiTheme.centerY(font, y, tabH);
			VideoFont.centered(g, font, RailIcons.tab(t), frameX + 6, y, 14, tabH, color);
			g.text(font, cached.title(), frameX + 24, ty, color, false);
			if (found != null) {
				int badgeW = Math.max(12, cached.badgeWidth() + 6);
				int badgeX = frameX + railW - 6 - badgeW;
				int badgeY = y + (tabH - 12) / 2;
				VideoSurface.draw(g, badgeX, badgeY, badgeW, 12, 6, colors.sunken, 0);
				VideoFont.centered(g, font, cached.badge(), badgeX, badgeY, badgeW, 12, searching() ? colors.ink : colors.secondary);
			}
			if (hover) {
				railTipTab = t;
			}
		}
		if (showModifiedButton()) {
			int y = contentBottom - TOP_ROW_H;
			boolean hover = inside(mouseX, mouseY, frameX, y, railW, TOP_ROW_H);
			boolean active = MODIFIED_QUERY.equalsIgnoreCase(query);
			VideoSurface.draw(g, frameX, y, railW, TOP_ROW_H, 10, active ? colors.selection : hover ? colors.hover : colors.card,
				active || hover ? colors.marker : colors.divider);
			int ty = UiTheme.centerY(font, y, TOP_ROW_H);
			VideoFont.centered(g, font, RailIcons.FILTER, frameX + 6, y, 14, TOP_ROW_H, colors.ink);
			g.text(font, UiTheme.fit(font, cachedChangedOnly, railW - (active ? 41 : 30)), frameX + 24, ty, colors.text, false);
			if (active) g.text(font, "x", frameX + railW - 13, ty, colors.text, false);
		}
		// The selection indicator glides along the rail's left edge to the selected tab's unscrolled
		// position; a search jump snaps instead of sliding across the whole rail.
		SettingsTab selected = searching() ? jumpedTab : tab;
		if (selected != null) {
			double targetY = navY(selected);
			if (selected != indicatorTab || !indicatorSnapped) {
				indicatorTab = selected;
				indicatorSnapped = true;
				if (searching()) {
					tabIndicatorY = targetY;
				}
			}
			tabIndicatorY = UiTheme.approach(tabIndicatorY, targetY, frameDt);
			int iy = (int) Math.round(tabIndicatorY) - railScroll;
			if (iy + tabH > contentTop && iy < contentBottom) {
				VideoSurface.draw(g, frameX + 3, iy + (tabH - 10) / 2, 2, 10, 1, colors.ink, 0);
			}
		}
		// Clipped rails fade out at the cut edge with a small arrow pointing at the hidden tabs.
		int mid = frameX + railW / 2;
		if (railScroll > 0) {
			g.fillGradient(frameX, contentTop, frameX + railW, contentTop + RAIL_FADE_H, colors.window, colors.window & 0xffffff);
			for (int i = 0; i < 3; i++) {
				g.fill(mid - i, contentTop + 1 + i, mid + i + 1, contentTop + 2 + i, colors.secondary);
			}
		}
		if (railScroll < maxRailScroll()) {
			g.fillGradient(frameX, contentBottom - RAIL_FADE_H, frameX + railW, contentBottom, colors.window & 0xffffff, colors.window);
			for (int i = 0; i < 3; i++) {
				g.fill(mid - i, contentBottom - 2 - i, mid + i + 1, contentBottom - 1 - i, colors.secondary);
			}
		}
		g.disableScissor();
		// Only advance the fade here; the tooltip itself draws after every panel, so overhanging
		// into the option rows never gets painted over.
		SettingsTab tipTarget = rowTipPending ? null : railTipTab;
		railTipShown = railTip.update(tipTarget, System.nanoTime(), frameDt) ? tipTarget : null;
	}

	private boolean showModifiedButton() {
		return frameH >= railHeight() + GROUP_GAP + TOP_ROW_H
			&& (!searching() || MODIFIED_QUERY.equalsIgnoreCase(query));
	}

	private void renderGroupHeader(GuiGraphicsExtractor g, SettingsTab.Group group, int y) {
		int textX = frameX + 8;
		if (group == SettingsTab.Group.EPHEMERA && !expanded) {
			int logo = groupH - 8;
			UiTheme.drawLogo(g, frameX + 4, y + 4, logo, colors.marker, colors.panel);
			textX = frameX + 8 + logo;
		}
		Component name = group.titleComponent();
		String version = group == SettingsTab.Group.EPHEMERA ? VERSION_TAG : MC_VERSION;
		int room = frameX + railW - textX - 4;
		if (!version.isEmpty() && font.width(name) + 8 + font.width(version) <= room) {
			int ty = UiTheme.centerY(font, y, groupH);
			g.text(font, name, textX, ty, colors.text, false);
			g.text(font, version, frameX + railW - 6 - font.width(version), ty, colors.secondary, false);
		} else if (groupH >= GROUP_H && !version.isEmpty()) {
			g.text(font, UiTheme.fit(font, name.getString(), room), textX, y + 2, colors.text, false);
			g.text(font, UiTheme.fit(font, version, room), textX, y + 12, colors.secondary, false);
		} else {
			g.text(font, UiTheme.fit(font, name.getString(), room), textX, UiTheme.centerY(font, y, groupH), colors.text, false);
		}
	}

	/** Unscrolled top of {@code group}'s header; subtract the drawn rail scroll to place. */
	private int groupY(SettingsTab.Group group) {
		int y = frameY;
		for (SettingsTab.Group other : GROUPS) {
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
		for (SettingsTab other : TABS) {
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
		for (SettingsTab t : TABS) {
			if (t.group == group) {
				n++;
			}
		}
		return n;
	}

	/** Group boundaries share the measured row heights used by scrolling and hit testing. */
	private void renderGroups(GuiGraphicsExtractor g) {
		int y = contentTop - scroll();
		for (int i = 0; i < rows.size() && y < contentBottom;) {
			int top = y + (rows.get(i) instanceof SettingRow.Header ? SettingRow.Header.GAP : 0);
			do {
				y += rows.get(i++).height();
			} while (i < rows.size() && !(rows.get(i) instanceof SettingRow.Header));
			if (y > contentTop) VideoSurface.draw(g, rowsX, top, rowsW, y - top, 7, colors.card, colors.divider);
		}
	}

	private void renderRows(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		if (rows.isEmpty()) {
			renderEmptyState(g, mouseX, mouseY);
			return;
		}
		g.enableScissor(rowsX, contentTop, listRight, contentBottom);
		renderGroups(g);
		int y = contentTop - scroll();
		for (SettingRow row : rows) {
			int h = row.height();
			if (y + h > contentTop && y < contentBottom) {
				// No hover highlight while the scrollbar is being dragged: the rows are moving
				// under a still cursor, so a highlight would flicker across them.
				boolean hovered = dragged == row || dragged == null && !scrollDragging && !keyboardNavActive
					&& isHover(mouseX, mouseY, y, h);
				row.render(this, g, rowsX, y, rowsW, mouseX, mouseY, hovered);
				if (row == focusedRow) {
					VideoSurface.draw(g, rowsX, y, rowsW, h, 7, 0, colors.ink);
				}
			}
			y += h;
		}
		g.disableScissor();

		// Fade the cut edges of the scrolled option list, mirroring the sidebar rail's fades.
		if (scroll() > 0) {
			g.fillGradient(rowsX, contentTop, rowsX + rowsW, contentTop + RAIL_FADE_H, colors.window, colors.window & 0xffffff);
		}
		if (scroll() < maxScroll()) {
			g.fillGradient(rowsX, contentBottom - RAIL_FADE_H, rowsX + rowsW, contentBottom, colors.window & 0xffffff, colors.window);
		}
		if (scrollable()) {
			int barX = scrollbarX();
			int view = contentBottom - contentTop;
			int thumb = thumbHeight();
			int thumbY = thumbY();
			boolean over = scrollDragging || inside(mouseX, mouseY, barX, thumbY, SCROLLBAR_W, thumb);
			UiTheme.box(g, barX + 3, contentTop, 2, view, colors.divider);
			VideoSurface.draw(g, barX + 3, thumbY, 2, thumb, 1, over ? colors.text : colors.scroll, 0);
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

	static String emptyResultsKey(String q) {
		SettingsTab.FilterKind filter = filterForQuery(q);
		if (filter == null) {
			return "ephemera.ui.noResults";
		}
		return switch (filter) {
			case MODIFIED -> "ephemera.ui.noModified";
			case RESTART -> "ephemera.ui.noRestart";
			case SHADERS -> "ephemera.ui.noShaders";
		};
	}

	static List<String> emptyStateChips(String q) {
		List<String> chips = new ArrayList<>(FILTER_TOKENS.size());
		for (String token : FILTER_TOKENS) {
			if (q == null || !token.equalsIgnoreCase(q)) {
				chips.add(token);
			}
		}
		return chips;
	}

	/** Inline suggestion suffix when typing a {@code :} filter prefix (e.g. {@code ":r"} -> {@code "estart"}). */
	static String filterSuggestion(String input) {
		if (input == null || input.isEmpty() || input.charAt(0) != ':') {
			return null;
		}
		String lower = input.toLowerCase(java.util.Locale.ROOT);
		for (String token : FILTER_TOKENS) {
			if (token.startsWith(lower) && token.length() > lower.length()) {
				return token.substring(lower.length());
			}
		}
		return null;
	}

	private record ChipRect(String token, Rect rect) {}

	/** Number of leading chips whose combined width fits inside {@code maxWidth} without clipping. */
	static int fitChipCount(int[] widths, int gap, int maxWidth) {
		int total = 0;
		int fit = 0;
		for (int i = 0; i < widths.length; i++) {
			int next = total + (i > 0 ? gap : 0) + widths[i];
			if (next > maxWidth) {
				break;
			}
			total = next;
			fit++;
		}
		return fit;
	}

	private List<ChipRect> emptyChipRects(Rect card) {
		List<String> chips = emptyStateChips(query);
		int count = chips.size();
		if (count == 0) {
			return List.of();
		}
		int[] widths = new int[count];
		for (int i = 0; i < count; i++) {
			widths[i] = font.width(chips.get(i)) + 10;
		}
		int visible = fitChipCount(widths, CHIP_GAP, card.w() - 12);
		if (visible == 0) {
			return List.of();
		}
		int totalW = 0;
		for (int i = 0; i < visible; i++) {
			totalW += widths[i] + (i > 0 ? CHIP_GAP : 0);
		}
		int cx = card.x() + (card.w() - totalW) / 2;
		int cy = card.y() + 25;
		List<ChipRect> out = new ArrayList<>(visible);
		for (int i = 0; i < visible; i++) {
			out.add(new ChipRect(chips.get(i), new Rect(cx, cy, widths[i], CHIP_H)));
			cx += widths[i] + CHIP_GAP;
		}
		return out;
	}

	/** No search results: a card with filter-aware copy, clickable filter chips, and a Clear Search button. */
	private void renderEmptyState(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		if (!searching()) {
			return;
		}
		Rect card = emptyCard();
		VideoSurface.draw(g, card.x(), card.y(), card.w(), card.h(), 7, colors.card, colors.divider);
		String msgKey = emptyResultsKey(query);
		Component msg = "ephemera.ui.noResults".equals(msgKey)
			? Component.translatable(msgKey, query)
			: Component.translatable(msgKey);
		String text = UiTheme.fit(font, msg.getString(), card.w() - 12);
		g.text(font, text, card.x() + (card.w() - font.width(text)) / 2, card.y() + 8, colors.secondary, false);
		for (ChipRect chip : emptyChipRects(card)) {
			Rect r = chip.rect();
			boolean overChip = r.contains(mouseX, mouseY);
			VideoSurface.draw(g, r.x(), r.y(), r.w(), r.h(), 7, overChip ? colors.hover : colors.sunken,
				overChip ? colors.marker : colors.border);
			g.text(font, chip.token(), r.x() + (r.w() - font.width(chip.token())) / 2,
				UiTheme.centerY(font, r.y(), r.h()), overChip ? colors.text : colors.secondary, false);
		}
		Rect b = emptyClearButton();
		boolean over = b.contains(mouseX, mouseY);
		VideoSurface.draw(g, b.x(), b.y(), b.w(), b.h(), 9, over ? colors.actionHover : colors.action, 0);
		Component label = UiTheme.tr("ephemera.ui.clearSearch", "Clear Search");
		g.text(font, label, b.x() + (b.w() - font.width(label)) / 2, UiTheme.centerY(font, b.y(), b.h()), colors.onAction, false);
	}

	/**
	 * Reese's option tooltip: after a short hover, the description and default sit in a box as wide
	 * as the row, directly under it, or above it when that has more room, always on screen, fading
	 * in over ~120 ms instead of popping. A modified option that still waits on a restart or
	 * shader reload carries an amber status tag so its toolbar warning is traceable.
	 */
	private void renderRowTooltip(GuiGraphicsExtractor g, SettingRow hovered) {
		long now = System.nanoTime();
		if (hovered != tooltipRow) {
			tooltipRow = hovered;
			tooltipSince = now;
			tooltipAlpha = 0.0;
			return;
		}
		boolean due = hovered != null && hovered.hasTooltip() && now - tooltipSince >= TOOLTIP_DELAY_NS;
		tooltipAlpha = UiTheme.approach(tooltipAlpha, due ? 1.0 : 0.0, frameDt, 0.02);
		if (!due || tooltipAlpha <= 0.0) {
			return;
		}
		int wrapW = Math.max(60, rowsW - 16);
		Component description = hovered.description();
		Component defaults = hovered.defaultText();
		String requiresNote = hovered instanceof SettingRow.OptionRow<?> option ? option.requiresNote() : null;
		String hint = hovered instanceof SettingRow.OptionRow<?> option && option.enabled() && option.binding.modified()
			? cachedResetHint : null;
		String gateTag = gateTag(hovered);
		List<FormattedCharSequence> body;
		if (description == null) {
			body = List.of();
		} else if (hovered == cachedTipRow && wrapW == cachedTipWrapW && Objects.equals(description, cachedTipDesc)) {
			body = cachedTipBody;
		} else {
			body = font.split(description, wrapW);
			cachedTipRow = hovered;
			cachedTipWrapW = wrapW;
			cachedTipDesc = description;
			cachedTipBody = body;
		}
		String footer = defaults == null ? null : defaults.getString();
		if (footer != null && hint != null && font.width(footer + "  ·  " + hint) <= wrapW) {
			footer = footer + "  ·  " + hint;
			hint = null;
		}
		int lines = body.size() + (requiresNote != null ? 1 : 0) + (footer != null ? 1 : 0) + (hint != null ? 1 : 0) + (gateTag != null ? 1 : 0);
		int top = rowTop(hovered);
		int room = Math.max(contentBottom - top - hovered.height(), top - contentTop);
		var terrain = availableTerrainPreview();
		var preview = optionHelp.preview(hovered, displayHz, terrain);
		int boxH = lines * TOOLTIP_LINE_H + 10;
		if (rowsW < 166 || boxH + preview.height + 6 > room) preview = OptionHelp.Preview.NONE;
		if (preview != OptionHelp.Preview.NONE) boxH += preview.height + 6;
		else if (lines == 0) return;
		int y = UiTheme.popupY(top, top + hovered.height(), boxH, contentTop, contentBottom, height);
		g.nextStratum();
		VideoSurface.draw(g, rowsX, y, rowsW, boxH, 5, UiTheme.withAlpha(colors.panel, tooltipAlpha),
			UiTheme.withAlpha(colors.border, tooltipAlpha));
		int ty = y + 6;
		if (preview != OptionHelp.Preview.NONE) {
			if (tooltipAlpha >= .85) optionHelp.draw(preview, g, font, rowsX + 8, ty, wrapW, hovered,
				keyboardNavActive ? -1 : lastMouseX, displayHz, terrain);
			ty += preview.height + 6;
		}
		for (FormattedCharSequence line : body) {
			g.text(font, line, rowsX + 8, ty, UiTheme.withAlpha(colors.text, tooltipAlpha), false);
			ty += TOOLTIP_LINE_H;
		}
		if (requiresNote != null) {
			g.text(font, UiTheme.fit(font, requiresNote, wrapW), rowsX + 8, ty, UiTheme.withAlpha(colors.secondary, tooltipAlpha), false);
			ty += TOOLTIP_LINE_H;
		}
		if (footer != null) {
			g.text(font, UiTheme.fit(font, footer, wrapW), rowsX + 8, ty, UiTheme.withAlpha(colors.secondary, tooltipAlpha), false);
			ty += TOOLTIP_LINE_H;
		}
		if (hint != null) {
			g.text(font, UiTheme.fit(font, hint, wrapW), rowsX + 8, ty, UiTheme.withAlpha(colors.muted, tooltipAlpha), false);
			ty += TOOLTIP_LINE_H;
		}
		if (gateTag != null) {
			g.text(font, UiTheme.fit(font, gateTag, wrapW), rowsX + 8, ty, UiTheme.withAlpha(UiTheme.WARN, tooltipAlpha), false);
		}
	}

	/** "Restart required" / "Shader reload" for a modified option still waiting on its gate. */
	private String gateTag(SettingRow row) {
		if (!(row instanceof SettingRow.OptionRow<?> option)) return null;
		if (terrainFilterNotice != null && ("visualCrispMipmaps".equals(option.binding.id())
				|| "visualAnisotropicLevel".equals(option.binding.id()))) return terrainFilterNotice;
		if (!option.gatePending(this)) {
			return null;
		}
		return option.gate() == SettingRow.OptionRow.Gate.RESTART ? cachedGateRestart : cachedGateShader;
	}

	/**
	 * The flat dark Ephemera mini-tooltip that replaces vanilla's instant purple-bordered tooltip
	 * for chrome elements (rail tab subtitles, truncated toolbar status): a {@link UiTheme#TOOLTIP_BACK}
	 * panel with a {@link UiTheme#TOOLTIP_BORDER} outline near the cursor, fading in with the same
	 * easing as the row description box.
	 */
	private void renderMiniTip(GuiGraphicsExtractor g, int mouseX, int mouseY, Component text, double alpha) {
		if (text == null || alpha <= 0.0) {
			return;
		}
		List<FormattedCharSequence> lines = font.split(text, Math.min(width - 16, 260));
		int textW = 0;
		for (FormattedCharSequence line : lines) {
			textW = Math.max(textW, font.width(line));
		}
		int boxW = textW + 8;
		int boxH = lines.size() * TOOLTIP_LINE_H + 3;
		long pos = UiTheme.miniTooltipPos(mouseX, mouseY, boxW, boxH, width, height);
		int x = (int) (pos >> 32);
		int y = (int) pos;
		g.nextStratum();
		VideoSurface.draw(g, x, y, boxW, boxH, 5, UiTheme.withAlpha(colors.panel, alpha),
			UiTheme.withAlpha(colors.border, alpha));
		int ty = y + 3;
		for (FormattedCharSequence line : lines) {
			g.text(font, line, x + 4, ty, UiTheme.withAlpha(colors.text, alpha), false);
			ty += TOOLTIP_LINE_H;
		}
	}

	/** Hover-delay and fade state for one mini-tooltip anchor (a rail tab, or the toolbar status). */
	private static final class MiniTip {
		private static final long DELAY_NS = 85_000_000L;
		private static final double EPSILON = 0.02;

		private Object anchor;
		private long since;
		private double alpha;

		/** Advances the fade toward {@code current}; true once the tooltip may draw this frame. */
		boolean update(Object current, long nowNs, double dtSeconds) {
			if (current != anchor) {
				anchor = current;
				since = nowNs;
				alpha = 0.0;
				return false;
			}
			boolean due = current != null && nowNs - since >= DELAY_NS;
			alpha = UiTheme.approach(alpha, due ? 1.0 : 0.0, dtSeconds, EPSILON);
			return due && alpha > 0.0;
		}
	}

	// --- toolbar ---

	/** Stable per-button identity for the hover animation, keyed independently of the current label. */
	private enum ToolbarSlot { MORE, VANILLA, PREVIEW, RELOAD, RESET, REDO, UNDO, DONE }

	private record ToolbarButton(int x, int w, Component label, ToolbarSlot slot, boolean primary, boolean warn, boolean enabled, Runnable action) {}

	/**
	 * Done in the expanded header or compact footer, Undo and Reset Page on the right,
	 * and the vanilla-screen link on the left, shortened to "Vanilla" when space is tight.
	 */
	private List<ToolbarButton> toolbarButtons() {
		boolean search = searching();
		int undoCount = undoStack.size();
		if (cachedToolbarButtons != null
			&& frameW == cachedToolbarFrameW
			&& shadersDirty == cachedToolbarShadersDirty
			&& search == cachedToolbarSearching
			&& dirty == cachedToolbarDirty
			&& undoCount == cachedToolbarUndoCount) {
			return cachedToolbarButtons;
		}
		boolean pageMod = !search && pageCanReset();
		Component done = DONE;
		Component undo = undoCount > 1
			? Component.translatable("ephemera.ui.undoCount", undoCount)
			: Component.translatable("ephemera.ui.undo");
		Component reset = Component.translatable("ephemera.ui.resetPage");
		int right = frameX + frameW;
		List<ToolbarButton> buttons = new ArrayList<>(6);
		int doneW = buttonWidth(done);
		buttons.add(new ToolbarButton(right - doneW, doneW, done, ToolbarSlot.DONE, true, false, true, this::onClose));
		if (!expanded) right -= doneW + BUTTON_GAP;
		int undoW = buttonWidth(undo);
		buttons.add(new ToolbarButton(right - undoW, undoW, undo, ToolbarSlot.UNDO, false, false, undoable(), this::onUndo));
		right -= undoW + BUTTON_GAP;
		Component more = Component.translatable("ephemera.ui.more");
		int moreW = buttonWidth(more);
		buttons.add(new ToolbarButton(frameX, moreW, more, ToolbarSlot.MORE, false, false, true, this::showTools));
		int left = frameX + moreW + BUTTON_GAP;
		int resetW = buttonWidth(reset);
		if (redoable()) {
			Component redo = Component.translatable("ephemera.action.redo");
			int redoW = buttonWidth(redo);
			if (right - left >= resetW + redoW + BUTTON_GAP + 20) {
				buttons.add(new ToolbarButton(right - redoW, redoW, redo, ToolbarSlot.REDO, false, false, true, this::onRedo));
				right -= redoW + BUTTON_GAP;
			}
		}
		buttons.add(new ToolbarButton(right - resetW, resetW, reset, ToolbarSlot.RESET, false, false, pageMod, this::onResetPage));
		right -= resetW + BUTTON_GAP;
		if (shadersDirty) {
			Component reload = UiTheme.tr("ephemera.ui.reloadShort", "Reload");
			int reloadW = Math.min(font.width(reload) + 16, Math.max(0, right - left));
			// The stale-shader Reload button always stays visible: it is placed before the vanilla
			// link, which shortens to "Vanilla" and then yields its space entirely rather than
			// pushing the reload warning off the toolbar on narrow or GUI-scale-4 windows.
			if (reloadW >= 24) {
				buttons.add(new ToolbarButton(right - reloadW, reloadW, reload, ToolbarSlot.RELOAD, false, true, true, this::reloadShaders));
				right -= reloadW + BUTTON_GAP;
			}
		}
		Component vanillaLink = Component.translatable("ephemera.ui.vanillaScreen");
		int linkW = buttonWidth(vanillaLink);
		if (statusKind() != null) right -= 56;
		if (left + linkW > right) {
			vanillaLink = UiTheme.tr("ephemera.ui.vanillaShort", "Vanilla");
			linkW = font.width(vanillaLink) + 12;
		}
		if (left + linkW <= right) {
			buttons.add(new ToolbarButton(left, linkW, vanillaLink, ToolbarSlot.VANILLA, false, false, true, this::openVanilla));
			if (minecraft.level != null) {
				Component preview = Component.translatable("ephemera.ui.worldPreview");
				int x = left + linkW + BUTTON_GAP;
				int w = buttonWidth(preview);
				// Keep the save/reload status visible on small windows. F1 always works in a world.
				if (x + w + 88 <= right) {
					buttons.add(new ToolbarButton(x, w, preview, ToolbarSlot.PREVIEW, false, false, true,
						() -> beginPreview(PREVIEW_MOUSE)));
				}
			}
		}
		cachedToolbarButtons = buttons;
		cachedToolbarFrameW = frameW;
		cachedToolbarShadersDirty = shadersDirty;
		cachedToolbarSearching = search;
		cachedToolbarDirty = dirty;
		cachedToolbarUndoCount = undoCount;
		return buttons;
	}

	private int buttonWidth(Component label) {
		return Math.max(BUTTON_MIN_W, font.width(label) + 16);
	}

	/** Resolves the keyboard-focused toolbar button with zero allocation, snapping to nearest enabled neighbor if disabled. */
	private ToolbarButton resolveFocusedToolbar() {
		if (focusedToolbar == null) {
			return null;
		}
		ToolbarButton nearest = null;
		int bestDist = Integer.MAX_VALUE;
		int target = focusedToolbar.ordinal();
		for (ToolbarButton b : toolbarButtons()) {
			if (!b.enabled()) {
				continue;
			}
			if (b.slot() == focusedToolbar) {
				return b;
			}
			int dist = Math.abs(b.slot().ordinal() - target);
			if (dist < bestDist) {
				bestDist = dist;
				nearest = b;
			}
		}
		focusedToolbar = nearest != null ? nearest.slot() : null;
		return nearest;
	}

	/** Steps toolbar focus left ({@code dir < 0}) or right ({@code dir > 0}) in visual slot order without allocating. */
	private ToolbarSlot stepToolbarFocus(ToolbarSlot current, int dir) {
		int curOrd = current.ordinal();
		ToolbarSlot best = current;
		int bestOrd = dir > 0 ? Integer.MAX_VALUE : Integer.MIN_VALUE;
		for (ToolbarButton b : toolbarButtons()) {
			if (!b.enabled()) {
				continue;
			}
			int ord = b.slot().ordinal();
			if (dir > 0 && ord > curOrd && ord < bestOrd) {
				bestOrd = ord;
				best = b.slot();
			} else if (dir < 0 && ord < curOrd && ord > bestOrd) {
				bestOrd = ord;
				best = b.slot();
			}
		}
		return best;
	}

	/** Picks the primary entry button when stepping Down into the toolbar (Done if enabled, else rightmost enabled). */
	private ToolbarSlot defaultToolbarFocus() {
		ToolbarSlot fallback = null;
		int maxOrd = -1;
		for (ToolbarButton b : toolbarButtons()) {
			if (!b.enabled()) {
				continue;
			}
			if (b.slot() == ToolbarSlot.MORE) {
				return ToolbarSlot.MORE;
			}
			int ord = b.slot().ordinal();
			if (ord > maxOrd) {
				maxOrd = ord;
				fallback = b.slot();
			}
		}
		return fallback;
	}

	static SettingsTab.FilterKind filterForQuery(String q) {
		if (q == null || q.isEmpty()) {
			return null;
		}
		if (MODIFIED_QUERY.equalsIgnoreCase(q)) {
			return SettingsTab.FilterKind.MODIFIED;
		}
		if (RESTART_QUERY.equalsIgnoreCase(q)) {
			return SettingsTab.FilterKind.RESTART;
		}
		if (SHADERS_QUERY.equalsIgnoreCase(q)) {
			return SettingsTab.FilterKind.SHADERS;
		}
		return null;
	}

	static String filterForStatus(StatusKind kind, boolean hasEphemeraRestartPending) {
		if (kind == StatusKind.RESTART) {
			return hasEphemeraRestartPending ? RESTART_QUERY : MODIFIED_QUERY;
		}
		if (kind == StatusKind.SHADER) {
			return SHADERS_QUERY;
		}
		return MODIFIED_QUERY;
	}

	private int buttonY(ToolbarButton b) {
		return expanded && b.slot() == ToolbarSlot.DONE ? titleY : toolbarY;
	}

	/** Resolve the next history step from the actual changed bindings, including bulk edits. */
	private Component historyHint(boolean redo) {
		UndoState target = redo ? redoStack.peekLast() : undoStack.peekLast();
		if (target == null) target = openingState;
		Component first = null;
		int count = 0;
		for (SettingsTab page : TABS) {
			for (SettingRow row : tabRowsFor(page)) {
				if (row instanceof SettingRow.OptionRow<?> option && !option.binding.equalsValue(option.binding.valueIn(target))) {
					if (first == null) first = option.title();
					count++;
				}
			}
		}
		Component action = Component.translatable(redo ? "ephemera.action.redo" : "ephemera.ui.undo");
		if (first == null) return action;
		return Component.translatable(count == 1 ? "ephemera.ui.history" : "ephemera.ui.historyMany", action, first, count - 1);
	}

	private ToolbarButton lastHintButton;
	private Component buttonHint;

	private void renderToolbar(GuiGraphicsExtractor g, int mouseX, int mouseY, boolean rowTipPending) {
		int leftEnd = frameX;
		int rightStart = frameX + frameW;
		ToolbarButton focusedBtn = resolveFocusedToolbar();
		ToolbarButton hintButton = focusedBtn;
		for (ToolbarButton b : toolbarButtons()) {
			if (inside(mouseX, mouseY, b.x(), buttonY(b), b.w(), TOOLBAR_H)) hintButton = b;
			boolean hover = b.enabled() && inside(mouseX, mouseY, b.x(), buttonY(b), b.w(), TOOLBAR_H);
			boolean focused = focusedBtn != null && b.slot() == focusedBtn.slot();
			int slot = b.slot().ordinal();
			toolbarHover[slot] = UiTheme.approach(toolbarHover[slot], (hover || focused) ? 1.0 : 0.0, frameDt, 0.005);
			double anim = toolbarHover[slot];
			int fill = !b.enabled() ? colors.card
				: b.primary() ? UiTheme.lerpColor(colors.action, colors.actionHover, anim)
				: UiTheme.lerpColor(colors.raised, colors.hover, anim);
			VideoSurface.draw(g, b.x(), buttonY(b), b.w(), TOOLBAR_H, 10, fill,
				focused ? colors.ink : b.warn() ? UiTheme.WARN : b.primary() ? 0 : colors.divider);
			int color = !b.enabled() ? colors.muted : b.primary() ? colors.onAction : b.warn() ? UiTheme.WARN : colors.text;
			VideoFont.centered(g, font, b.label(), b.x(), buttonY(b), b.w(), TOOLBAR_H, color);
			if (expanded && b.slot() == ToolbarSlot.DONE) continue;
			if (b.slot() == ToolbarSlot.MORE || b.slot() == ToolbarSlot.VANILLA || b.slot() == ToolbarSlot.PREVIEW) {
				leftEnd = b.x() + b.w();
			} else {
				rightStart = Math.min(rightStart, b.x());
			}
		}

		StatusKind kind = statusKind();
		Component status = status(kind);
		Object tipAnchor = null;
		Component tipText = status;
		toolbarStatusClickable = false;
		if (status != null) {
			int sx = leftEnd + 8;
			int room = rightStart - sx - 8;
			String full = status.getString();
			String text = full;
			if (font.width(full) > room) {
				text = kind.shortLabel.getString();
				if (font.width(text) > room) text = room >= font.width("!") ? "!" : "";
			}
			int textW = room > 0 ? Math.min(room, font.width(text)) : 0;
			String targetFilter = kind == StatusKind.UNSAVED ? EDITED_QUERY : filterForStatus(kind, !pendingRestartFields.isEmpty());
			boolean alreadyActive = targetFilter.equalsIgnoreCase(query);
			toolbarStatusX = sx;
			toolbarStatusW = textW;
			toolbarStatusFilter = targetFilter;
			toolbarStatusClickable = textW > 0 && !alreadyActive;
			boolean overStatus = textW > 0 && inside(mouseX, mouseY, sx, toolbarY, textW, TOOLBAR_H);
			int color = statusColor(kind);
			if (overStatus && toolbarStatusClickable && kind == StatusKind.UNSAVED) {
				color = colors.text;
			}
			int ty = UiTheme.centerY(font, toolbarY, TOOLBAR_H);
			g.text(font, text, sx, ty, color, false);
			if (overStatus && toolbarStatusClickable) {
				g.fill(sx, ty + font.lineHeight, sx + textW, ty + font.lineHeight + 1, color);
			}
			if (overStatus && (kind == StatusKind.RESTART || kind == StatusKind.SHADER || !text.equals(full))) {
				tipAnchor = kind;
				tipText = statusDetail(kind, status);
			}
		}
		if (hintButton != lastHintButton) {
			lastHintButton = hintButton;
			buttonHint = hintButton == null ? null : switch (hintButton.slot()) {
				case UNDO, REDO -> hintButton.enabled() ? historyHint(hintButton.slot() == ToolbarSlot.REDO) : null;
				case DONE -> Component.translatable("ephemera.ui.doneHint");
				case RESET -> searching() ? Component.translatable("ephemera.ui.resetSearch") : null;
				default -> null;
			};
			if (hintButton != null && hintButton == focusedBtn)
				minecraft.getNarrator().saySystemNow(buttonHint == null ? hintButton.label() : buttonHint);
		}
		if (tipAnchor == null && buttonHint != null) {
			tipAnchor = hintButton;
			tipText = buttonHint;
		}
		if (statusTip.update(rowTipPending ? null : tipAnchor, System.nanoTime(), frameDt)) {
			boolean keyboard = focusedBtn != null && tipAnchor == focusedBtn;
			renderMiniTip(g, keyboard ? focusedBtn.x() : mouseX, keyboard ? buttonY(focusedBtn) : mouseY, tipText, statusTip.alpha);
		}
	}

	/** Detailed toolbar tooltip listing which specific settings await a restart or shader reload. */
	private Component statusDetail(StatusKind kind, Component fallback) {
		if (kind == StatusKind.RESTART && !pendingRestartFields.isEmpty()) {
			List<String> names = new ArrayList<>(pendingRestartFields.size());
			for (String field : pendingRestartFields) {
				names.add(Component.translatable(field.startsWith("options.") ? field : "ephemera.option." + field).getString());
			}
			names.sort(String.CASE_INSENSITIVE_ORDER);
			return Component.translatable("ephemera.ui.restartList", String.join(", ", names));
		}
		if (kind == StatusKind.SHADER) {
			List<String> names = new ArrayList<>(5);
			for (String field : SettingRow.OptionRow.SHADER_FIELDS) {
				if (shaderPending(field)) {
					names.add(Component.translatable(field.startsWith("options.") ? field : "ephemera.option." + field).getString());
				}
			}
			if (!names.isEmpty()) {
				names.sort(String.CASE_INSENSITIVE_ORDER);
				return Component.translatable("ephemera.ui.shaderList", String.join(", ", names));
			}
		}
		return fallback;
	}

	/** Which live status the toolbar carries, or null when everything is applied and saved. */
	private enum StatusKind {
		RESTART("restartShort"), SHADER("reloadShort"), UNSAVED("unsavedShort");

		final Component shortLabel;

		StatusKind(String key) {
			shortLabel = Component.translatable("ephemera.ui." + key);
		}
	}

	private StatusKind statusKind() {
		if (restartRequired()) {
			return StatusKind.RESTART;
		}
		if (shadersDirty) {
			return StatusKind.SHADER;
		}
		return dirty ? StatusKind.UNSAVED : null;
	}

	private static final Component STATUS_RESTART = Component.translatable("options.restartRequired");
	private static final Component STATUS_SHADER = Component.translatable("ephemera.ui.shaderReload");
	private static final Component STATUS_UNSAVED = Component.translatable("ephemera.ui.unsaved");

	private Component status(StatusKind kind) {
		if (kind == StatusKind.RESTART) {
			return STATUS_RESTART;
		}
		if (kind == StatusKind.SHADER) {
			return STATUS_SHADER;
		}
		return kind == StatusKind.UNSAVED ? STATUS_UNSAVED : null;
	}

	private int statusColor(StatusKind kind) {
		return kind == StatusKind.RESTART || kind == StatusKind.SHADER ? UiTheme.WARN : colors.secondary;
	}

	private boolean restartRequired() {
		return restartRequiredCached;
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
			"engineFastChunkLookup", "engineFastLighting", "engineFastCollisions",
			"engineFastPalettedStorage", "engineFastWorldgenNoise", "engineFastBiomeLookup",
			"engineLightmapCaching", "engineDebugHudCache", "engineSoundListenerThrottle",
			"engineIdleShortCircuits", "guiHudRefreshPacing",
			"engineParallelChunkLoading", "engineSkipUnchangedChunkSaves",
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
		return cachedTotalHeight;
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
		return listRight - SCROLLBAR_W;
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
		railFocus = null;
		if (previewInput == PREVIEW_TOGGLE) { endPreview(); return true; }
		if (previewInput != NO_PREVIEW) return true;
		focusedRow = null;
		keyboardNavActive = false;
		return super.mouseClicked(event, doubleClick) || handleClick(event.x(), event.y(), event.button(), event.hasShiftDown());
	}

	private boolean handleClick(double mx, double my, int button, boolean shift) {
		focusedToolbar = null;
		if (inside(mx, my, frameX, searchY, searchW(), TOP_ROW_H)) {
			if (button == InputConstants.MOUSE_BUTTON_LEFT && searching() && mx >= clearX()) {
				clearSearch();
				click();
			} else {
				// The edit box only covers the text line; the padding around it focuses it too.
				setFocused(searchBox);
			}
			return true;
		}
		int chipW = chipWidth();
		int chipX = chipLeft();
		if (button == InputConstants.MOUSE_BUTTON_LEFT && inside(mx, my, chipX, titleY, chipW, TOP_ROW_H)) {
			setFocused(null);
			jump(SettingsTab.DIAGNOSTICS, "ephemera.section.health");
			return true;
		}
		if (getFocused() == searchBox) {
			setFocused(null);
		}
		if (inside(mx, my, frameX, contentTop, railW, contentBottom - contentTop)) {
			if (button == InputConstants.MOUSE_BUTTON_LEFT && showModifiedButton() && my >= contentBottom - TOP_ROW_H) {
				toggleModified();
				return true;
			}
			int railScroll = (int) Math.round(railScrollPos);
			for (SettingsTab t : TABS) {
				if (inside(mx, my, frameX, navY(t) - railScroll, railW, tabH)) {
					selectTab(t);
					return true;
				}
			}
			return false;
		}
		if (button == InputConstants.MOUSE_BUTTON_LEFT) {
			for (ToolbarButton b : toolbarButtons()) {
				if (b.enabled() && inside(mx, my, b.x(), buttonY(b), b.w(), TOOLBAR_H)) {
					click();
					b.action().run();
					return true;
				}
			}
			if (toolbarStatusClickable && inside(mx, my, toolbarStatusX, toolbarY, toolbarStatusW, TOOLBAR_H)) {
				searchBox.setValue(toolbarStatusFilter);
				setFocused(null);
				click();
				return true;
			}
			if (rows.isEmpty() && searching()) {
				for (ChipRect chip : emptyChipRects(emptyCard())) {
					if (chip.rect().contains(mx, my)) {
						searchBox.setValue(chip.token());
						setFocused(null);
						click();
						return true;
					}
				}
				if (emptyClearButton().contains(mx, my)) {
					clearSearch();
					click();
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
		if (row instanceof SettingRow.OptionRow<?> option && (button == InputConstants.MOUSE_BUTTON_MIDDLE || button == InputConstants.MOUSE_BUTTON_RIGHT && shift)) {
			if (option.reset(this)) {
				click();
			}
			return true;
		}
		if (row != null) {
			if (button == InputConstants.MOUSE_BUTTON_RIGHT && !shift && (!(row instanceof SettingRow.Choice<?> choice) || mx < choice.controlX(rowsX, rowsW))
					&& (row instanceof SettingRow.OptionRow<?> || row.hasTooltip())) {
				inspect(row);
				return true;
			}
			UndoState beforeClick = row instanceof SettingRow.Slider<?> ? captureState() : null;
			dragStartState = beforeClick;
			if (row.mouseClicked(this, rowsX, rowTop(row), rowsW, mx, my, button)) {
				if (row instanceof SettingRow.Slider<?>) dragged = row;
				if (row instanceof SettingRow.NumberEntry) focusedRow = row;
				click();
				return true;
			}
			dragStartState = null;
		}
		return false;
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		if (previewInput != NO_PREVIEW) return true;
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
		if (previewInput != NO_PREVIEW) {
			if (previewInput == PREVIEW_MOUSE && event.button() == InputConstants.MOUSE_BUTTON_LEFT) endPreview();
			return true;
		}
		scrollDragging = false;
		if (dragged != null) {
			SettingRow row = dragged;
			dragged = null;
			row.mouseReleased(this);
			if (dragStartState != null) {
				UndoState before = dragStartState;
				dragStartState = null;
				if (!sameState(before, cfg, vanilla)) {
					pushUndo(before);
					lastCommittedState = captureState();
					cachedToolbarButtons = null;
				}
			}
		} else {
			dragStartState = null;
		}
		return super.mouseReleased(event);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		if (previewInput != NO_PREVIEW) return true;
		keyboardNavActive = false;
		if (mouseY >= contentTop && mouseY < contentBottom) {
			if (mouseX >= frameX && mouseX < frameX + railW) {
				if (maxRailScroll() > 0) {
					railTargetScroll -= (int) Math.round(scrollY * tabH * 2);
					clampRailScroll();
				}
				return true;
			}
			if (mouseX >= rowsX && mouseX < listRight) {
				scrollTo(targetScroll - (int) Math.round(scrollY * SettingRow.HEIGHT * 2));
				return true;
			}
		}
		return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
	}

	@Override
	public boolean keyReleased(KeyEvent event) {
		if (previewInput == NO_PREVIEW) return super.keyReleased(event);
		if (previewInput == event.key()) endPreview();
		else if (event.key() == InputConstants.KEY_C && terrainPreview != null) terrainPreview.compare(false);
		return true;
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		int key = event.key();
		if (previewInput != NO_PREVIEW) {
			if (event.isEscape()) endPreview();
			else if (key == InputConstants.KEY_C && terrainPreview != null) terrainPreview.compare(true);
			return true;
		}
		if (key == InputConstants.KEY_F1 && minecraft.level != null && dragged == null && !scrollDragging) {
			beginPreview(key);
			return true;
		}
		boolean typing = getFocused() == searchBox;
		if (!typing && focusedRow instanceof SettingRow.NumberEntry entry && key == InputConstants.KEY_BACKSPACE) {
			entry.erase();
			return true;
		}
		if (event.isEscape() && !typing && !detailStack.isEmpty()) {
			back();
			return true;
		}
		if (key == InputConstants.KEY_F2 && !typing) {
			SettingRow target = focusedRow != null ? focusedRow : rowAt(lastMouseX, lastMouseY);
			if (target != null && (target instanceof SettingRow.OptionRow<?> || target.hasTooltip())) inspect(target);
			return true;
		}
		if (event.isEscape() && (typing || searching())) {
			focusedToolbar = null;
			clearSearch();
			return true;
		}
		if (key == InputConstants.KEY_F && event.hasControlDown()) {
			focusSearchBox();
			return true;
		}
		if (key == InputConstants.KEY_M && event.hasControlDown() && !typing && !event.hasAltDown()
				&& !event.hasShiftDown() && dragged == null && !scrollDragging) {
			toggleModified();
			return true;
		}
		if (key == InputConstants.KEY_Z && event.hasControlDown() && !typing) {
			if (event.hasShiftDown()) {
				if (redoable()) {
					onRedo();
					click();
				}
			} else if (undoable()) {
				onUndo();
				click();
			}
			return true;
		}
		if (key == InputConstants.KEY_Y && event.hasControlDown() && !typing) {
			if (redoable()) {
				onRedo();
				click();
			}
			return true;
		}
		if (event.hasControlDown() && (key == InputConstants.KEY_PAGEDOWN || key == InputConstants.KEY_PAGEUP)) {
			SettingsTab[] tabs = TABS;
			int step = key == InputConstants.KEY_PAGEUP ? tabs.length - 1 : 1;
			SettingsTab base = searching() && jumpedTab != null ? jumpedTab : tab;
			if (searching()) {
				for (int i = 1; i <= tabs.length; i++) {
					SettingsTab candidate = tabs[(base.ordinal() + step * i) % tabs.length];
					if (matches.containsKey(candidate)) {
						selectTab(candidate);
						break;
					}
				}
			} else {
				selectTab(tabs[(base.ordinal() + step) % tabs.length]);
			}
			return true;
		}
		if (typing) {
			String suggestion = filterSuggestion(searchBox.getValue());
			if (suggestion != null && key == InputConstants.KEY_RIGHT && searchBox.getCursorPosition() == searchBox.getValue().length()) {
				String completed = searchBox.getValue() + suggestion;
				searchBox.setValue(completed);
				searchBox.moveCursorToEnd(false);
				searchBox.setHighlightPos(completed.length());
				click();
				return true;
			}
		}
		if (railFocus != null) {
			if (key == InputConstants.KEY_UP || key == InputConstants.KEY_DOWN) {
				int step = key == InputConstants.KEY_UP ? -1 : 1;
				railFocus = TABS[Math.floorMod(railFocus.ordinal() + step, TABS.length)];
				revealTab(railFocus);
				minecraft.getNarrator().saySystemNow(railFocus.titleComponent());
				return true;
			}
			if (event.isSelection()) {
				SettingsTab next = railFocus;
				railFocus = null;
				selectTab(next);
				moveRowFocus(1);
				return true;
			}
			if (key == InputConstants.KEY_TAB) {
				railFocus = null;
				if (event.hasShiftDown()) focusSearchBox();
				else if (rows.isEmpty()) focusedToolbar = ToolbarSlot.MORE;
				else moveRowFocus(1);
				return true;
			}
		}
		if (key == InputConstants.KEY_TAB) {
			int step = event.hasShiftDown() ? -1 : 1;
			if (focusedToolbar != null) {
				if (step > 0) focusSearchBox();
				else { focusedToolbar = null; focusLastRow(); }
			} else if (typing && step > 0 || step < 0 && focusedRow != null && rows.stream()
					.takeWhile(r -> r != focusedRow).noneMatch(SettingRow::focusable)) {
				setFocused(null);
				focusedRow = null;
				railFocus = tab;
				revealTab(tab);
				minecraft.getNarrator().saySystemNow(tab.titleComponent());
			} else if (typing && step < 0 || rows.isEmpty()) {
				setFocused(null);
				focusedToolbar = ToolbarSlot.MORE;
			} else {
				if (typing) setFocused(null);
				moveRowFocus(step);
			}
			return true;
		}
		if (typing) {
			focusedRow = null;
			focusedToolbar = null;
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
		if (focusedToolbar != null && !typing) {
			ToolbarButton active = resolveFocusedToolbar();
			if (active != null) {
				if (key == InputConstants.KEY_UP) {
					focusedToolbar = null;
					focusLastRow();
					return true;
				}
				if (key == InputConstants.KEY_DOWN) {
					return true;
				}
				if (key == InputConstants.KEY_LEFT || key == InputConstants.KEY_RIGHT) {
					focusedToolbar = stepToolbarFocus(active.slot(), key == InputConstants.KEY_RIGHT ? 1 : -1);
					return true;
				}
				if (event.isSelection()) {
					click();
					if (active.slot() == ToolbarSlot.PREVIEW) beginPreview(key);
					else active.action().run();
					resolveFocusedToolbar();
					return true;
				}
			}
		}
		if (key == InputConstants.KEY_DOWN || key == InputConstants.KEY_UP) {
			moveRowFocus(key == InputConstants.KEY_DOWN ? 1 : -1);
			return true;
		}
		if (focusedRow != null && event.isSelection() && focusedRow.activate(this)) {
			speakRow(focusedRow);
			click();
			return true;
		}
		if (key == InputConstants.KEY_M && !typing && !event.hasControlDown() && !event.hasAltDown()
				&& !event.hasShiftDown() && dragged == null && focusedToolbar == null) {
			SettingRow row = focusedRow != null ? focusedRow : rowAt(lastMouseX, lastMouseY);
			if (FrameRateLimitBinding.matchDisplay(row, this)) {
				click();
				return true;
			}
		}
		if ((key == InputConstants.KEY_DELETE || key == InputConstants.KEY_BACKSPACE) && !typing) {
			// Backspace only resets a keyboard-focused row; Delete also resets the hovered row.
			SettingRow row = focusedRow != null ? focusedRow
				: (key == InputConstants.KEY_DELETE ? rowAt(lastMouseX, lastMouseY) : null);
			if (row instanceof SettingRow.OptionRow<?> option && option.reset(this)) {
				click();
				return true;
			}
		}
		if (key == InputConstants.KEY_LEFT || key == InputConstants.KEY_RIGHT) {
			SettingRow row = focusedRow != null ? focusedRow : rowAt(lastMouseX, lastMouseY);
			int dir = key == InputConstants.KEY_RIGHT ? 1 : -1;
			boolean moved = row != null && (event.hasControlDown()
				? row.jumpEndpoint(this, dir)
				: row.nudge(this, dir, event.hasShiftDown()));
			if (moved) {
				speakRow(row);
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

	private void focusSearchBox() {
		railFocus = null;
		focusedRow = null;
		focusedToolbar = null;
		keyboardNavActive = false;
		setFocused(searchBox);
		searchBox.moveCursorToEnd(false);
		searchBox.setHighlightPos(0);
	}

	@Override
	public boolean charTyped(CharacterEvent event) {
		if (previewInput != NO_PREVIEW) return true;
		if (getFocused() != searchBox && focusedRow instanceof SettingRow.NumberEntry entry && entry.type(event.codepoint())) return true;
		if (getFocused() != searchBox && event.codepoint() == '/') {
			focusSearchBox();
			return true;
		}
		return super.charTyped(event);
	}

	/**
	 * Moves keyboard focus to the next interactive row in {@code step}'s direction, starting from
	 * the focused row or else the first row in view, and scrolls it into view. In search results,
	 * stepping past either end returns focus to the search field; otherwise stepping past the last
	 * row focuses the bottom toolbar (starting on Done).
	 */
	private void moveRowFocus(int step) {
		railFocus = null;
		focusedToolbar = null;
		int start = focusedRow != null ? rows.indexOf(focusedRow) : -1;
		int index = start >= 0 ? start + step : firstVisibleRow(step);
		for (; index >= 0 && index < rows.size(); index += step) {
			SettingRow row = rows.get(index);
			if (row.focusable()) {
				setFocused(null);
				focusedRow = row;
				speakRow(row);
				keyboardNavActive = true;
				revealRow(index);
				return;
			}
		}
		if (step < 0) {
			focusedRow = null;
			keyboardNavActive = false;
			setFocused(searchBox);
		} else if (step > 0) {
			ToolbarSlot entry = defaultToolbarFocus();
			if (entry != null) {
				focusedRow = null;
				keyboardNavActive = false;
				focusedToolbar = entry;
			}
		}
	}

	private void focusLastRow() {
		for (int i = rows.size() - 1; i >= 0; i--) {
			SettingRow row = rows.get(i);
			if (row.focusable()) {
				setFocused(null);
				focusedRow = row;
				speakRow(row);
				keyboardNavActive = true;
				revealRow(i);
				return;
			}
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
		int headerHeight = index > 0 && rows.get(index - 1) instanceof SettingRow.Header header ? header.height() : 0;
		scrollTo(VideoLayout.revealOffset(targetScroll, view, rowOffset(index), rows.get(index).height(), headerHeight, RAIL_FADE_H));
	}

	// --- config copying ---

	private static final int CF_OBJ = 0, CF_BOOL = 1, CF_INT = 2, CF_FLOAT = 3, CF_DOUBLE = 4, CF_LONG = 5;

	private record ConfigField(VarHandle handle, int kind) {}

	private static final ConfigField[] CONFIG_FIELDS = resolveConfigFields();

	private static ConfigField[] resolveConfigFields() {
		MethodHandles.Lookup lookup = MethodHandles.lookup();
		List<ConfigField> out = new ArrayList<>();
		for (Field f : EphemeraConfig.class.getFields()) {
			int mod = f.getModifiers();
			if (Modifier.isStatic(mod) || Modifier.isFinal(mod)) continue;
			Class<?> t = f.getType();
			int kind = t == boolean.class ? CF_BOOL
				: t == int.class ? CF_INT
				: t == float.class ? CF_FLOAT
				: t == double.class ? CF_DOUBLE
				: t == long.class ? CF_LONG : CF_OBJ;
			try {
				out.add(new ConfigField(lookup.unreflectVarHandle(f), kind));
			} catch (IllegalAccessException e) {
				throw new IllegalStateException(e);
			}
		}
		return out.toArray(new ConfigField[0]);
	}

	private static EphemeraConfig copyOf(EphemeraConfig source) {
		EphemeraConfig copy = new EphemeraConfig();
		copyInto(copy, source);
		return copy;
	}

	private static void copyInto(EphemeraConfig target, EphemeraConfig source) {
		for (ConfigField cf : CONFIG_FIELDS) {
			VarHandle vh = cf.handle;
			switch (cf.kind) {
				case CF_BOOL -> vh.set(target, (boolean) vh.get(source));
				case CF_INT -> vh.set(target, (int) vh.get(source));
				case CF_FLOAT -> vh.set(target, (float) vh.get(source));
				case CF_DOUBLE -> vh.set(target, (double) vh.get(source));
				case CF_LONG -> vh.set(target, (long) vh.get(source));
				default -> vh.set(target, vh.get(source));
			}
		}
	}

	private static boolean sameConfig(EphemeraConfig a, EphemeraConfig b) {
		for (ConfigField cf : CONFIG_FIELDS) {
			VarHandle vh = cf.handle;
			boolean same = switch (cf.kind) {
				case CF_BOOL -> (boolean) vh.get(a) == (boolean) vh.get(b);
				case CF_INT -> (int) vh.get(a) == (int) vh.get(b);
				case CF_FLOAT -> Float.compare((float) vh.get(a), (float) vh.get(b)) == 0;
				case CF_DOUBLE -> Double.compare((double) vh.get(a), (double) vh.get(b)) == 0;
				case CF_LONG -> (long) vh.get(a) == (long) vh.get(b);
				default -> Objects.deepEquals(vh.get(a), vh.get(b));
			};
			if (!same) {
				return false;
			}
		}
		return true;
	}
}
