# Performance: 45 FPS Lock + Optimization Ideas

The original 45 FPS design is retained below. The follow-up adds **60 FPS** as a fourth selector option (Unlimited, 20, 45, 60); it uses the same two-digit native field and keeps the legacy boolean payload and saved setting compatible. The optimization backlog remains proposed work.

## Part 1: 45 FPS Lock Feature

### Original state (before the selector)

The battery section in **Settings → Display & Performance** has:

| Setting | What it does | Native mechanism |
|---------|-------------|-----------------|
| Lower resolution | URP renderScale → 0.5 | `set_renderScale` |
| **Limit to 20 FPS** | Application.targetFrameRate → 20 | `set_targetFrameRate` |
| Minimal graphics | Disables shadows, fog, HDR, MSAA, opaque texture, LOD bias, skips 3 render passes | Multiple URP hooks + Unity API |
| Hide the 3D world | Camera culling mask → nothing drawn | `set_cullingMask` |
| Proximity pocket mode | Screen off after 5 s | Android display |

The 20 FPS lock is a **boolean** (on/off). The native protocol string is:
```
B3|lowRes|fps20|minimalGraphics|blackScreen|noWorld   (12 chars, each flag 0 or 1)
```

### Design: 45 FPS and the 60 FPS follow-up

Replace the boolean 20 FPS switch with a **four-state FPS selector** (the original iteration added 45 FPS; 60 FPS is the follow-up):

```
Frame rate limit:  [Unlimited ▾]
                    Unlimited
                    20 FPS (battery saver)
                    45 FPS (smooth + efficient)
                    60 FPS (smoother motion; may use more battery)
```

This replaces the existing "Limit to 20 FPS" switch with a cycle button (same pattern as `throwGrade`, `autoBallTarget`, etc.). The order is Unlimited → 20 → 45 → 60 → Unlimited.

### Protocol Change

The original `B3|` string has `fps20` as a single boolean bit (12 characters). The implemented
Option A uses a two-digit FPS field, making the current payload 13 characters:

**Option A — Extend the string to 13 chars** (cleanest):
```
B3|lowRes|fpsMode|minimalGraphics|blackScreen|noWorld
```
Where `fpsMode` is now two chars: `00` = unlimited, `20` = 20 FPS, `45` = 45 FPS, `60` = 60 FPS.

Native parses the current 13-character payload (`n == 13`): `fpsMode` is at `s[5..6]`, with
separators at `s[4]`, `s[7]`, `s[9]`, and `s[11]`. The native consumer also accepts the original
12-character, one-digit FPS payload for compatibility.

**Option B — Keep 12 chars, use a digit** (simpler):
```
B3|lowRes|fpsN|minimalGraphics|blackScreen|noWorld
```
Where `fpsN` is a single digit in the original proposal: `0` = unlimited, `2` = 20 FPS, `4` = 45 FPS. It was not implemented; the follow-up uses `60` in Option A without changing the wire length.

Both options require coordinated Java + native changes. Option A is more explicit
and future-proof (now also supports 60 FPS). Option B is minimal.

### Java Changes (Control.java)

```java
// Replace:
private static volatile boolean batteryFps20;

// With:
private static volatile int batteryFpsTarget;  // 0 = unlimited, 20, 45, 60

// Public API:
public static int batteryFpsTarget() { return batteryFpsTarget; }
public static void setBatteryFpsTarget(int fps) {
    if (fps != 0 && fps != 20 && fps != 45 && fps != 60) return;
    batteryFpsTarget = fps;
    saveSettings();
    event("battery", "fps target " + fps);
}

// batteryConfig() output changes from 12 to 13 chars:
// "B3|0|00|0|0|0"  (unlimited)
// "B3|0|20|0|0|0"  (20 FPS)
// "B3|0|45|0|0|0"  (45 FPS)
// "B3|0|60|0|0|0"  (60 FPS)
```

### Native Changes (battery.cpp)

```cpp
// Config struct gains:
struct Config {
    bool res = false;
    int fps = 0;        // was: bool fps; now: 0, 20, 45, or 60
    bool quality = false;
    bool dark = false;
    bool world = false;
};

// configured() parses the current 13-char string (and the legacy 12-char form).
// apply() uses fps as an exact target, including raising a lower game default to 45 or 60:
if (c.fps > 0) {
    changed |= fps.on(
        []{ return get_int(app_get_fps); },
        [](int v){ set_int(app_set_fps, v); },
        [fps=c.fps](int now){ return pgr_battery::requested_frame_rate(now, fps); }
    );
} else {
    changed |= fps.off([](int v){ set_int(app_set_fps, v); });
}
```

### SettingsPanel.java UI Change

Replace the switch with a cycle button:

```java
// Old:
batteryFpsSwitch = switchRow(battery, "Limit to 20 FPS");

// New:
Button fpsButton = button("Frame rate: " + fpsLabel());
battery.addView(fpsButton);
fpsButton.setOnClickListener(v -> { Control.cycleBatteryFpsTarget(); host.refresh(); });
caption(battery, "Unlimited uses the game's default. 20 FPS saves battery. "
    + "45 FPS is a middle ground. 60 FPS targets smoother motion but may use more battery.");
```

---

## Part 2: Further Optimization Ideas

### A. Java-Side Optimizations (PGRazor UI overhead)

These reduce the overhead of PGRazor itself on the game's render thread and main thread.

| Idea | Impact | Complexity | What it does |
|------|--------|-----------|-------------|
| **Overlay frame skip** | Medium | Low | PGRazor overlays redraw on every `invalidate()`. Cache a bitmap of the unchanged overlay and only redraw when content changes (settings value change, new data). Use `View.setHasTransientState(false)` + `setLayerType(LAYER_TYPE_HARDWARE, null)` for static overlays. |
| **Reduce Handler polling** | Medium | Low | Many dialogs poll at 1 s intervals. Batch status updates to a single 2 s tick when no dialog is open. Currently each automation's status refresh fires independently. |
| **Theme.style() caching** | Low | Low | `Theme.style()` walks the entire view tree on every dialog show. Cache styled attribute sets per theme state (dark/light) and reuse them. |
| **Acrylic blur toggle** | Medium | Medium | The Acrylic UI blur effect is expensive (full-screen Gaussian). Add a "Simplified Acrylic" option that uses a solid translucent fill instead of real blur. Saves ~2-5 ms/frame. |
| **List virtualization** | High | High | The quest list, live feed, and settings panel all build their entire view tree at once. Using `RecyclerView` or `ListView` with a `BaseAdapter` would avoid laying out off-screen rows. Biggest win for the live feed with 100+ entries. |
| **Debounce settings writes** | Medium | Already done | `SettingsWriter` already coalesces writes — verify the `VgpController`, `CatchOutcomeController`, and automation status events don't trigger unnecessary `saveSettings()` calls. |

### B. Native-Side Optimizations (Game rendering)

These extend what `battery.cpp` already does to the game's Unity renderer.

| Idea | Impact | Complexity | What it does |
|------|--------|-----------|-------------|
| **Per-encounter FPS cap** | High | Medium | Encounters (catch screen) are the heaviest scene. Cap them at 30 FPS via `Application.targetFrameRate` while in an encounter, restore while on the map. The catch screen doesn't need 60 FPS. Uses the existing `encounter_host` hooks to detect encounter state. |
| **LOD distance reduction** | Medium | Low | Lower `QualitySettings.lodBias` from 0.5 to 0.25 in Minimal mode, or add a new "Low LOD" setting. Reduces triangle count for distant objects. One line in battery.cpp. |
| **Texture quality reduction** | High | Medium | Hook `TextureQuality` or the game's own texture streaming to force lower mip levels. Reduces VRAM bandwidth (the biggest GPU bottleneck on mobile). Needs a new Unity API hook: `QualitySettings.globalTextureMipmapLimit`. |
| **Particle system cap** | Medium | Medium | Limit `ParticleSystem.maxParticles` for non-essential effects (weather, background ambiance) to reduce overdraw. Walk particle systems like the existing plant-hiding code. |
| **Post-processing bypass** | High | Low | Hook the URP renderer's post-processing pass (`RenderPostProcessing` on the UniversalRenderPipeline). Disable bloom, color grading, vignette, depth-of-field in battery mode. Already partially done (HDR off helps), but the post-processing stack still runs. |
| **Canvas/UI scale reduction** | Medium | Low | Reduce the Unity UI Canvas's `referencePixelsPerUnit` or `canvasScaler.referenceResolution` to render the in-game UI (menus, catch screen) at lower resolution. Separate from the 3D render scale. |
| **Animator speed reduction** | Low | Low | Lower `Animator.speed` for non-essential animations (trainer walk cycle on map, background NPC animations) via `set_speed`. Reduces CPU animation cost. |
| **Far plane reduction** | Medium | Low | Reduce the main camera's `farClipPlane` from ~1000 to ~200 while in battery mode. Culls everything beyond 200 m. The ground disc and nearby tiles stay visible. One Unity API call: `Camera.set_farClipPlane`. |
| **Batch more draw calls** | Medium | High | Enable Unity's `SpriteBatcher` or `StaticBatchingUtility` on map tile objects. Reduces draw calls but may need careful GC root management. |

### C. Automation & Network Optimizations

| Idea | Impact | What it does |
|------|--------|-------------|
| **Batch VGP requests** | Medium | Currently VGP issues one request at a time. Batch compatible requests (e.g., multiple catches at the same stop) into a single server round-trip when the game allows it. |
| **Reduce LiveFeed polling** | Low | Currently 15 s default. In battery mode, increase to 30-60 s when the feed dialog is not open. |
| **Compress quest data** | Low | Cache nycpokemap responses and only re-fetch if the server timestamp changed. Use `If-Modified-Since` or `ETag` headers. |
| **GPX route pre-computation** | Medium | Pre-compute optimized routes for common quest-farming patterns (e.g., "all rare candy stops in 2 km radius") and cache them. Avoids real-time TSP solving. |

### D. Memory & GC Optimizations

| Idea | Impact | What it does |
|------|--------|-------------|
| **Reduce allocation rate** | Medium | PGRazor's Java side allocates many small strings (status text, coordinates). Pool or cache frequently re-created strings. Reduces GC pauses that cause frame hitches. |
| **Bitmap pooling** | Medium | Map tile cache already pools bitmaps. Extend to overlay icons and quest reward images. Avoids allocation during scrolling. |
| **Native string interning** | Low | The native side builds many `std::string` objects for event logging. Use a small string cache for repeated messages. |

---

## Part 3: Recommended Priority

### Quick wins (low effort, immediate impact):

1. **45 FPS lock** — Original request; replaced the 20 FPS boolean with a three-state selector. The follow-up adds 60 FPS as a fourth state. The feature is implemented; the remaining ideas are backlog.
2. **Far plane reduction** — One line in battery.cpp. Immediately reduces the number of tiles and objects the GPU needs to process.
3. **Post-processing bypass** — Hook `RenderPostProcessing` and skip it in battery mode. Saves ~3-8 ms/frame on most devices.
4. **LOD distance** — Change `kLodBias` from 0.5 to 0.25 or make it configurable. Reduces triangle count.

### Medium effort (worth doing):

5. **Per-encounter FPS cap** — Detects encounter state and caps at 30 FPS. The catch screen doesn't need 60.
6. **Texture quality reduction** — Hook `QualitySettings.globalTextureMipmapLimit`. Biggest single GPU win on mobile.
7. **Overlay frame skip** — Cache static overlay rendering. Reduces PGRazor's own overhead.
8. **Simplified Acrylic** — Replace real blur with solid fill. Saves ~2-5 ms/frame.

### High effort (biggest wins but complex):

9. **List virtualization** — Replace linear view tree builds with RecyclerView/BaseAdapter.
10. **Canvas/UI scale reduction** — Render in-game UI at lower resolution.
11. **Particle system cap** — Walk particle systems and reduce max particles.

---

## Files to Change (45 FPS Lock)

| File | Change |
|------|--------|
| `pgrazor/src/dev/pgrazor/Control.java` | Replace `batteryFps20` boolean with `batteryFpsTarget` int (0/20/45/60); update `batteryConfig()` |
| `pgrazor/src/dev/pgrazor/SettingsPanel.java` | Replace switch with cycle button |
| `pgrazor/native/battery.cpp` | Parse the 13-char protocol (plus legacy 12-char input); use the exact FPS target |
| `pgrazor/native/battery.h` | Update documentation comment |
| Tests | Update existing battery config tests for new format |
