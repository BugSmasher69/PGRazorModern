package dev.pgrazor;

import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Process-wide Rare Candy preferences and quest fetcher. The dialog is only a view: fetching also
 * continues while the farm is running with its dialog closed, so refreshed quests reach the separate
 * controller. Network work is serialized on one daemon thread and every response carries an epoch.
 */
public final class RareCandy {
    private RareCandy() {}

    public interface Listener { void changed(); }

    private static final RareCandyPreferences preferences = new RareCandyPreferences();
    private static final RareCandyClient client = new RareCandyClient();
    private static final Object lock = new Object();
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "rare-candy-fetch");
        thread.setDaemon(true);
        return thread;
    });

    private static RareCandyData.Snapshot snapshot;
    private static String error = "";
    private static boolean fetching;
    private static long epoch, nextFetchAt;

    public static void read(Properties p) { preferences.read(p); }
    public static void write(Properties p) { preferences.write(p); }
    public static boolean enabled() { return preferences.enabled(); }

    public static void setEnabled(boolean on) {
        preferences.setEnabled(on);
        Control.saveSettings();
        // This is intentionally in the facade as well as the dialog: every caller gets the same
        // Autopilot revocation and controller lifecycle, not just the settings-row button.
        Control.onRareCandyPreferenceChanged(on);
        if (!on) {
            synchronized (lock) {
                epoch++;
                snapshot = null;
                error = "";
                nextFetchAt = 0;
                fetching = false;
            }
            client.cancel();
            notifyListeners();
        } else tick();
    }

    /** Test/account lifecycle hook; preferences are deliberately not changed. */
    public static void resetRuntime() {
        synchronized (lock) {
            epoch++;
            snapshot = null;
            error = "";
            fetching = false;
            nextFetchAt = 0;
        }
        client.cancel();
        notifyListeners();
    }

    public static void addListener(Listener listener) {
        if (listener != null) listeners.addIfAbsent(listener);
    }

    public static void removeListener(Listener listener) { listeners.remove(listener); }

    private static void notifyListeners() {
        for (Listener listener : listeners) {
            try { listener.changed(); } catch (RuntimeException ignored) { }
        }
    }

    public static RareCandyData.Snapshot snapshot() {
        synchronized (lock) { return snapshot; }
    }

    public static String error() {
        synchronized (lock) { return error; }
    }

    public static boolean fetching() {
        synchronized (lock) { return fetching; }
    }

    /** Called by the host heartbeat; never performs network I/O on that thread. */
    public static void tick() {
        final long requestEpoch;
        synchronized (lock) {
            if (!preferences.enabled()) return;
            long now = System.currentTimeMillis();
            if (fetching || now < nextFetchAt) return;
            fetching = true;
            requestEpoch = ++epoch;
        }
        executor.execute(() -> {
            RareCandyData.Snapshot result = null;
            String failure = "";
            try { result = client.fetch(); }
            catch (Exception exception) { failure = exception.getMessage(); }
            synchronized (lock) {
                if (requestEpoch != epoch || !preferences.enabled()) return;
                fetching = false;
                if (result != null) {
                    snapshot = result;
                    error = "";
                } else {
                    error = failure == null || failure.isEmpty() ? "Could not load quests." : failure;
                }
                nextFetchAt = System.currentTimeMillis() + RareCandyData.REFRESH_SECONDS * 1000L;
            }
            notifyListeners();
        });
    }

    /** Forces a refresh attempt on the next heartbeat (used by the dialog's Retry action). */
    public static void refreshNow() {
        synchronized (lock) { nextFetchAt = 0; }
        tick();
    }
}
