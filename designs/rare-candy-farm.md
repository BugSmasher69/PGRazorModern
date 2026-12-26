# Rare Candy Farm — Feature Design

## Overview
Fetches Rare Candy field research quests from nycpokemap.com and displays them
in a list inside PGRazor. Users can tap a quest to teleport/walk to that PokéStop
and complete the task. The list auto-refreshes every 60 seconds.

---

## 1. Data Source

### API Endpoint
```
GET https://nycpokemap.com/quests.php
```

### Query Parameters
| Param | Value | Purpose |
|-------|-------|---------|
| `quests[]` | `2,0,1301` | Filter: item category 2, sub-id 0, Rare Candy item id 1301 |
| `time` | epoch ms | Cache-buster (current timestamp) |

Full URL:
```
https://nycpokemap.com/quests.php?quests[]=2,0,1301&time={epochMs}
```

### Response Schema
```json
{
  "quests": [
    {
      "name": "Edgemere Playground",       // PokéStop name
      "lat": 40.722364,                    // Latitude
      "lng": -73.672348,                   // Longitude
      "rewards_string": "3 Rare Candies",  // Human-readable reward
      "conditions_string": "Power up Pokémon 15 times",  // Task description
      "image": "quest_item_1301",          // Reward icon filename
      "rewards_types": "2",                // 2 = item
      "rewards_amounts": "3",              // Quantity
      "rewards_ids": "1301"                // Rare Candy item ID
    }
  ],
  "meta": {
    "time": 1798131230                     // Server timestamp
  },
  "filters": { ... }                       // Available filter options
}
```

### Headers Required
```
User-Agent: PGRazor/{version}
Referer: https://nycpokemap.com/
```

### Constraints
- nycpokemap is NYC-specific (only NYC PokéStops are returned)
- Data resets daily with the game's quest reset
- Should respect rate limits (1 req/min is safe)

---

## 2. New Files (Java)

### `RareCandyClient.java`
HTTPS client (follows `LiveFeedClient` pattern).
- `fetch()` — synchronous GET to the quests.php endpoint, returns `RareCandyData.Snapshot`
- Single-thread `ExecutorService` for background calls
- 10s connect / 15s read timeouts
- `cancel()` aborts in-flight request
- Parses JSON into typed model
- No credentials sent; no game session activated

### `RareCandyData.java`
Immutable data model (follows `LiveFeedData` pattern).
```java
public final class RareCandyData {
    public static final int MAX_ENTRIES = 500;
    public static final int REFRESH_SECONDS = 60;

    public static final class Entry {
        public final String stopName;       // PokéStop name
        public final double lat, lng;       // Coordinates
        public final String task;           // "Power up Pokémon 15 times"
        public final String rewardText;     // "3 Rare Candies"
        public final int candyAmount;       // 1 or 3
        public final long fetchedAt;        // fetch timestamp (ms)
    }

    public static final class Snapshot {
        public final List<Entry> entries;   // immutable, bounded
        public final long serverTime;       // meta.time
        public final long fetchedAt;        // client timestamp
    }

    public static Snapshot parse(String json, long fetchedAt) throws JSONException { ... }
}
```

### `RareCandyPreferences.java`
Persisted settings (follows `AutoRaidPreferences` / `ResearchPreferences` pattern).
```java
// Keys stored via Control's Properties read/write
boolean enabled()           // Feature toggle (off by default)
void setEnabled(boolean)

// Read/write integrated into Control.read() / Control.write()
void read(Properties p)
void write(Properties p)
```

### `RareCandyDialog.java`
Quest list UI (follows `LiveFeedDialog` / `AutoRaidDialog` pattern).
- Full-screen themed dialog
- Feature toggle switch at top
- Scrollable list of quest entries below
- Auto-refresh every 60 seconds while dialog is open
- Each row shows: stop name, task, reward amount, distance from current position
- Tap action: context menu with Walk / Teleport / Copy coords
- "Last updated: Xs ago" timestamp
- Error/empty state handling
- Bound to `DialogLifecycle` for cleanup on dismiss

---

## 3. Settings Integration

### Where It Goes
Inside **Settings → Automation** page (`buildAutomationPage()` in `SettingsPanel.java`).

Currently the Automation page has:
```
One-shot tasks:
  EZ Button Dailies, Shiny Sniper, Shiny Scanner, Auto-Raid, Auto Rocket,
  Auto Max, Auto Gym, PokéStop Tour, Remote Gym Feeding, Send & Open Gifts,
  Friends, Trade, Mass Evolve

Field research:
  Research
```

**New addition** — add a "Rare Candy" group after "Field research":
```
One-shot tasks:
  ... (existing)

Field research:
  Research
  Rare Candy           ← NEW: opens RareCandyDialog
```

The `Rare Candy` row is a `launch()` row (not `travel()`) because the dialog
itself doesn't move the player — Walk/Teleport happen inside the dialog per-entry.

### Feature Toggle
Inside `RareCandyDialog`, a `CheckBox` or `Switch` at the top:
```
[x] Enable Rare Candy farm
    Fetches rare candy quests from nycpokemap.com and shows them below.
    Refreshes every 60 seconds.
```

When **off**: list is hidden, no fetching happens.
When **on**: list is visible, background fetch starts immediately.

---

## 4. Quest List Display

### Row Layout (per quest entry)
```
┌─────────────────────────────────────────────┐
│ 🍬×3   Power up Pokémon 15 times            │
│        Edgemere Playground                  │
│        2.4 km · Tap for actions             │
└─────────────────────────────────────────────┘
```

- Left: Rare Candy icon + amount (×1 or ×3)
- Center: task description first as the primary instruction, followed by the PokéStop name
  and distance as smaller secondary details
- Cards have a 12 dp vertical gap so adjacent quests do not touch
- Tap: opens action menu (Walk / Teleport / Copy coords)
- The detail dialog uses the same task-first hierarchy

### Status Bar
```
Last updated: 12s ago · 34 quests found
```

### States
- **Fetching**: spinner + "Loading quests..."
- **Empty**: "No rare candy quests available right now."
- **Error**: "Could not reach nycpokemap.com. Retrying in 60s."
- **Disabled**: "Enable Rare Candy farm to see quests."

---

## 5. Navigation Actions (per quest)

When the user taps a quest row, show a small action sheet:

| Action | What it does | Reuses |
|--------|-------------|--------|
| **Walk** | Sets engine destination, starts walking | `Control.engine` + `MotionEngine` (same as Auto-Walk) |
| **Teleport** | Sets engine lat/lng instantly | `Control.setLocationSpoofing(true)` + coordinate delivery |
| **Copy coords** | Copies `lat,lng` to clipboard | `CoordinateClipboard` |

This mirrors how `LiveFeedDialog` handles Map/Walk/Teleport per entry.

---

## 6. Connection to Existing Features

| Existing Feature | How Rare Candy connects |
|-----------------|------------------------|
| `Control.engine` | Provides current position for distance calc; receives walk/teleport targets |
| `Cooldown` | After teleport/spin, cooldown timer shown (existing feature) |
| `ResearchSettings` | Separate: Research auto-claims tasks; Rare Candy *finds* them externally |
| `AutoWalkPlanner` | Could be extended: batch "walk to all rare candy stops" as a GPX route |
| `GpxRoute` / `GpxStore` | Could save rare candy stops as a GPX route for later |
| `LiveFeedClient` | Same HTTPS pattern, same threading model, same dialog lifecycle |
| `LiveFeedData` | Same immutable data model pattern |
| `DialogLifecycle` | Same cleanup-on-dismiss pattern |
| `Theme` / `SettingsUi` | Same themed dialog styling |

---

## 7. Threading & Lifecycle

```
┌────────────────────────────────────────────────────────┐
│                    RareCandyDialog                      │
│                                                        │
│  ┌──────────┐    fetch()     ┌──────────────────┐     │
│  │  UI Thread│──────────────→│ Single-thread    │     │
│  │  (main)   │               │ ExecutorService  │     │
│  │           │←──────────────│ (background)     │     │
│  └──────────┘    Snapshot    └──────────────────┘     │
│                                                        │
│  Handler.postDelayed(refresh, 60_000)  ← polling loop │
│  DialogLifecycle.bind → cleanup on dismiss             │
│  Epoch counter → rejects stale responses               │
└────────────────────────────────────────────────────────┘
```

- All network I/O on a background thread (never main)
- Epoch counter discards responses from superseded requests
- `DialogLifecycle.bind` tears down timers + executor on dismiss
- Handler-based 60s polling (same pattern as `AutomationPanel.showIncense`)

---

## 8. Error Handling

| Scenario | Behavior |
|----------|----------|
| Network failure | Show error toast, retry in 60s |
| Empty response | "No rare candy quests available" |
| Invalid JSON | Log + show error, retry in 60s |
| Feature off + dialog open | Show disabled state, no network calls |
| Quest disappears between refreshes | Remove from list silently |
| Location spoofing off | Walk/Teleport actions grayed out |

---

## 9. File Summary (what gets created/modified)

### New Files
| File | Purpose | Lines (est.) |
|------|---------|-------------|
| `RareCandyClient.java` | HTTPS client | ~120 |
| `RareCandyData.java` | Data model + parser | ~100 |
| `RareCandyPreferences.java` | Persisted settings | ~60 |
| `RareCandyDialog.java` | Quest list UI | ~300 |

### Modified Files
| File | Change |
|------|--------|
| `SettingsPanel.java` | Add "Rare Candy" row in `buildAutomationPage()` |
| `Control.java` | Add `rareCandyEnabled()` getter + wire `read()`/`write()` |

---

## 10. Future Extensions (out of scope for v1)

- **Multi-city support**: Add sgpokemap, vanpokemap, etc. as alternative sources
- **Auto-route generation**: Batch-teleport to all rare candy stops in optimized order
- **Notification**: Alert when new rare candy quests appear
- **Task filtering**: Filter by task type ("Catch 25 Pokémon", "Hatch 2 Eggs", etc.)
- **XL Candy**: Extend to also show XL candy quests (different filter)
- **GPX export**: Save filtered quests as a GPX route file
