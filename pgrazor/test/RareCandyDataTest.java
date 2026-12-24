import dev.pgrazor.RareCandyData;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Device-free tests for the Rare Candy quest data model and parser.
 * Exercises valid payloads, empty results, bad coordinates, and entry caps.
 */
public final class RareCandyDataTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        testParseValidQuests();
        testParseEmptyQuests();
        testParseDropsBadCoordinates();
        testParseDropsOutOfBoundsCoordinates();
        testParseEntryCap();
        testParseDropsEmptyNameAndTask();
        testDistanceKm();
        testFormatDistance();
        System.out.println("PASS: RareCandyData");
    }

    private static void testParseValidQuests() throws Exception {
        JSONObject root = new JSONObject();
        JSONObject meta = new JSONObject().put("time", 1735049600L);
        root.put("meta", meta);
        JSONArray quests = new JSONArray();
        quests.put(new JSONObject()
            .put("name", "Edgemere Playground")
            .put("lat", 40.722364)
            .put("lng", -73.672348)
            .put("rewards_string", "3 Rare Candies")
            .put("conditions_string", "Power up Pokémon 15 times")
            .put("image", "quest_item_1301")
            .put("rewards_types", "2")
            .put("rewards_amounts", "3")
            .put("rewards_ids", "1301"));
        quests.put(new JSONObject()
            .put("name", "Starbucks")
            .put("lat", 40.740723)
            .put("lng", -74.03013)
            .put("rewards_string", "1 Rare Candy")
            .put("conditions_string", "Catch 8 Pokémon")
            .put("rewards_types", "2")
            .put("rewards_amounts", "1")
            .put("rewards_ids", "1301"));
        root.put("quests", quests);

        long fetchTime = 1735049700000L;
        RareCandyData.Snapshot snap = RareCandyData.parse(root.toString(), fetchTime);
        check(snap.entries.size() == 2, "Expected 2 entries, got " + snap.entries.size());
        check(snap.serverTime == 1735049600L, "Server time mismatch: " + snap.serverTime);
        check(snap.fetchedAt == fetchTime, "Fetch time mismatch");

        RareCandyData.Entry first = snap.entries.get(0);
        check(first.stopName.equals("Edgemere Playground"), "Stop name: " + first.stopName);
        check(Math.abs(first.lat - 40.722364) < 0.001, "Lat: " + first.lat);
        check(Math.abs(first.lng - (-73.672348)) < 0.001, "Lng: " + first.lng);
        check(first.task.equals("Power up Pokémon 15 times"), "Task: " + first.task);
        check(first.rewardText.equals("3 Rare Candies"), "Reward: " + first.rewardText);
        check(first.candyAmount == 3, "Amount: " + first.candyAmount);

        RareCandyData.Entry second = snap.entries.get(1);
        check(second.candyAmount == 1, "Second amount: " + second.candyAmount);
    }

    private static void testParseEmptyQuests() throws Exception {
        JSONObject root = new JSONObject();
        root.put("meta", new JSONObject().put("time", 1735049600L));
        root.put("quests", new JSONArray());

        RareCandyData.Snapshot snap = RareCandyData.parse(root.toString(), 0);
        check(snap.entries.isEmpty(), "Expected empty entries");
        check(snap.serverTime == 1735049600L, "Server time preserved");
    }

    private static void testParseDropsBadCoordinates() throws Exception {
        JSONObject root = new JSONObject();
        root.put("meta", new JSONObject().put("time", 0));
        JSONArray quests = new JSONArray();
        // NaN coordinates (default for optDouble when missing)
        quests.put(new JSONObject()
            .put("name", "Bad Stop")
            .put("rewards_string", "1 Rare Candy")
            .put("conditions_string", "Catch 5 Pokémon")
            .put("rewards_amounts", "1"));
        root.put("quests", quests);

        RareCandyData.Snapshot snap = RareCandyData.parse(root.toString(), 0);
        check(snap.entries.isEmpty(), "Expected entries with bad coords to be dropped");
    }

    private static void testParseDropsOutOfBoundsCoordinates() throws Exception {
        JSONObject root = new JSONObject();
        root.put("meta", new JSONObject().put("time", 0));
        JSONArray quests = new JSONArray();
        quests.put(new JSONObject()
            .put("name", "Out of bounds")
            .put("lat", 100.0)
            .put("lng", -73.0)
            .put("rewards_string", "1 Rare Candy")
            .put("conditions_string", "Catch 5 Pokémon")
            .put("rewards_amounts", "1"));
        root.put("quests", quests);

        RareCandyData.Snapshot snap = RareCandyData.parse(root.toString(), 0);
        check(snap.entries.isEmpty(), "Expected out-of-bounds entry to be dropped");
    }

    private static void testParseEntryCap() throws Exception {
        JSONObject root = new JSONObject();
        root.put("meta", new JSONObject().put("time", 0));
        JSONArray quests = new JSONArray();
        for (int i = 0; i < RareCandyData.MAX_ENTRIES + 50; i++) {
            quests.put(new JSONObject()
                .put("name", "Stop " + i)
                .put("lat", 40.0 + (i * 0.001))
                .put("lng", -74.0 + (i * 0.001))
                .put("rewards_string", "1 Rare Candy")
                .put("conditions_string", "Catch 5 Pokémon")
                .put("rewards_amounts", "1"));
        }
        root.put("quests", quests);

        RareCandyData.Snapshot snap = RareCandyData.parse(root.toString(), 0);
        check(snap.entries.size() == RareCandyData.MAX_ENTRIES,
            "Capped at MAX_ENTRIES: " + snap.entries.size() + " != " + RareCandyData.MAX_ENTRIES);
    }

    private static void testParseDropsEmptyNameAndTask() throws Exception {
        JSONObject root = new JSONObject();
        root.put("meta", new JSONObject().put("time", 0));
        JSONArray quests = new JSONArray();
        quests.put(new JSONObject()
            .put("name", "")
            .put("lat", 40.0)
            .put("lng", -74.0)
            .put("conditions_string", "")
            .put("rewards_amounts", "1"));
        root.put("quests", quests);

        RareCandyData.Snapshot snap = RareCandyData.parse(root.toString(), 0);
        check(snap.entries.isEmpty(), "Expected entry with empty name and task to be dropped");
    }

    private static void testDistanceKm() {
        // NYC to roughly 110 km away
        double km = RareCandyData.distanceKm(40.7128, -74.0060, 41.7128, -74.0060);
        check(km > 100 && km < 120, "Expected ~111 km, got " + km);

        // Same point
        double same = RareCandyData.distanceKm(40.7128, -74.0060, 40.7128, -74.0060);
        check(same < 0.001, "Same point should be ~0, got " + same);
    }

    private static void testFormatDistance() {
        check(RareCandyData.formatDistance(0.5).equals("500 m"), "500 m: " + RareCandyData.formatDistance(0.5));
        check(RareCandyData.formatDistance(2.345).equals("2.3 km"), "2.3 km: " + RareCandyData.formatDistance(2.345));
        check(RareCandyData.formatDistance(15.7).equals("16 km"), "16 km: " + RareCandyData.formatDistance(15.7));
        check(RareCandyData.formatDistance(-1.0).equals(""), "Negative: empty");
        check(RareCandyData.formatDistance(Double.NaN).equals(""), "NaN: empty");
    }
}
