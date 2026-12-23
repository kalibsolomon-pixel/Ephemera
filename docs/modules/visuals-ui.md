# Visuals + Settings UI module

Owns: `core/.../core/visuals`, `src/client/.../visuals`, `src/client/.../ui`,
`src/client/.../mixin/client/{visuals,ui}`, `assets/ephemera/lang/en_us.json`.

Target: Minecraft 26.2 (unobfuscated), Fabric Loader 0.20.1, OpenGL and native Vulkan.
Every feature is gated on `EphemeraCommon.config().visual*` / `diagnostics*` **and** stands down while an
external shader pack (Iris / Oculus) is active.

## Integrator checklist (files this module does not edit)

1. **`ephemera.client.mixins.json`** — add these to `"client"` (package is `com.ephemera.mixin.client`):

   ```json
   "client": [
     "ui.GuiFrameMetricsMixin",
     "ui.HudDiagnosticsMixin",
     "ui.VideoSettingsScreenMixin",
     "visuals.AbstractTextureAccessor",
     "visuals.BlockModelLighterAoMixin",
     "visuals.EntityRendererLightMixin",
     "visuals.RenderSectionFadeMixin",
     "visuals.ShaderSourceMixin",
     "visuals.TextureAtlasAnisotropyMixin",
     "visuals.WaterFogEnvironmentMixin"
   ]
   ```

2. **`EphemeraClient.onInitializeClient`** — call the static init hook once:

   ```java
   com.ephemera.visuals.IrisCompatService.init();   // installs IrisCompatService via EphemeraClient.setShaderHooks(...)
   ```

   The hook is idempotent and also self-installs the first time a shader is patched, so ordering is not critical.
   Without it, `EphemeraApi.shaders()` keeps returning the default hooks until that first shader compile.

3. **`EphemeraClientMixinPlugin.onLoad`** — register the stand-down rules below (optional belt-and-braces; the
   mixins also check at runtime).

No access wideners are needed. No refmap is needed (unobfuscated names).

## Mixins (relative to `com.ephemera.mixin.client`)

| Mixin | Target | Hook | Gate | yieldsTo |
|---|---|---|---|---|
| `visuals.ShaderSourceMixin` | `ShaderManager$CompilationCache` | `getShaderSource` RETURN | smoothFog / dither / horizon | — |
| `visuals.RenderSectionFadeMixin` | `SectionRenderDispatcher$RenderSection` | `getVisibility` RETURN, `setFadeDuration` arg | `visualSmoothChunkFade` | — |
| `visuals.EntityRendererLightMixin` | `EntityRenderer` | `getPackedLightCoords` RETURN | `visualDynamicLights` | `lambdynlights`, `dynamiclights`, `ryoamiclights`, `sodiumdynamiclights` |
| `visuals.BlockModelLighterAoMixin` | `BlockModelLighter` | `prepareQuadAmbientOcclusion` TAIL | `visualEnhancedAmbientOcclusion` | — |
| `visuals.TextureAtlasAnisotropyMixin` | `TextureAtlas` | `upload` TAIL (block atlas only) | `visualCrispMipmaps` + `visualAnisotropicLevel` | — |
| `visuals.AbstractTextureAccessor` | `AbstractTexture` | `@Accessor sampler` (setter) | — | — |
| `visuals.WaterFogEnvironmentMixin` | `WaterFogEnvironment` | `setupFog` TAIL | `visualUnderwaterClarity` | — |
| `ui.GuiVideoSettingsMixin` | `Gui` | `setScreen` HEAD arg: swaps a plain `VideoSettingsScreen` for `EphemeraSettingsScreen` | always (not while the screen opens vanilla on purpose) | — |
| `ui.VideoSettingsScreenMixin` | `VideoSettingsScreen` | `addOptions` TAIL: adds the "Ephemera..." button when vanilla still shows | always | — |
| `ui.OptionInstanceAccessor`, `ui.TooltipAccessor`, `ui.OptionsSubScreenAccessor` | vanilla options | `@Accessor` caption / labels / tooltip / default, tooltip text, parent screen | — | — |
| `ui.WindowBorderlessMixin` (26.2 only) | `Window` | `setMode` HEAD: borderless window instead of monitor-attached fullscreen when Exclusive Fullscreen is off | always (off on macOS) | `borderless-mining`, `cubes-without-borders`, `fullscreen-windowed` |
| `ui.GuiFrameMetricsMixin` | `Gui` | `extractRenderState(DeltaTracker, boolean, boolean)` HEAD | only samples while HUD/Diagnostics tab is watching | — |
| `ui.HudDiagnosticsMixin` | `Hud` | `extractRenderState(GuiGraphicsExtractor, DeltaTracker)` TAIL | `diagnosticsHudOverlay` | — |

Suggested plugin wiring:

```java
registerYield("EntityRendererLightMixin", "lambdynlights", "dynamiclights", "ryoamiclights", "sodiumdynamiclights");
// isConfigEnabled: ShaderSourceMixin -> smoothFog || gradientDithering || atmosphericHorizon,
//   RenderSectionFadeMixin -> visualSmoothChunkFade, EntityRendererLightMixin -> visualDynamicLights,
//   BlockModelLighterAoMixin -> visualEnhancedAmbientOcclusion, WaterFogEnvironmentMixin -> visualUnderwaterClarity,
//   HudDiagnosticsMixin -> diagnosticsHudOverlay
```

Iris / Oculus are **not** mixin yields: Ephemera's visuals stay loaded and switch off at runtime the moment
`IrisApi.isShaderPackInUse()` is true (polled at most every 250 ms, gates refreshed every 100 ms).

## Features

- **Smooth fog** — `linear_fog_value` returns `t*t*(3-2t)` over exactly `[fogStart, fogEnd]`; the endpoint guards are
  untouched, so terrain, sky, clouds, entities, particles, and underwater all inherit it.
- **Gradient dithering** — `apply_fog` is replaced (vanilla kept as `ephemera_vanilla_apply_fog`) with a version that adds
  interleaved gradient noise `fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))))`
  centred on zero and scaled to `visualDitherStrength / 255`, only where fog is actually blending. This covers
  `sky.fsh`, `terrain.fsh`, and every other shader that goes through `fog.glsl`.
- **Atmospheric horizon** — the fog colour is warmed by a few percent, weighted by `renderDistanceFog * (1 - environmentalFog)`
  so it never tints underwater, lava, or the sky dome.
- **Underwater clarity** — water fog / sky / cloud end distances are scaled by `1.45` in `WaterFogEnvironment.setupFog`.
- **Smooth chunk fade** — `getVisibility` returns `1 - (1 - t)^3`; when vanilla's fade is on, `visualChunkFadeDurationSeconds`
  replaces its duration (0 keeps vanilla's).
- **Dynamic lights** — a 16-block-cell spatial hash (`DynamicLightGrid`, zero allocation per query) of emitters: held items
  (any `BlockItem` by its block's light emission, plus lava bucket and blaze rod), burning entities, spectral arrows,
  glow squids, blazes, magma cubes, fireballs, and dropped light items. Rescanned every `visualDynamicLightsUpdateIntervalMs`
  (min 1 ms). Falloff is `L * (1 - d/L)^2`. Folded into entity / item / hand light coords only; terrain lighting is untouched,
  so there are **zero chunk rebuilds**.
- **Enhanced AO** — the four corner colours of each smooth-lit quad go through `ao^visualAoStrength` via a 256-entry table.
- **Anisotropic filtering** — the block atlas gets a Blaze3D sampler (`GpuDevice.createSampler`) with the configured level,
  clamped to `DeviceLimits.maxAnisotropy()`; minification is LINEAR (anisotropy needs a filtered path), magnification stays
  NEAREST. Both the block atlas and terrain keep stronger filtering if it is already active.
  Samplers are cached for the session. Works on both backends.
- **Iris compat** — `IrisCompatService implements EphemeraShaderHooks`; reflection only (`net.irisshaders.iris.api.v0.IrisApi`),
  no compile-time Iris dependency. `ownsSmoothFog/GradientDithering/DynamicLighting` return `false` while a pack is active.

When a terrain texel covers less than one screen pixel, sampling follows the camera continuously
on that axis. Magnified axes keep their sharp pixel edges. The shader preserves the original
gradients for mip selection. This applies to the Vulkan mesh renderer and to Minecraft's terrain
fragment shader on both backends. The latter only changes when the vanilla sampler matches and
no external shader pack is active.

RGSS measures the footprint in texels on each axis so rectangular atlases use the same
detail level as square ones. Close surfaces skip the eight RGSS texture reads when their
blend weight is zero. Distant surfaces skip the unused close-up sample.

## When changes take effect

| Setting | Applies |
|---|---|
| Smooth fog, dithering, dither strength, horizon | next shader compile — "Reload Shaders" button (resource reload) or F3+T |
| Underwater clarity, dynamic lights, chunk fade | immediately |
| AO, AO strength | next chunk rebuild (F3+A) |
| Anisotropic level / crisp filtering | immediately (settings screen refreshes the atlas sampler) |

## GLSL safety

The patcher only touches fragment shaders under `core/`, is idempotent (`// ephemera:visuals-patched` marker), and falls
back to the untouched vanilla source if the expected `linear_fog_value` / `apply_fog` shapes are not found. Output uses only
GLSL 330 core constructs (no extensions, uniforms, or samplers), so it goes through both the driver and Blaze3D's
GLSL-to-SPIR-V path. Verified by compiling every patched vanilla fog-using fragment shader with LWJGL shaderc.

## Settings UI

`com.ephemera.ui.EphemeraSettingsScreen` replaces vanilla Video Settings, the way Sodium does: `GuiVideoSettingsMixin`
swaps it in wherever a plain `VideoSettingsScreen` would open (Options menu, pause menu, other mods). The layout follows
Reese's Sodium Options, with search above the page list, grouped settings and a toolbar below.

- **General** keeps distance, brightness, GUI scale, fullscreen, resolution, VSync, Max Framerate,
  indicators and the graphics API where supported. **Quality** covers world detail, entity distance,
  shadows, chunk fades and texture filtering. Links from other pages focus the original controls.
- **Auto Setup** offers Maximum FPS, Balanced and Best Quality. Review shows every proposed value.
  Driver and renderer overrides are protected unless the player explicitly restores them.
  Fixes and lighter follow-up suggestions always open a review. A setup is one Undo step.
- **FPS & Input** groups frame limits, pacing, recording and mouse input. **Visibility** groups
  draw distances and culling. **Visuals** holds the graphics preset, camera and supported effects.
  **Interface** covers menu blur, HUD, items and text. **Terrain** groups chunk building and drawing.
  **Engine & Memory** covers compatibility, Java advice and engine options. **Diagnostics** opens
  on gameplay readings and links to recording, HUD settings, feature status and sharing.
- Each setting has one editable home. Advanced sections expand in place. Search and Reset Page
  include collapsed rows. Unsupported controls are omitted on older versions.

Rows edit a `Binding` (an `EphemeraConfig` field or a vanilla `OptionInstance`), so the controls are shared. Anything
sliderable gets a slider, including options vanilla only cycles (GUI Scale commits on release because it resizes the
screen). Booleans get switches, and fixed lists get a segmented control or a cycling chip. Sliders that only matter with
a parent switch on (dither strength, held-light radius, glint FPS, ...) grey out while it is off. Wide layouts show
the description and default beside the controls. Compact layouts use a delayed tooltip. Keyboard focus stays clear
of the list fades, and the help panel follows the focused row until the pointer moves.

**Quality → Textures** groups Minecraft's mipmaps and filtering with Crisp Texture Filtering and
Crisp Filtering Level. Terrain Filter shows what the renderer will request for blocks. RGSS takes
priority. Otherwise Ephemera can raise Minecraft's anisotropy up to the device limit, even with
Minecraft's Texture Filtering off. Devices with known filtering issues keep Minecraft's setting.
An active shader pack gets its own label because it can control filtering independently.

In a world, open **Quality** and hold **F1** to see your terrain. While holding F1, hold **C**
to see the same view with Minecraft's terrain filter, then release C to compare. This also works
while holding the mouse button on **Hold to Preview**. The comparison appears only when Ephemera
raises the terrain sampler's filtering level and no shader or texture reload is pending. It leaves
the block atlas, other graphics options and Undo history alone. Leaving the preview restores the
enhanced sampler even if C is still held.

**Visuals → Camera** groups Minecraft's FOV, FOV Effects and View Bobbing controls with the three camera
smoothing options. On wide screens, the FOV slider projects a small lighthouse scene at the selected angle.
The preview uses GUI geometry and follows the slider during a drag. All three Minecraft options participate
in search, Undo, Redo and Reset Page.

Eye height and FOV use the camera entity's tick count and the same partial tick as its rendered position.
Each tick halves the remaining distance to the target. Only the part of the frame after a pose change counts
towards the new pose. Extra render passes at the same instant return the same value. FOV Effects still
controls sprint widening, and setting it to zero preserves spyglass zoom. Third-person collision recovery
uses the visual clock and stops while paused. Moving inward to avoid an obstacle is always immediate.
When the camera moves back out, it slows down through the final fraction of a block. On wider screens,
select **Smooth Third-Person Camera** and move across the preview timeline to see where the camera
would be after clearing a wall. Toggle the option to compare the same moment with smoothing on or off.

**General → Max Framerate** supports every whole FPS from 10 through 1,000, plus Unlimited.
Drag the slider for common limits. Use the minus and plus buttons or the left and right arrow keys
for one-FPS steps. Hover or focus the slider and press **M** to copy the monitor refresh rate to
the FPS cap. Wider layouts also have an **Hz** button. This keeps VSync unchanged and sets the cap
once, so moving the window to another monitor preserves your choice. The help panel compares the
selected frame budget with the time between refreshes. Both are targets, independent of measured gameplay timings.
For a cap such as 237 FPS, Ephemera saves the exact value in its own config and
leaves Minecraft's native slider at Unlimited. A finite cap selected on the vanilla screen takes precedence.

**FPS & Input → High-Precision Motion Timer** smooths small changes to the frame schedule when
Low-Latency Pacing is active, Vulkan uses FIFO Latest Ready, VSync is on and the cap matches a display
running at 120 Hz or above. A late frame can otherwise make the next walking step too large. The game
clock can trail the presentation target by up to one third of a frame or 1.5 ms, whichever is smaller.
The clock catches up over subsequent frames. Mouse sampling and GPU submission keep their original
deadlines. A missed refresh advances movement by the full interval without adding any earlier
correction to the jump. Recovery resumes on subsequent frames. Capture and Unlimited skip this adjustment.

With **Unlimited** and VSync off, the timer can instead account for time spent running a game tick.
When Low-Latency Pacing is on, the renderer samples movement after the tick, stopping at the
current pose. A slow tick no longer shifts movement into the next short frame. This keeps the
simulation clock and mouse input unchanged. The correction requires focused gameplay at the normal
tick rate and turns off during capture or a detected refresh lock.

If a frame stalls after the camera was sampled, the next render can spread part of the catch-up
movement over several frames. The adjustment stays within the current pair of poses and is
limited to one display refresh interval. It leaves mouse deltas, game ticks and the FPS limit alone.

On wider screens the timer preview compares movement steps at an example frame rate matching
the display. At 240 FPS a whole-millisecond clock alternates between 4 and 5 ms steps, while the
precise clock advances about 4.17 ms each time. The highlighted row follows the switch.

**Diagnostics → Peak Motion Gap** compares the game's frame interval and the time used to advance
motion on that same frame. Enable High-Precision Motion Timer and Diagnostics HUD Overlay and play
for a few seconds. The row shows the largest absolute difference over the last 600 gameplay samples.
Focus the row for both times. For example, a 4 ms frame advancing motion by 10 ms gives a 6 ms gap.
The measurement excludes monitor scanout. A large gap can indicate a catch-up step after a stall.
The chart groups up to 600 samples into 40 columns, oldest on the left. Each column shows the frame
with the largest gap in that group. Hover to see its frame interval in cyan and its motion step in amber.

**Diagnostics → Long Frames (10 s)** counts gameplay frame intervals longer than 1.5 periods at the lower
of your FPS cap and the detected monitor refresh rate. Unlimited uses the monitor rate. At 240 Hz and
240 FPS the threshold is 6.25 ms. The HUD shows the number of long frames, the longest interval and how many
long frames coincided with a change in the JVM's garbage collection count. This is a timing correlation.
Some pauses, including a G1 remark, can occur without a change in collection count.
The counters do not measure scanout or establish the cause of a stall. Menus freeze the last reading.
Enable the Diagnostics HUD Overlay during play to collect samples.
On wide screens, point to **Long Frames** to see the last ten seconds of gameplay. Each column
covers 200 ms. Cyan bars show the longest frame without a reported collection, and amber bars show
the longest frame with one. Both can appear side by side. Hover over a column for the total number
of long frames, peak duration and collection count. The live frame graph continues to sample menus.

**FPS & Input → Pre-Tick Input Poll** is off by default. With Low-Latency Pacing enabled,
it checks the normal event queue once more if at least 0.5 ms elapsed between the previous
poll and the start of a single game tick. This can pick up keys pressed during packet and
task processing. Clicks can also take effect a tick earlier, before the camera turns.
The extra poll skips menus, unfocused gameplay, capture and frames with multiple ticks due.
It never waits for a device to send a report. The usual post-tick mouse check still runs
on its original schedule, even when the extra poll ran just before a short tick.

Enable **Diagnostics HUD Overlay** or **Keep last 30 seconds** and play with the mouse grabbed
to collect the following readings in **Diagnostics**. Each p95 covers up to 600 recent
samples. Counts accumulate until sampling stops or the level changes.

- **Mouse Event Age (p95)** measures the age of the newest motion at camera sampling.
  On 26.2 it uses the Windows off-thread reader's batch time. With SDL it uses the
  event timestamp, which can be estimated when a batch arrives together. Idle frames
  are excluded. The hint shows how often a late read picked up movement.
- **Pre-Tick Gap (p95)** shows the interval before any extra poll. The hint reports
  how many extra polls ran, their p95 cost and how many keyboard events they dispatched.
  Repeats count. The game may ignore some events, so this count cannot tell how many
  actions took effect earlier. Ephemera stores no key identities or text in these readings.

These measurements exclude device and display delays. Copy Diagnostics includes both readings.

**FPS & Input → Vulkan Present Mode** reports the mode used to create the current Vulkan swapchain.
It updates after a successful mode change. Windows and driver settings can affect how frames actually
reach the display. With FIFO Latest Ready on Minecraft 26.2, **Low-Latency Pacing** reads buffered
Windows mouse motion after the wait for a swapchain image and before the camera update. This applies
only to focused gameplay with the mouse grabbed. It adds no delay for interpolation.

On Windows with Minecraft 26.3 and later, **Low-Latency Pacing** can pick up new SDL mouse movement
after the same Vulkan wait. It checks the queue at the same point on every gameplay frame.
Each check reads up to 168 events, enough for a full frame at 60 Hz with an 8 kHz mouse.
Movement can pass automatic key repeats and controller axis updates, which stay queued for
normal dispatch. Clicks, scrolling, key transitions, Escape and focus changes stop the read,
so a turn after a click stays behind that click. Menus and unfocused windows keep Minecraft's normal input timing.

On either version, when VSync and the cap match at 120 Hz or higher, two consecutive
expensive game ticks can prompt **Low-Latency Pacing** to start the next tick earlier.
If simulation then finishes early, the game can sleep for the spare time before reading
mouse movement. This keeps the usual input timing without extending the spin limit.
This adjustment requires the sub-millisecond timer and precise waits. Capture skips it.

On Windows, **FPS & Input → Mouse Input → Smooth Mouse Motion** is off by default.
Minecraft 26.2 requires Raw Input in Minecraft and Windows Off-Thread Raw Mouse in Ephemera.
Minecraft 26.3 and later use SDL's own input reader. At 240 FPS a 1 kHz mouse
usually sends four reports per frame and sometimes five. During a steady turn, smoothing divides that
movement more evenly across frames. On wide screens the help panel illustrates the difference using a
simulated 1 kHz mouse and a frame rate matching the display refresh rate.

The sampler uses up to 1 ms of recent input, including reports Windows delivers together. It follows
the world movement clock during low-latency frame pacing and fixed-refresh VSync. At a cap matching
the display refresh rate with Vulkan FIFO Latest Ready, the camera and mouse recover together after
a late frame while the GPU keeps its original submission schedule. The sampler can adjust the input
time back by up to 0.75 ms after a late tick. Without a target it uses the actual sample time.
Remaining movement is applied on the first frame after the 1 ms window. Starts, sparse reports and
direction reversals pass through immediately.
On SDL, Ephemera estimates the spacing of recent motion events. This can differ from the
mouse's advertised polling rate. Slow or irregular reports leave aim unfiltered.
A click, scroll or key transition ends the current turn and keeps the timing estimate.
Holding a key down lets smoothing continue through automatic key repeats.
Sudden bursts or changes in report spacing pass through directly while the estimate settles.
Changing mice or releasing the cursor clears the estimate. Smoothing preserves fractional
movement and leaves the FPS cap and display timing unchanged.

- **Fullscreen Mode** (Windowed / Borderless / Exclusive) maps onto vanilla Fullscreen + Exclusive Fullscreen. Borderless is
  native on 26.3; on 26.2 `WindowBorderlessMixin` supplies it (undecorated window at the monitor's desktop mode, one pixel
  taller so drivers do not promote it to exclusive). F11 uses the same mode.
- **Done** or closing the screen with Esc saves the Ephemera config, Minecraft options and display mode.
  Some changes require a restart or reload. **Undo** (Ctrl+Z) and **Redo** (Ctrl+Y) work across pages.
  Focus or hover over Undo or Redo to see the first affected setting and the remaining count.
  **Reset Page** lists proposed defaults and skipped options before confirmation.
  **More → Applies on close** lists pending fullscreen resolution and texture changes.
  Select an entry to return to the setting. When shaders need reloading, **More** also offers a reload.
- **More → Edited this visit** (`:edited`) shows the same edits counted beside page names.
  Restoring the opening value removes an edit. **Non-default and pending** (`:modified` or Ctrl+M)
  also finds settings saved on previous visits. Use `:restart` or `:shaders` for pending changes.
- **Ctrl+F** searches names, choice values, aliases, help and section names. Disabled settings
  remain searchable. Choose a matching page to jump to its results and again to open the page.
- Tab and Shift+Tab move focus. Use the arrows within a group and Ctrl+Page Up or Down to change pages.
  Press **F2** on a setting or right-click its label for help, reset and available input methods.
  **More** also gives access to reduced motion and the original Minecraft video screen.
- Hold **F1** in a world to hide Video Settings and its background blur. On wider screens
  you can also hold **Hold to Preview** with the mouse or focus it and hold Enter.
  Release to return to the same page. The preview keeps the game's pause state and shows
  live changes. Choose **Done** to apply pending texture and shader reloads.
- Diagnostics page: backend (OpenGL/Vulkan), FPS, median, p99, 1% / 0.1% low (`FrameMetrics`), `MixinHealth` summary and
  failed mixins, visible sections and occluded entities / block entities (`EphemeraApi.visibility()`), shader-pack state,
  dynamic light emitters.
- The Diagnostics page uses the last 30 seconds of active gameplay (up to 262,144 frames).
  Menus, pauses and focus changes freeze the readings. The HUD uses at most the latest 4,096
  frames to bound sorting time while playing. The 0.1% low appears after 1,000 frames.
- **Ctrl+Shift+F8** starts or saves a text log of up to ten minutes of active gameplay.
  **Open Recordings Folder** shows the saved files. Check hardware, settings, mod and pack names
  before sharing. **Review and copy diagnostics** previews the separate clipboard report.
- Enable **Diagnostics → Keep last 30 seconds** and use **Ctrl+Shift+F7** during play to pin the
  five longest recent frames in memory. **Review or copy longest frames** shows the capture.
  Pin again to replace it. Turning off recent history or leaving the level clears the capture.
  **Recording shortcuts** lets you assign each action a separate Ctrl+Shift function key or turn
  its shortcut off. The on-screen actions remain available.
- A long frame exceeds 1.5 periods at the slower of the display refresh rate and the active cap.
  The recorder falls back to 60 Hz if neither is known. It reports GC overlap, packet handling,
  terrain work, swapchain image acquisition, render-thread pipeline compilation and the time
  from a mouse sample to the frame boundary when available. Timings may overlap. Input age
  excludes physical input and display delays. No packets, mouse coordinates or world data are saved.
- The optional Diagnostics HUD Overlay is hidden while F3 is open.
- If Sodium (or another mod) replaces the video screen before it reaches `Gui.setScreen`, its screen wins; Ephemera stays
  reachable through the settings bridge (`openConfigScreen`).

## Tests

`core/src/test/java/com/ephemera/core/visuals`: `ShaderSourcePatcherTest` (synthetic and real MC 26.2 `fog.glsl`, `sky.fsh`,
`terrain.fsh`, clouds, entity, particle, lines; skipped if `build/mc262-specs/shaders` is absent), `DynamicLightGridTest`,
`ChunkFadeMathTest`.
