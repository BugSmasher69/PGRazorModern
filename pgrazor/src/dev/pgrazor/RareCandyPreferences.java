package dev.pgrazor;

import java.util.Properties;

/**
 * Persisted preferences for the Rare Candy farm feature. Stores only the feature toggle;
 * quest data is fetched fresh on every open and never persisted.
 */
public final class RareCandyPreferences {
    private boolean enabled;

    public synchronized boolean enabled() { return enabled; }

    public synchronized void setEnabled(boolean on) { enabled = on; }

    public synchronized void read(Properties p) {
        enabled = "true".equals(p.getProperty("rareCandyEnabled"));
    }

    public synchronized void write(Properties p) {
        p.setProperty("rareCandyEnabled", String.valueOf(enabled));
    }
}
