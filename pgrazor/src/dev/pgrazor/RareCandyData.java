package dev.pgrazor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Immutable data model for Rare Candy field research quests fetched from nycpokemap.com.
 *
 * <p>Parsing is defensive: entries with missing coordinates, NaN values or truncated fields are
 * dropped; the total entry count is capped so a hostile or malformed payload cannot exhaust memory.
 */
public final class RareCandyData {
    private RareCandyData() {}

    /** Hard cap on produced entries regardless of how many the payload advertises. */
    public static final int MAX_ENTRIES = 500;

    /** Client-side refresh cadence in seconds; matches the 60 s request budget. */
    public static final int REFRESH_SECONDS = 60;

    /** nycpokemap item ID for Rare Candy. */
    public static final String RARE_CANDY_ITEM_ID = "1301";

    /**
     * One Rare Candy quest entry. All text is plain-text safe (trimmed, length-bounded).
     * Immutable.
     */
    public static final class Entry {
        public final String stopName;
        public final double lat;
        public final double lng;
        public final String task;
        public final String rewardText;
        public final int candyAmount;
        public final long fetchedAt;
        /** FortId when the feed supplies one; empty means coordinate verification is required. */
        public final String fortId;

        public Entry(String stopName, double lat, double lng, String task, String rewardText,
                     int candyAmount, long fetchedAt) {
            this(stopName, lat, lng, task, rewardText, candyAmount, fetchedAt, "");
        }

        public Entry(String stopName, double lat, double lng, String task, String rewardText,
                     int candyAmount, long fetchedAt, String fortId) {
            this.stopName = stopName;
            this.lat = lat;
            this.lng = lng;
            this.task = task;
            this.rewardText = rewardText;
            this.candyAmount = candyAmount;
            this.fetchedAt = fetchedAt;
            this.fortId = fortId == null ? "" : clean(fortId, 256);
        }
    }

    /**
     * An immutable, bounded snapshot of the fetched quests plus the server's timestamp and
     * the client-side fetch time.
     */
    public static final class Snapshot {
        public final List<Entry> entries;
        public final long serverTime;
        public final long fetchedAt;

        public Snapshot(List<Entry> entries, long serverTime, long fetchedAt) {
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.serverTime = serverTime;
            this.fetchedAt = fetchedAt;
        }
    }

    private static final int MAX_NAME = 120;
    private static final int MAX_TASK = 200;
    private static final int MAX_REWARD = 80;

    /**
     * Parses the nycpokemap {@code quests.php} JSON response into a bounded snapshot.
     * Entries with invalid coordinates or missing essential fields are silently dropped.
     *
     * @param json      raw response body
     * @param fetchedAt client-side timestamp (ms) when the request completed
     * @return immutable snapshot; never {@code null}, may have an empty entry list
     */
    public static Snapshot parse(String json, long fetchedAt) throws JSONException {
        JSONObject root = new JSONObject(json);
        long serverTime = 0;
        // meta.time is nested: { "meta": { "time": ... } }
        JSONObject meta = root.optJSONObject("meta");
        if (meta != null) serverTime = meta.optLong("time", 0);

        JSONArray quests = root.optJSONArray("quests");
        List<Entry> entries = new ArrayList<>();
        if (quests != null) {
            int limit = Math.min(quests.length(), MAX_ENTRIES);
            for (int i = 0; i < limit; i++) {
                JSONObject q = quests.optJSONObject(i);
                if (q == null) continue;
                Entry entry = parseEntry(q, fetchedAt);
                if (entry != null) entries.add(entry);
            }
        }
        return new Snapshot(entries, serverTime, fetchedAt);
    }

    private static Entry parseEntry(JSONObject q, long fetchedAt) {
        double lat = q.optDouble("lat", Double.NaN);
        double lng = q.optDouble("lng", Double.NaN);
        if (!Double.isFinite(lat) || !Double.isFinite(lng)) return null;
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) return null;

        String name = clean(q.optString("name", ""), MAX_NAME);
        String task = clean(q.optString("conditions_string", ""), MAX_TASK);
        String rewardText = clean(q.optString("rewards_string", ""), MAX_REWARD);
        if (name.isEmpty() && task.isEmpty()) return null;

        int amount = 0;
        try { amount = Integer.parseInt(q.optString("rewards_amounts", "0").trim()); }
        catch (NumberFormatException ignored) { }
        if (amount <= 0) amount = 1;

        // Some feed deployments include a stable PokéStop id. Keep it when present, but do not
        // require it: the native targeted-spin path also supports verified coordinate matching.
        String fortId = clean(q.optString("fort_id", q.optString("pokestop_id", q.optString("stop_id", ""))), 256);
        return new Entry(name, lat, lng, task, rewardText, amount, fetchedAt, fortId);
    }

    private static String clean(String s, int maxLen) {
        if (s == null) return "";
        String out = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        return out.length() > maxLen ? out.substring(0, maxLen) : out;
    }

    /**
     * Haversine distance in km between two lat/lng pairs. Reuses the same formula as
     * {@link CooldownState#distance}.
     */
    public static double distanceKm(double lat1, double lng1, double lat2, double lng2) {
        return CooldownState.distance(lat1, lng1, lat2, lng2);
    }

    /** Formats a distance in km for display: under 1 km shows metres, otherwise one decimal km. */
    public static String formatDistance(double km) {
        if (!Double.isFinite(km) || km < 0) return "";
        if (km < 1.0) return Math.round(km * 1000) + " m";
        if (km < 10.0) return String.format(java.util.Locale.US, "%.1f km", km);
        return Math.round(km) + " km";
    }
}
