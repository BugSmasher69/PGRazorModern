package dev.pgrazor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The Rare Candy farm's own state machine. It is deliberately independent of Android and of the
 * singleton Autopilot: the host supplies movement and one typed native-target operation, while this
 * class owns quest order, travel, one pending spin, retries and stale-result protection.
 *
 * <p>A quest is completed only after a successful spin of that quest's stop. Failed, rejected and
 * timed-out requests retry the same stop; they never fall through to another stop. A refreshed quest
 * list can add new work or remove an unfinished quest, but cannot validate an old native result.</p>
 */
public final class RareCandyController {
    public enum Travel { WALK, TELEPORT }
    public enum Phase { IDLE, TRAVELING, READY, SPINNING, NEXT, COMPLETE, STOPPED, ERROR }

    public static final int SORT_NEAREST = 0;
    public static final int SORT_CANDY = 1;
    public static final int SORT_NAME = 2;
    public static final double ARRIVAL_METERS = 35.0;
    public static final long TRAVEL_SETTLE_MS = 1200;
    public static final long NEXT_STOP_DELAY_MS = 1200;
    public static final long RETRY_DELAY_MS = 2500;

    /** Host operations. Native target arming is a request to the separate Rare Candy native path. */
    public interface Backend {
        boolean canTravel();
        double latitude();
        double longitude();
        boolean walking();
        void walkTo(double latitude, double longitude);
        void teleport(double latitude, double longitude);
        void stopTravel();
        void stopAutopilot();
        void setNativeTarget(String fortId, double latitude, double longitude,
                             boolean active, long generation);
    }

    public interface Clock { long now(); }
    public interface Listener { void changed(); }

    private final Backend backend;
    private final Clock clock;
    private final Object lock = new Object();
    private Listener listener = () -> { };

    private List<RareCandyData.Entry> quests = new ArrayList<>();
    private List<RareCandyData.Entry> ordered = new ArrayList<>();
    private final Set<String> completed = new HashSet<>();
    private RareCandyData.Entry current;
    private String currentKey = "";
    private String preferredKey = "";
    private Phase phase = Phase.IDLE;
    private String status = "Rare Candy is off.";
    private boolean enabled, running;
    private boolean loop = true;
    private Travel travel = Travel.WALK;
    private int sortMode = SORT_NEAREST;
    private long generation, targetGeneration, phaseAt, nextAt;
    private boolean nativeSpinRequested;

    public RareCandyController(Backend backend) {
        this(backend, System::currentTimeMillis);
    }

    public RareCandyController(Backend backend, Clock clock) {
        if (backend == null || clock == null) throw new IllegalArgumentException("Rare Candy dependencies are required");
        this.backend = backend;
        this.clock = clock;
    }

    public void setListener(Listener value) {
        synchronized (lock) { listener = value == null ? () -> { } : value; }
    }

    private void changed() {
        try { listener.changed(); } catch (RuntimeException ignored) { }
    }

    private static String key(RareCandyData.Entry entry) {
        if (entry == null) return "";
        if (entry.fortId != null && !entry.fortId.isEmpty()) return "id:" + entry.fortId;
        // The feed does not always provide a FortId. Include task and coordinates so a refreshed
        // task at the same stop is new work, while two same-named stops are not conflated.
        return "point:" + String.valueOf(entry.stopName) + "\u0000" + String.valueOf(entry.task) + "\u0000"
            + Double.toString(entry.lat) + "\u0000" + Double.toString(entry.lng);
    }

    private static boolean sameTarget(RareCandyData.Entry a, RareCandyData.Entry b) {
        if (a == null || b == null) return false;
        return String.valueOf(a.fortId).equals(String.valueOf(b.fortId))
            && Double.compare(a.lat, b.lat) == 0 && Double.compare(a.lng, b.lng) == 0;
    }

    private double distanceMeters(RareCandyData.Entry entry) {
        double lat = backend.latitude(), lon = backend.longitude();
        if (!Double.isFinite(lat) || !Double.isFinite(lon)) return Double.NaN;
        double km = RareCandyData.distanceKm(lat, lon, entry.lat, entry.lng);
        // NaN is the invalid-location sentinel. Double.MAX_VALUE is finite and would bypass the
        // callers' fail-closed checks, incorrectly treating a lost fix as a very distant stop.
        return Double.isFinite(km) ? km * 1000.0 : Double.NaN;
    }

    private static String displayName(RareCandyData.Entry entry) {
        return entry == null || entry.stopName == null || entry.stopName.isEmpty()
            ? "the PokéStop" : entry.stopName;
    }

    private static String safeText(String value) { return value == null ? "" : value; }

    /** The same immutable ordering for the farm and the dialog; never sorts the feed snapshot in place. */
    public static List<RareCandyData.Entry> sortQuests(List<RareCandyData.Entry> entries, int sortMode,
                                                       double latitude, double longitude) {
        List<RareCandyData.Entry> sorted = new ArrayList<>(entries);
        boolean located = Double.isFinite(latitude) && Double.isFinite(longitude);
        final Comparator<RareCandyData.Entry> byDistance = (a, b) -> {
            double da = located ? RareCandyData.distanceKm(latitude, longitude, a.lat, a.lng) : Double.NaN;
            double db = located ? RareCandyData.distanceKm(latitude, longitude, b.lat, b.lng) : Double.NaN;
            int c = Double.compare(da, db);
            if (c != 0) return c;
            c = safeText(a.stopName).compareToIgnoreCase(safeText(b.stopName));
            return c != 0 ? c : safeText(a.task).compareToIgnoreCase(safeText(b.task));
        };
        if (sortMode == SORT_CANDY) {
            sorted.sort((a, b) -> {
                int c = Integer.compare(b.candyAmount, a.candyAmount);
                return c != 0 ? c : byDistance.compare(a, b);
            });
        } else if (sortMode == SORT_NAME) {
            sorted.sort((a, b) -> {
                int c = safeText(a.stopName).compareToIgnoreCase(safeText(b.stopName));
                return c != 0 ? c : byDistance.compare(a, b);
            });
        } else if (located) {
            sorted.sort(byDistance);
        } else {
            sorted.sort((a, b) -> safeText(a.stopName).compareToIgnoreCase(safeText(b.stopName)));
        }
        return Collections.unmodifiableList(sorted);
    }

    private void rebuildOrderedLocked() {
        ordered = sortQuests(quests, sortMode, backend.latitude(), backend.longitude());
    }

    private boolean hasUncompletedLocked() {
        for (RareCandyData.Entry entry : ordered) if (!completed.contains(key(entry))) return true;
        return false;
    }

    private void setStatusLocked(String value) { status = value == null ? "" : value; }

    /** Revokes the native target and invalidates every result from the old generation. */
    private void revokeNativeLocked() {
        long old = targetGeneration;
        nativeSpinRequested = false;
        try {
            backend.setNativeTarget(current == null ? "" : current.fortId,
                current == null ? 0 : current.lat, current == null ? 0 : current.lng,
                false, old);
        } catch (RuntimeException ignored) { }
        generation++;
        targetGeneration = generation;
    }

    private void stopLocked(String message) {
        // Stopping an already-idle farm must be a no-op for other automation. In particular,
        // background suspend uses this hook even when Rare Candy was never started; stopping VGP
        // here would erase the foreground/background reason before VgpController records it.
        boolean owned = running || current != null || nativeSpinRequested ||
            phase == Phase.TRAVELING || phase == Phase.READY || phase == Phase.SPINNING || phase == Phase.NEXT;
        running = false;
        preferredKey = "";
        current = null;
        currentKey = "";
        revokeNativeLocked();
        phase = enabled ? Phase.STOPPED : Phase.IDLE;
        setStatusLocked(message);
        if (owned) {
            try { backend.stopTravel(); } catch (RuntimeException ignored) { }
            try { backend.stopAutopilot(); } catch (RuntimeException ignored) { }
        }
        changed();
    }

    public void setEnabled(boolean on) {
        synchronized (lock) {
            enabled = on;
            if (!on) {
                stopLocked("Rare Candy is off.");
            } else {
                // Enabling the preference only arms fetching/UI. It is not farm ownership: Start
                // performs the explicit Autopilot revocation after validating travel and quests.
                // In particular, restoring a saved preference must not switch off VGP by itself.
                if (!running) {
                    phase = Phase.IDLE;
                    setStatusLocked(quests.isEmpty() ? "Rare Candy enabled. Waiting for quests." : "Rare Candy enabled. Press Start.");
                }
                changed();
            }
        }
    }

    public boolean enabled() { synchronized (lock) { return enabled; } }
    public boolean running() { synchronized (lock) { return running; } }
    public Phase phase() { synchronized (lock) { return phase; } }
    public String status() { synchronized (lock) { return status; } }
    public Travel travel() { synchronized (lock) { return travel; } }
    public boolean loop() { synchronized (lock) { return loop; } }
    public int sortMode() { synchronized (lock) { return sortMode; } }
    public long generation() { synchronized (lock) { return targetGeneration; } }
    public RareCandyData.Entry current() { synchronized (lock) { return current; } }
    public int completedCount() { synchronized (lock) { return completed.size(); } }

    public List<RareCandyData.Entry> quests() {
        synchronized (lock) { return Collections.unmodifiableList(new ArrayList<>(ordered)); }
    }

    /** The quest a subsequent Start would select, without changing travel or native state. */
    public RareCandyData.Entry nextQuest() {
        synchronized (lock) {
            if (running) return current;
            rebuildOrderedLocked();
            if (!preferredKey.isEmpty()) {
                for (RareCandyData.Entry entry : ordered) {
                    if (key(entry).equals(preferredKey) && !completed.contains(key(entry))) return entry;
                }
            }
            for (RareCandyData.Entry entry : ordered) {
                if (!completed.contains(key(entry))) return entry;
            }
            return loop && !ordered.isEmpty() ? ordered.get(0) : null;
        }
    }

    public void setTravel(Travel value) {
        if (value == null) return;
        synchronized (lock) {
            if (running) return; // never change transport underneath an active quest
            travel = value;
            setStatusLocked(enabled ? "Travel: " + (value == Travel.WALK ? "Walk (default)" : "Teleport (confirmation required)") : "Rare Candy is off.");
            changed();
        }
    }

    public void setLoop(boolean value) {
        synchronized (lock) { loop = value; changed(); }
    }

    public void setSortMode(int value) {
        if (value < SORT_NEAREST || value > SORT_NAME) return;
        synchronized (lock) {
            if (running) return;
            sortMode = value;
            rebuildOrderedLocked();
            changed();
        }
    }

    public int nextSortMode() { synchronized (lock) { return (sortMode + 1) % 3; } }

    /** Replaces the quest list without resetting an active spin. */
    public void updateSnapshot(RareCandyData.Snapshot snapshot) {
        if (snapshot == null) return;
        synchronized (lock) {
            long now = clock.now();
            quests = new ArrayList<>(snapshot.entries);
            String oldKey = currentKey;
            RareCandyData.Entry previous = current;
            rebuildOrderedLocked();
            RareCandyData.Entry refreshed = null;
            if (previous != null) {
                for (RareCandyData.Entry entry : quests) {
                    if (key(entry).equals(oldKey)) { refreshed = entry; break; }
                }
            }
            if (running && previous != null) {
                if (refreshed == null) {
                    // The old quest disappeared. Never spin its old coordinates or accept its result.
                    // Stop an old walk now rather than waiting for the next selection tick; if the
                    // feed is empty there may never be a next tick that replaces that destination.
                    revokeNativeLocked();
                    current = null;
                    currentKey = "";
                    phase = quests.isEmpty() ? Phase.COMPLETE : Phase.NEXT;
                    nextAt = now;
                    try { backend.stopTravel(); } catch (RuntimeException ignored) { }
                    setStatusLocked(quests.isEmpty()
                        ? "No Rare Candy quests available; waiting for a refresh."
                        : "Quest list refreshed; choosing the next stop.");
                } else if (!sameTarget(previous, refreshed)) {
                    // A FortId can stay stable while feed coordinates are corrected. Whether or not
                    // a request is in flight, the old destination and its travel must be invalidated:
                    // continuing the old walk cannot safely reach the corrected point. The next tick
                    // selects a fresh target and starts a fresh travel generation.
                    revokeNativeLocked();
                    current = null;
                    currentKey = "";
                    phase = Phase.NEXT;
                    nextAt = now;
                    try { backend.stopTravel(); } catch (RuntimeException ignored) { }
                    setStatusLocked("Quest coordinates changed; restarting this stop safely.");
                } else {
                    current = refreshed;
                    currentKey = oldKey;
                }
            } else if (running && current == null && (phase == Phase.COMPLETE || phase == Phase.NEXT || phase == Phase.IDLE)) {
                if (quests.isEmpty()) {
                    revokeNativeLocked();
                    phase = Phase.COMPLETE;
                    setStatusLocked("No Rare Candy quests available; waiting for a refresh.");
                } else selectNextLocked(now);
            }
            changed();
        }
    }

    /** Starts walking by default. Teleport requires an explicit confirmation flag. */
    public void start() { start(Travel.WALK, false); }

    public void start(Travel requestedTravel) { start(requestedTravel, false); }

    public void start(Travel requestedTravel, boolean teleportConfirmed) {
        startInternal(requestedTravel, teleportConfirmed, "");
    }

    private void startInternal(Travel requestedTravel, boolean teleportConfirmed, String preferred) {
        synchronized (lock) {
            Travel nextTravel = requestedTravel == null ? travel : requestedTravel;
            if (!enabled) { setStatusLocked("Enable Rare Candy farm first."); changed(); return; }
            if (nextTravel == Travel.TELEPORT && !teleportConfirmed) {
                setStatusLocked("Teleport requires confirmation; walking remains the default.");
                changed(); return;
            }
            if (running && nextTravel != travel) {
                setStatusLocked("Stop the farm before changing travel.");
                changed(); return;
            }
            // Do not mutate the active transport before validation: a rejected Teleport start must
            // not silently change an already-running Walk session underneath its current quest.
            travel = nextTravel;
            if (!backend.canTravel()) { setStatusLocked("Turn on Location spoofing and connect the game first."); changed(); return; }
            if (quests.isEmpty()) { setStatusLocked("No Rare Candy quests are loaded yet."); changed(); return; }
            try { backend.stopAutopilot(); } catch (RuntimeException ignored) { }
            // Starting at another quest during an active farm is a new ownership generation. Revoke
            // the old target and stop its travel before clearing the old current quest.
            if (running || current != null || nativeSpinRequested) {
                revokeNativeLocked();
                try { backend.stopTravel(); } catch (RuntimeException ignored) { }
            }
            running = true;
            current = null;
            currentKey = "";
            preferredKey = preferred;
            phase = Phase.IDLE;
            rebuildOrderedLocked();
            selectNextLocked(clock.now());
            changed();
        }
    }

    /** Starts at a tapped quest, then continues through the remaining loaded quests. */
    public void startAt(RareCandyData.Entry entry, Travel requestedTravel, boolean teleportConfirmed) {
        if (entry == null) return;
        synchronized (lock) {
            String wanted = key(entry);
            RareCandyData.Entry selected = null;
            for (RareCandyData.Entry candidate : quests) {
                if (key(candidate).equals(wanted)) { selected = candidate; break; }
            }
            if (selected == null) { setStatusLocked("Refresh the quest list before starting this stop."); changed(); return; }
            // Use the freshly fetched entry, not a potentially stale object from an old dialog.
            completed.remove(wanted);
            startInternal(requestedTravel, teleportConfirmed, wanted);
        }
    }

    /** Explicitly restarts the loaded list, including quests already spun in this session. */
    public void restart() {
        synchronized (lock) { completed.clear(); start(travel, travel == Travel.TELEPORT); }
    }

    private void selectNextLocked(long now) {
        if (!running) return;
        rebuildOrderedLocked();
        RareCandyData.Entry next = null;
        if (!preferredKey.isEmpty()) {
            for (RareCandyData.Entry entry : ordered) {
                if (key(entry).equals(preferredKey) && !completed.contains(key(entry))) { next = entry; break; }
            }
            preferredKey = "";
        }
        if (next == null) {
            for (RareCandyData.Entry entry : ordered) {
                if (!completed.contains(key(entry))) { next = entry; break; }
            }
        }
        if (next == null) {
            if (loop && !ordered.isEmpty()) {
                completed.clear();
                next = ordered.get(0);
            } else {
                current = null;
                currentKey = "";
                revokeNativeLocked();
                // No destination remains, so do not leave a skipped or removed quest's walk active
                // while the controller waits for a future refresh.
                try { backend.stopTravel(); } catch (RuntimeException ignored) { }
                phase = Phase.COMPLETE;
                setStatusLocked("All loaded quests are done. New quests will continue when refreshed; press Stop to end.");
                changed();
                return;
            }
        }
        // A normal transition can arrive with the previous quest still recorded (NEXT after a retry
        // or a refresh). Invalidate it before publishing the new target.
        if (current != null || nativeSpinRequested) revokeNativeLocked();
        current = next;
        currentKey = key(next);
        generation++;
        targetGeneration = generation;
        nativeSpinRequested = false;
        phaseAt = now;
        nextAt = now + TRAVEL_SETTLE_MS;
        try {
            backend.setNativeTarget(current.fortId, current.lat, current.lng, false, targetGeneration);
        } catch (RuntimeException error) {
            failLocked("Could not arm the Rare Candy target. Press Stop and try again.");
            return;
        }
        double distance = distanceMeters(current);
        if (!Double.isFinite(distance)) { failLocked("Current location is unavailable; no stop was spun."); return; }
        try {
            if (travel == Travel.TELEPORT) {
                if (distance > 2.0) backend.teleport(current.lat, current.lng);
                phase = Phase.TRAVELING;
                setStatusLocked("Teleporting to " + displayName(current) + ".");
            } else if (distance <= ARRIVAL_METERS) {
                phase = Phase.READY;
                nextAt = now + 800;
                setStatusLocked("At " + displayName(current) + ". Waiting for the game.");
            } else {
                backend.walkTo(current.lat, current.lng);
                phase = Phase.TRAVELING;
                setStatusLocked("Walking to " + displayName(current) + " (spin only at this stop).");
            }
        } catch (RuntimeException error) {
            failLocked("Travel could not start. Press Stop and try again.");
            return;
        }
        changed();
    }

    private void failLocked(String message) {
        revokeNativeLocked();
        running = false;
        preferredKey = "";
        phase = Phase.ERROR;
        setStatusLocked(message);
        try { backend.stopTravel(); } catch (RuntimeException ignored) { }
        changed();
    }

    /** Called by the host heartbeat. It never issues a second spin for the same target. */
    public void tick() { tick(clock.now()); }

    public void tick(long now) {
        synchronized (lock) {
            if (!running) return;
            if (phase == Phase.NEXT) {
                if (now >= nextAt) selectNextLocked(now);
                return;
            }
            if (phase == Phase.COMPLETE) {
                if (quests.isEmpty()) return;
                if (hasUncompletedLocked()) selectNextLocked(now);
                return;
            }
            if (current == null) {
                if (phase == Phase.IDLE && !quests.isEmpty()) selectNextLocked(now);
                return;
            }
            if (phase == Phase.ERROR || phase == Phase.STOPPED) return;
            if (!backend.canTravel()) {
                // A lost location lease must not leave a spin running unattended.
                failLocked("Location connection lost; Rare Candy stopped safely. Press Start to resume.");
                return;
            }
            double distance = distanceMeters(current);
            if (!Double.isFinite(distance)) { failLocked("Current location is unavailable; Rare Candy stopped safely."); return; }
            if (phase == Phase.TRAVELING) {
                if (travel == Travel.WALK && !backend.walking() && distance > ARRIVAL_METERS) {
                    failLocked("Walk stopped away from " + displayName(current) + ". Press Start to resume or Stop.");
                    return;
                }
                // A walking route is not settled just because the fix is within the spin radius:
                // MotionEngine remains walking until it reaches the exact destination. Wait for
                // that arrival before arming FortSearch; teleport additionally needs its settle delay.
                boolean settled = !backend.walking()
                    && (travel == Travel.WALK || now - phaseAt >= TRAVEL_SETTLE_MS);
                if (distance <= ARRIVAL_METERS && settled) {
                    phase = Phase.READY;
                    nextAt = now + (travel == Travel.WALK ? 800 : 0);
                    setStatusLocked("At " + displayName(current) + ". Waiting to spin only this stop.");
                    changed();
                }
                return;
            }
            if (phase == Phase.READY) {
                if (distance > ARRIVAL_METERS) {
                    revokeNativeLocked();
                    phase = Phase.TRAVELING;
                    phaseAt = now;
                    try {
                        if (travel == Travel.WALK) backend.walkTo(current.lat, current.lng);
                        else backend.teleport(current.lat, current.lng);
                    } catch (RuntimeException error) {
                        failLocked("Travel could not restart. No stop was spun.");
                        return;
                    }
                    setStatusLocked("Moving back to " + displayName(current) + ".");
                    changed();
                    return;
                }
                if (backend.walking()) {
                    // Do not let a route that outlived the arrival transition carry the player away
                    // while the farm is armed. Stop it and re-enter the travelling state; the next
                    // arrival transition can then publish READY without an active walk.
                    try { backend.stopTravel(); } catch (RuntimeException error) {
                        failLocked("Could not stop travel before spinning. Press Start to resume.");
                        return;
                    }
                    phase = Phase.TRAVELING;
                    phaseAt = now;
                    nextAt = now + TRAVEL_SETTLE_MS;
                    setStatusLocked("Stopped within range of " + displayName(current) + ". Waiting to settle.");
                    changed();
                    return;
                }
                if (now < nextAt || nativeSpinRequested) return;
                RareCandyData.Entry expected = current;
                long expectedGeneration = targetGeneration;
                nativeSpinRequested = true;
                try {
                    backend.setNativeTarget(current.fortId, current.lat, current.lng, true, expectedGeneration);
                    // A synchronous test/host callback may already have resolved the request. Do not
                    // overwrite that newer state with the old READY phase.
                    if (running && current == expected && targetGeneration == expectedGeneration && phase == Phase.READY) {
                        phase = Phase.SPINNING;
                        setStatusLocked("Spinning only " + displayName(current) + ".");
                    }
                    changed();
                } catch (RuntimeException error) {
                    nativeSpinRequested = false;
                    failLocked("The native Rare Candy controller is unavailable. No other stop was spun.");
                }
            }
        }
    }

    /** Retry the same quest with a new native generation; no result from the old request can land. */
    private void retryLocked(String message, long now) {
        revokeNativeLocked();
        phase = Phase.READY;
        nextAt = now + RETRY_DELAY_MS;
        setStatusLocked(message);
        changed();
    }

    /**
     * Accepts a typed native event. Statuses are waiting, spinning, spun, spin-failed, rejected,
     * timeout, target-not-found, error, off, target-ambiguous, or target-mismatch.
     */
    public boolean nativeEvent(String nativeStatus, long eventGeneration, boolean success, String detail) {
        return nativeEvent(nativeStatus, eventGeneration, success, detail, clock.now());
    }

    public boolean nativeEvent(String nativeStatus, long eventGeneration, boolean success, String detail, long now) {
        synchronized (lock) {
            if (!running || current == null || eventGeneration != targetGeneration || !nativeSpinRequested) {
                // A result is meaningful only for the request that Java actually armed. In
                // particular, an OFF notification caused by our own revoke must not stop a retry.
                return false;
            }
            String value = nativeStatus == null ? "" : nativeStatus;
            if ("spinning".equals(value)) {
                nativeSpinRequested = true;
                phase = Phase.SPINNING;
                setStatusLocked("Spinning only " + displayName(current) + ".");
            } else if ("spun".equals(value) && success) {
                completed.add(currentKey);
                String name = displayName(current);
                revokeNativeLocked();
                current = null;
                currentKey = "";
                phase = Phase.NEXT;
                nextAt = now + NEXT_STOP_DELAY_MS;
                setStatusLocked("Spun " + name + "; moving to the next quest.");
            } else if ("spun".equals(value) || "spin-failed".equals(value)
                    || "rejected".equals(value) || "timeout".equals(value)) {
                // A stop is complete only after a successful spin. Retry this same stop instead of
                // silently skipping it or spinning a different nearby PokéStop.
                retryLocked("Spin unsuccessful at " + displayName(current) + "; retrying the same stop.", now);
            } else if ("target-not-found".equals(value)) {
                retryLocked("Waiting for " + displayName(current) + " to load; no other stop will be spun.", now);
            } else if ("target-ambiguous".equals(value) || "target-mismatch".equals(value)) {
                failLocked("Rare Candy target identity was not unique or did not match; no stop was spun.");
            } else if ("waiting".equals(value)) {
                setStatusLocked("Waiting for " + displayName(current) + "; no other stop will be spun.");
            } else if ("off".equals(value)) {
                failLocked("The native Rare Candy target was revoked; press Start to resume safely.");
            } else if ("error".equals(value)) {
                failLocked("Rare Candy native error" + (detail == null || detail.isEmpty() ? "." : ": " + detail));
            } else return false;
            changed();
            return true;
        }
    }

    /** Skips a waiting/travelling quest without spinning it. An in-flight spin must resolve first. */
    public boolean skip() {
        synchronized (lock) {
            if (!running || current == null || phase == Phase.SPINNING || nativeSpinRequested) return false;
            completed.add(currentKey);
            String name = displayName(current);
            revokeNativeLocked();
            current = null;
            currentKey = "";
            phase = Phase.NEXT;
            nextAt = clock.now();
            // READY can briefly outlive a walking route (the arrival transition and the route
            // heartbeat are separate). Skip must cancel that route too, not just Phase.TRAVELING.
            // nativeSpinRequested was checked above, so this cannot abandon an in-flight spin.
            try { backend.stopTravel(); } catch (RuntimeException ignored) { }
            setStatusLocked("Skipped " + name + " without spinning it.");
            changed();
            return true;
        }
    }

    /** Stops travel and native arming, but leaves the enable preference and fetched list intact. */
    public void stop() {
        synchronized (lock) { stopLocked("Rare Candy stopped. Press Start to resume."); }
    }
}
