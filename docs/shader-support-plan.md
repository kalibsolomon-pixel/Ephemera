# Ephemera and Aurora shader support

Draft handoff for a new thread · 26 December 2026

**Goal** — Let players use familiar shader packs on OpenGL and native Vulkan while preserving consistent frame delivery, aiming, correct visuals and multiplayer stability. Keep Ephemera and Aurora usable separately and together. Use existing shader loaders. Leave shader compilation, pack interpretation and pack settings with those loaders.

## Choose the loader by Minecraft version

These are candidates for testing. A published loader alone does not establish compatibility with Ephemera or Aurora.

| Minecraft | OpenGL | Native Vulkan | First decision |
|---|---|---|---|
| 26.2 | Iris 1.11.4 + Sodium 0.9.2 | Vitrail 0.13.0 beta for 26.2 | Start here. Compare the same Complementary pack on both APIs. |
| 26.3 | Iris 1.12.3 | Iris 1.12.3 first, Vitrail 0.13.0 beta for 26.3 as a separate fallback test | Recheck the previous Windows AMD pipeline-library issue before expanding tests. |
| 26.4 and 26.4.1 | Iris 1.12.5 | Iris 1.12.5 | Verify each game version independently. |
| 26.1.2 and 1.21.11 | Matching Iris and Sodium releases | Outside the current native Vulkan scope | Keep OpenGL support. Treat VulkanMod as a separate renderer and a future decision. |

**Why this split** — [Iris's Fabric changelog](https://modrinth.com/mod/iris/changelog?l=fabric) documents Vulkan support in the 26.3 rewrite. It offers the simplest path to one loader across both APIs on newer versions. [Vitrail](https://modrinth.com/mod/vitrail-shaders) fills the 26.2 gap. It reads OptiFine-format packs, lists Complementary Reimagined, BSL and Photon, and advertises coexistence with Iris. Its [release history](https://modrinth.com/mod/vitrail-shaders/versions) shows over 120,000 downloads across versions at review time. It is a beta with known visual differences. Verify each pack on the target hardware.

[Beryl](https://modrinth.com/project/beryl) requires VulkanMod and uses an integrated pack. Its [published builds](https://modrinth.com/mod/beryl/versions) cover older versions in our matrix. Keep it off the primary roadmap. Revisit only if its renderer requirements or pack support change, or if legacy VulkanMod support becomes a separate goal.

## Starting point

- The working 26.2 OpenGL test pair is Ephemera 1.13.3+iris.2 and Aurora 3.16.2+iris.1. The player confirmed the frozen window was fixed. Keep the offset grayscale text workaround restricted to the affected Iris build. Recheck upstream behavior whenever dependencies change.
- Reproduce with Complementary Reimagined r5.10.1 High, 2560 × 1440 at 240 Hz, RX 9070 XT, render distance 12 and simulation distance 8. Keep a separate test profile. Never benchmark in the player's live instance.
- The three-minute multiplayer recording suggests GPU pressure, G1 pauses, allocations during shadow visibility collection, long GLFW polls and repeated worker starts during server transfers. It did not isolate Ephemera's contribution. PresentMon lost events. Establish reliable frame timing before claiming improvements.
- Read the workspace instructions, [performance guardrails](performance-pitfalls.md), [versioning guide](multi-version.md) and Aurora's own guidance before implementation. For each performance pass, consult Astra 6.3 and Opus 5.6 before the change and request independent diagnosis afterward, as previously requested. Record unavailable reviews explicitly.

## 1. Establish a reproducible baseline

1. Recheck releases, exact Fabric dependencies, Sodium constraints, GPU driver and known issues. Pin versions and hashes in a test manifest. Keep a last-known-good copy of each configuration.
2. Build two isolated 26.2 profiles. Start with Iris on OpenGL and Vitrail on native Vulkan. Use each loader's required dependencies. Confirm the actual backend and active shader pack from runtime evidence. Do not infer either from installed mods.
3. For each backend, test loader and dependencies alone, then add Ephemera alone, Aurora alone and both. Repeat with the pack disabled. Include a separate clean boot without a shader loader.
4. Use the same world, camera route, time, weather, resolution and pack quality. Record cold compilation separately from warm gameplay. Keep a fixed multiplayer transfer route for reproduction outside the benchmark world.

**Exit** — Each combination has a reproducible result. If a loader fails by itself, isolate that failure before changing Ephemera. Keep a working OpenGL profile available while investigating Vulkan.

## 2. Define how the mods cooperate

- Extend the existing shader hooks behind a small provider interface. Report the running backend, active loader, pack state, reload state, shadow pass and supported controls. Reuse the Iris integration. Discover Vitrail's actual supported hooks before choosing an implementation.
- Keep optional dependencies out of shared class initialization. Prefer public APIs. Isolate any unavoidable version-specific workaround and test the missing-mod path.
- Allow exactly one provider to manage world rendering. Test separate installs first. Try both loaders together on 26.2 only after each works alone. Check hotkey conflicts and restart-based backend switching. If ownership is ambiguous, disable conflicting Ephemera effects, explain the conflict and recommend separate profiles.
- Let the active provider own lighting, fog, shadows, depth and temporal effects. Preserve unrelated optimizations. Invalidate affected caches on activation, reload, resize, world change and deactivation. Keep main-camera culling separate from shadow visibility.
- Have Aurora consume the same state through its optional bridge and work independently when Ephemera is absent. Check HUD text, glint, hitboxes, outlines, hand rendering, screenshots and recording. Avoid duplicate motion blur or temporal history. Preserve player preferences and restore them when the pack turns off.

**Exit** — Pack state agrees across the loader, Ephemera and Aurora during transitions. Unsupported controls are explained. Missing or broken packs leave a usable menu and intact settings.

## 3. Prove rendering correctness before tuning

Run a repeatable camera sweep with menus, shadow-casting entities, nameplates, signs, water, translucent blocks, particles, weather, inventory and first-person items. Exercise all dimensions. Compare against the same loader without Ephemera or Aurora. Start with Complementary, then add BSL, Photon and one lightweight pack after checking their support.

| Test | What must hold |
|---|---|
| First Apply, startup enabled, repeated toggle and reload | The picture keeps moving, shaders and controls agree, and disabled effects recover. |
| Resize, fullscreen twice, alt-tab, minimize, restore, VSync and caps | The actual window updates correctly. Check presented output independently of F2. An internal screenshot can succeed while the display is frozen. |
| Join, transfer, respawn, disconnect, rejoin and quit | No stale world resources, missing chunks, packet reordering, hangs or crashes. |
| OpenGL | Verify the default draw buffer, shadow text mapping and framebuffer recreation with Sodium's normal settings. |
| Native Vulkan | Validate layouts, synchronization, resize, swapchain handoff and teardown. Keep waits bounded. Separate validation runs from timing runs. Stop on device loss or driver reset and preserve the diagnostic evidence. |

**Exit** — Save a short reproduction and regression check for each failure. Block promotion on frozen or black output, visual corruption, broken input or unsafe teardown. Keep failing combinations marked experimental or unsupported.

## 4. Improve smoothness one change at a time

| Priority | Experiment | Evidence required |
|---|---|---|
| 1 | Measure GPU saturation, submission waits and input-to-display delay. Compare uncapped, user-capped and refresh-aware pacing in separate trials. | Better tail latency and camera motion at identical quality. Respect explicit caps, VSync and capture settings. |
| 2 | Attribute temporary memory to Iris shadow passes and Sodium's fallback visibility collector. Test reuse of scratch storage only where ownership and lifetime are clear. | Lower allocation and fewer disruptive pauses with identical visible sections, shadows and entity counts. |
| 3 | Compare G1 and ZGC in separate matched trials. | Report collector effects separately from mod improvements. Keep launcher defaults unchanged. |
| 4 | Trace long GLFW polls separately from rendering and transfer stalls. Check buffered raw input and focus changes. | Preserve mouse and click ordering, raw input delivery and aiming at 1–8 kHz. |
| 5 | Trace repeated Sodium worker restarts and registry waits across server transfers. | Avoid only proven redundant work. Preserve protocol ordering, registry updates and correct world loading. |
| 6 | Profile Aurora overlays, recording and motion blur independently on each backend. | Preserve readability and capture correctness without persistent extra passes when features are off. |

Keep player-selected visual quality fixed. Treat changes in shadow resolution, render distance or other quality settings as separate player options. Do not claim them as engine gains.

## 5. Measure, review and expand

- Compare each candidate against the same loader baseline and the previous working build on its own API. Alternate test order on a quiet machine. Run at 720p and 1440p. Use the repository's full 10-workload, 30-second, no-JFR protocol at RD20 and RD32 alongside the shader route. Disable extra Aurora HUD items only in benchmark copies. Keep vanilla HUD and scripted inventory activity.
- Record average FPS, 1% and 0.1% lows, p99 and worst frame times, stall counts, allocation, camera step p99, input-to-completion delay and loaded chunks. Reject comparisons with more than 5% chunk-count divergence. Keep profiled runs separate. Exclude capture gaps and attach artifacts. If presentation evidence is missing, repeat with a verified capture method.
- Reject smoothness, input, compatibility or visual regressions. Revert the individual change and document the result. Publish the repository's interactive HTML report with raw CSV export and exact versions, settings, overlay state and collector.
- After 26.2, repeat the applicable checks on 26.3, 26.4 and 26.4.1, then the two older OpenGL targets. Test AMD first, followed by NVIDIA and Intel where available. Mark untested hardware clearly.

## 6. Ship and maintain

Build and test all six targets. Verify packaged JARs, mixins, access wideners, optional dependency isolation and loader-only startup where supported. Run release JARs in clean profiles and a copy of the player's setup. Recheck fullscreen multiplayer, shader reloads and closing the game. Stage one backend and version at a time.

Publish a compatibility table with exact versions, supported packs, known issues, installation order and rollback instructions. Include checksums, last-known-good builds and a way to disable each compatibility workaround. Never bundle third-party packs. Retest after loader, Sodium, driver or game updates and retire workarounds when upstream fixes pass the same regression checks.

**Done** — Every target has a tested support status, a working shader-off path and recovery instructions. Every advertised combination passes visual, stability, input and pacing checks. Keep unsupported combinations out of release claims.

## First task for the next thread

Start with phase 1 only. Verify the current 26.2 Fabric dependency matrix for Iris and Vitrail, then establish separate OpenGL and Vulkan baselines with Complementary High. Report loader-only failures separately and identify the smallest reproducible regression before proposing code changes. Leave the live Pandora instance untouched.
