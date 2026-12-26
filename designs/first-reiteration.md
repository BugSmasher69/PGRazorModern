# First reiteration: Rare Candy Farm and 45 FPS performance

## Scope

This is the first reiteration of the design set for two work items only:

1. Rare Candy Farm, including its relationship with AutoPilot/VGP.
2. The 45 FPS battery/frame-rate design and its native protocol change.

The detailed source notes are retained in [Rare Candy Farm](rare-candy-farm.md) and [45 FPS and optimization](performance-45fps-and-optimization.md). This overview separates the initial paper ideas from the implementation so that proposed extensions are not mistaken for completed behavior.

## Rare Candy Farm

### Initial paper design

The initial design was an external quest-discovery and navigation feature, rather than a complete field-research automation system.

- Fetch Rare Candy field-research quests from nycpokemap using the Rare Candy item filter:
  ```text
  https://nycpokemap.com/quests.php?quests[]=2,0,1301&time={epochMs}
  ```
- The source is NYC-specific, quests reset daily, and the design called for a conservative refresh rate.
- Present a scrollable list containing the task, PokéStop name, reward/candy amount, distance, and fetch status.
- Refresh every 60 seconds.
- Offer Walk, Teleport, and Copy coordinates actions for each quest.
- Reuse existing live-feed client/data patterns, themed dialogs, dialog lifecycle cleanup, `Control.engine`, and `MotionEngine`.
- Keep Rare Candy separate from the existing Research feature: Rare Candy finds quests externally, while Research handles in-game research claiming and encounters.

The paper design also listed possible later extensions: multi-city providers, optimized batch routes, new-quest notifications, task filtering, XL Candy support, and GPX export. Those are future ideas, not part of the first implementation.

### Implemented design

The first implementation added separate data, fetching, preference, dialog, and controller layers:

- `RareCandyClient.java` handles the HTTPS request.
- `RareCandyData.java` produces bounded, immutable snapshots and rejects invalid coordinates or malformed essential fields.
- `RareCandyPreferences.java` persists only the enable toggle; quest data is fetched fresh.
- `RareCandy.java` owns process-wide fetching, refresh scheduling, cancellation, request epochs, and listeners.
- `RareCandyDialog.java` provides the Settings → Automation → Field research → Rare Candy interface.
- `RareCandyController.java` owns the farm state machine.

The request path uses HTTPS-only handling, redirect rejection, connection/read timeouts, a bounded response size, no credentials, and no raw response logging. The dialog provides the enable switch, quest rows, update/error/empty/loading states, Start/Stop, travel selection, repeat-list control, and per-quest Walk farm, Teleport farm, and Copy coordinates actions. Walking is the default; teleport requires confirmation.

### Rare Candy Farm automation and AutoPilot

The important distinction is that Rare Candy does **not** use AutoPilot/VGP as its spin engine.

The initial paper design suggested reusing movement and feed patterns and possibly extending AutoWalk/GPX routing later. The implementation went further and created a dedicated farm controller because a quest list with navigation buttons is not enough to safely automate repeated spins.

The implemented handoff is:

- Rare Candy has its own independent state machine and native spin path.
- AutoPilot/VGP and Rare Candy are mutually exclusive while the farm is actively running.
- When the farm actually starts, AutoPilot and conflicting map automation are stopped.
- Restoring or toggling the saved Rare Candy preference while idle does not switch off AutoPilot.
- Manual movement or account switching stops the farm safely.
- The farm spins only the selected PokéStop, never a nearby alternative.
- A farm entry is marked complete only after a successful spin of that stop.
- Failed, rejected, timed-out, or missing-target requests retry the same stop instead of skipping to another one.
- Refreshed quest data cannot validate or complete an old native request.

This is a spin-only quest farming helper, not a full field-research solver. It does not power up Pokémon, catch the required species, or claim the research reward.

### Native safety and transport

The implementation added a dedicated native path rather than routing Rare Candy through the singleton VGP request state.

The target format is:

```text
RC1|generation|latitude|longitude|FortId
```

Matching is strict:

- With a FortId, the ID must match exactly and coordinates must agree within the allowed tolerance.
- With an empty FortId, exactly one coordinate match is required.
- Missing, duplicate, ambiguous, malformed, or mismatched targets are refused.

Generation numbers prevent late results from an old target being accepted as current. Revocation drains the old request before adopting a replacement, preventing duplicate or overlapping spins. Freshness, location, map visibility, range, ownership, and AutoPilot exclusion are checked before sending.

Transport version 32 added:

- Boolean slot 42 for `rareCandyRunning`.
- String slot 32 for the typed target.
- Action 61 for `rareCandyResult`.

Controller, target-parser, native ownership/draining, stale-snapshot, late-result, transport, and Windows-compatibility tests were included in the implementation work.

## 45 FPS and performance

### Initial paper design

The existing battery settings had a boolean **Limit to 20 FPS** switch. The design question was how to add a smoother middle option without breaking the existing native protocol or saved settings.

The design note considered two protocol options:

1. **Option A — extend the payload:** use a two-digit FPS field:
   ```text
   B3|lowRes|fpsMode|minimalGraphics|blackScreen|noWorld
   ```
   where `fpsMode` is `00`, `20`, or `45`.

2. **Option B — keep the payload short:** use one digit to represent the mode.

Option A was chosen because it is explicit and leaves room for future frame-rate values. The old 12-character boolean payload was retained as a compatibility input rather than replaced immediately.

The same design note contained a separate optimization backlog: overlay caching, reduced polling, theme caching, simplified Acrylic, list virtualization, per-encounter FPS limits, LOD/texture/particle reductions, post-processing bypasses, request batching, and memory/GC optimizations. Those are design ideas, not all implemented features.

### Implemented design

The first implementation changed the setting, persistence, protocol, and native handling together:

- Replaced the boolean UI with a cycle selector for **Unlimited**, **20 FPS**, and **45 FPS**.
- Replaced the boolean Java setting with `batteryFpsTarget`:
  - `0` = unlimited/no forced target.
  - `20` = battery-saver target.
  - `45` = smooth middle-ground target.
- Added migration for the old saved `batteryFps20` boolean: old enabled state becomes `20`; otherwise the target becomes `0`.
- Changed the native battery configuration to the 13-character form:
  ```text
  B3|lowRes|ff|minimalGraphics|blackScreen|noWorld
  ```
  where `ff` is `00`, `20`, or `45`.
- Kept native support for the legacy 12-character form.
- Updated native frame-rate handling so positive selections are exact requested targets, while zero does not force a frame-rate cap.
- Preserved the existing behavior of remembering and restoring game graphics values when settings are turned off, become stale, or the module stops.
- Added battery wire-format and frame-rate regression coverage.

The battery configuration continues to use its existing transport string slot; the Rare Candy additions were separate transport changes.

### Follow-up: 60 FPS

- The selector now cycles **Unlimited → 20 FPS → 45 FPS → 60 FPS → Unlimited**. The 60 FPS option requests an exact target; it can raise a lower game default or lower a higher one, and actual rendering still depends on the device and game.
- The new target is saved as `batteryFpsTarget=60`, accepted in settings backups, and encoded as `60` in the same 13-character payload. The legacy 12-character input and old `batteryFps20` boolean remain supported; an explicit Unlimited choice takes precedence over the old boolean.
- The in-app search catalogue and website guide describe all four options. The broader optimization ideas remain a backlog, not completed behavior.

## Design and validation boundary

The design notes and this first-reiteration overview describe the intended behavior and the implementation work. Device-free tests and native fixtures do not by themselves prove live nycpokemap behavior, physical-phone rendering, or every gameplay callback on a real device. Those remain focused device-validation items rather than claims made by this design set.
