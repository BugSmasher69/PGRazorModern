package dev.pgrazor;

import java.util.Properties;

/**
 * Static facade for the Rare Candy farm feature. Wraps {@link RareCandyPreferences} and
 * provides the {@code read}/{@code write} integration that {@link Control} calls during
 * settings persistence.
 */
public final class RareCandy {
    private RareCandy() {}

    private static final RareCandyPreferences preferences = new RareCandyPreferences();

    public static void read(Properties p) { preferences.read(p); }
    public static void write(Properties p) { preferences.write(p); }

    public static boolean enabled() { return preferences.enabled(); }

    public static void setEnabled(boolean on) {
        preferences.setEnabled(on);
        Control.saveSettings();
    }
}
