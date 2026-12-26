package dev.pgrazor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Device-free state-machine tests; the host backend records every target transition. */
public final class RareCandyControllerTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static final class Backend implements RareCandyController.Backend {
        double lat = 40.0, lon = -73.0;
        boolean canTravel = true, walking;
        int stops, autopilotStops;
        String id = "";
        double targetLat, targetLon;
        boolean active;
        long generation;
        final List<String> transitions = new ArrayList<>();

        public boolean canTravel() { return canTravel; }
        public double latitude() { return lat; }
        public double longitude() { return lon; }
        public boolean walking() { return walking; }
        public void walkTo(double lat, double lon) {
            stops++; walking = true; this.lat = lat; this.lon = lon;
            transitions.add("walk:" + lat + ":" + lon);
        }
        public void teleport(double lat, double lon) {
            stops++; walking = false; this.lat = lat; this.lon = lon;
            transitions.add("teleport:" + lat + ":" + lon);
        }
        public void stopTravel() { walking = false; stops++; }
        public void stopAutopilot() { autopilotStops++; }
        public void setNativeTarget(String id, double lat, double lon, boolean active, long generation) {
            this.id = id == null ? "" : id;
            this.targetLat = lat;
            this.targetLon = lon;
            this.active = active;
            this.generation = generation;
            transitions.add((active ? "arm:" : "revoke:") + generation + ":" + this.id);
        }
    }

    private static final class Fixture {
        final Backend backend = new Backend();
        long now = 1000;
        final RareCandyController controller = new RareCandyController(backend, () -> now);
        Fixture() { controller.setEnabled(true); }
        RareCandyData.Entry entry(String name, double lat, double lon, String id) {
            return entry(name, lat, lon, id, 1);
        }
        RareCandyData.Entry entry(String name, double lat, double lon, String id, int candy) {
            return new RareCandyData.Entry(name, lat, lon, "Catch Pokémon", candy + " Rare Candy", candy, now, id);
        }
        void snapshot(RareCandyData.Entry... entries) {
            controller.updateSnapshot(new RareCandyData.Snapshot(Arrays.asList(entries), 0, now));
        }
        void arrive() {
            RareCandyData.Entry current = controller.current();
            check(current != null, "current quest required");
            backend.lat = current.lat;
            backend.lon = current.lng;
            backend.walking = false;
            now += RareCandyController.TRAVEL_SETTLE_MS;
            controller.tick(now);
        }
        void arm() {
            arrive();
            for (int i = 0; i < 5 && !backend.active; i++) {
                now += 1000;
                controller.tick(now);
            }
            check(backend.active, "native target was not armed");
        }
    }

    public static void main(String[] args) {
        tappedQuestWinsAndRestartRevokes();
        successAdvancesThroughNullCurrentNextState();
        failureRetriesSameQuestAndStaleResultIsIgnored();
        refreshAndCoordinateChangeInvalidateSafely();
        invalidLocationStopsBeforeTravel();
        teleportWaitsForSettleBeforeArming();
        walkingWithinRangeWaitsForArrival();
        readyStateCannotArmWhileWalking();
        removingLastQuestStopsTravel();
        coordinateCorrectionRestartsTravel();
        skippingTravelCancelsOldDestination();
        skippingReadyQuestCancelsOutlivedWalk();
        nextQuestFollowsOrderingAndCompletion();
        ambiguousMatchRefusesWithoutAdvancing();
        sortingLoopAndTeleportConfirmation();
        sortedQuestViewsMatchFarmOrdering();
        System.out.println("PASS: RareCandyController target generations, travel, retries and conflict handling");
    }

    private static void tappedQuestWinsAndRestartRevokes() {
        Fixture f = new Fixture();
        RareCandyData.Entry near = f.entry("Near", 40.0001, -73.0, "near");
        RareCandyData.Entry tapped = f.entry("Tapped", 40.01, -73.01, "tapped");
        f.snapshot(near, tapped);
        f.controller.startAt(tapped, RareCandyController.Travel.WALK, false);
        check(f.controller.current() == tapped || f.controller.current().fortId.equals("tapped"),
            "startAt did not select the tapped quest");
        f.arm();
        long oldGeneration = f.backend.generation;
        RareCandyData.Entry other = f.entry("Other", 40.02, -73.02, "other");
        f.snapshot(near, tapped, other);
        f.controller.startAt(other, RareCandyController.Travel.WALK, false);
        check(!f.backend.active, "old target remained active after startAt");
        check(f.backend.generation != oldGeneration, "restart did not change generation");
        check(!f.controller.nativeEvent("spun", oldGeneration, true, null, f.now),
            "stale result was accepted after restart");
        f.controller.stop();
    }

    private static void successAdvancesThroughNullCurrentNextState() {
        Fixture f = new Fixture();
        RareCandyData.Entry a = f.entry("A", 40.0, -73.0, "a");
        RareCandyData.Entry b = f.entry("B", 40.01, -73.01, "b");
        f.snapshot(a, b);
        f.controller.start(RareCandyController.Travel.TELEPORT, true);
        f.arm();
        long generation = f.backend.generation;
        check(f.controller.nativeEvent("spun", generation, true, null, f.now), "success event rejected");
        check(f.controller.phase() == RareCandyController.Phase.NEXT && f.controller.current() == null,
            "success did not enter NEXT with no current quest");
        f.now += RareCandyController.NEXT_STOP_DELAY_MS;
        f.controller.tick(f.now);
        check(f.controller.current() != null && f.controller.current().fortId.equals("b"),
            "NEXT with null current did not select the next quest");
        f.controller.stop();
    }

    private static void failureRetriesSameQuestAndStaleResultIsIgnored() {
        Fixture f = new Fixture();
        RareCandyData.Entry a = f.entry("A", 40.0, -73.0, "a");
        RareCandyData.Entry b = f.entry("B", 40.01, -73.01, "b");
        f.snapshot(a, b);
        f.controller.start(RareCandyController.Travel.TELEPORT, true);
        check(!f.controller.nativeEvent("spun", f.controller.generation(), true, null, f.now),
            "completion without an in-flight spin was accepted");
        check(!f.controller.nativeEvent("timeout", f.controller.generation(), false, null, f.now),
            "failure without an in-flight spin was accepted");
        f.arm();
        long old = f.backend.generation;
        check(f.controller.nativeEvent("timeout", old, false, null, f.now), "timeout event rejected");
        check(f.controller.current().fortId.equals("a") && f.controller.phase() == RareCandyController.Phase.READY,
            "failed spin did not retry the same quest");
        check(!f.controller.nativeEvent("spun", old, true, null, f.now), "old success survived retry");
        check(!f.controller.nativeEvent("spin-failed", f.controller.generation(), false, null, f.now),
            "failure was accepted while the retry was still waiting");
        f.now += RareCandyController.RETRY_DELAY_MS;
        f.controller.tick(f.now);
        check(f.backend.active && f.backend.generation != old, "retry did not arm a new generation");
        f.controller.stop();
    }

    private static void refreshAndCoordinateChangeInvalidateSafely() {
        Fixture f = new Fixture();
        RareCandyData.Entry a = f.entry("A", 40.0, -73.0, "a");
        RareCandyData.Entry b = f.entry("B", 40.01, -73.01, "b");
        f.snapshot(a, b);
        f.controller.start(RareCandyController.Travel.TELEPORT, true);
        f.arm();
        long old = f.backend.generation;
        f.snapshot(b); // remove the active quest
        check(f.controller.phase() == RareCandyController.Phase.NEXT && f.controller.current() == null,
            "removed quest did not enter NEXT");
        f.controller.tick(f.now);
        check(f.controller.current() != null && f.controller.current().fortId.equals("b"),
            "refresh left the controller stranded in NEXT");
        check(!f.controller.nativeEvent("spun", old, true, null, f.now), "removed quest result accepted");
        f.controller.stop();

        Fixture changed = new Fixture();
        RareCandyData.Entry original = changed.entry("A", 40.0, -73.0, "same-id");
        changed.snapshot(original);
        changed.controller.start(RareCandyController.Travel.TELEPORT, true);
        changed.arm();
        long generation = changed.backend.generation;
        changed.snapshot(changed.entry("A", 40.001, -73.0, "same-id"));
        check(changed.controller.phase() == RareCandyController.Phase.NEXT,
            "coordinate correction did not invalidate active target");
        check(!changed.controller.nativeEvent("spun", generation, true, null, changed.now),
            "old coordinate result completed corrected quest");
        changed.controller.stop();
    }

    private static void invalidLocationStopsBeforeTravel() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("A", 40.01, -73.01, "a"));
        f.backend.lat = Double.NaN;
        f.controller.start(RareCandyController.Travel.TELEPORT, true);
        check(!f.controller.running() && f.controller.phase() == RareCandyController.Phase.ERROR,
            "invalid current location started travel instead of failing closed");
        check(!f.backend.active, "invalid location left a native target armed");
    }

    private static void teleportWaitsForSettleBeforeArming() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("A", 40.01, -73.01, "a"));
        f.controller.start(RareCandyController.Travel.TELEPORT, true);
        long started = f.now;
        f.controller.tick(started + RareCandyController.TRAVEL_SETTLE_MS - 1);
        check(f.controller.phase() == RareCandyController.Phase.TRAVELING && !f.backend.active,
            "teleport armed before its settle window");
        f.controller.tick(started + RareCandyController.TRAVEL_SETTLE_MS);
        check(f.controller.phase() == RareCandyController.Phase.READY && !f.backend.active,
            "teleport armed in the arrival transition tick");
        f.controller.tick(started + RareCandyController.TRAVEL_SETTLE_MS);
        check(f.backend.active, "teleport did not arm after settling");
        f.controller.stop();
    }

    private static void walkingWithinRangeWaitsForArrival() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("A", 40.01, -73.01, "a"));
        f.controller.start(RareCandyController.Travel.WALK, false);
        check(f.backend.walking, "test did not start walking");
        f.controller.tick(f.now + 1000);
        check(f.controller.phase() == RareCandyController.Phase.TRAVELING && !f.backend.active,
            "walk armed while MotionEngine was still walking");
        f.backend.walking = false;
        long arrived = f.now + 1000;
        f.controller.tick(arrived);
        check(f.controller.phase() == RareCandyController.Phase.READY && !f.backend.active,
            "walk did not become ready after arrival");
        f.controller.tick(arrived + 800);
        check(f.backend.active, "walk did not arm after arrival");
        f.controller.stop();
    }

    private static void readyStateCannotArmWhileWalking() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("A", 40.0001, -73.0001, "a"));
        f.controller.start(RareCandyController.Travel.WALK, false);
        check(f.controller.phase() == RareCandyController.Phase.READY, "test did not enter READY");
        f.backend.walking = true; // simulate a route that outlived the arrival transition
        f.controller.tick(f.now + 1000);
        check(!f.backend.active && !f.backend.walking,
            "READY armed or left walking active while a route was still running");
        f.controller.stop();
    }

    private static void removingLastQuestStopsTravel() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("A", 40.01, -73.01, "a"));
        f.controller.start(RareCandyController.Travel.WALK, false);
        check(f.backend.walking, "test did not start walking");
        f.snapshot();
        check(!f.backend.walking, "removing the last quest left travel running to its old coordinates");
        check(f.controller.phase() == RareCandyController.Phase.COMPLETE,
            "empty refreshed list did not enter the safe waiting state");
        f.controller.stop();
    }

    private static void coordinateCorrectionRestartsTravel() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("A", 40.01, -73.01, "same-id"));
        f.controller.start(RareCandyController.Travel.WALK, false);
        long old = f.backend.generation;
        f.snapshot(f.entry("A", 40.02, -73.02, "same-id"));
        check(f.controller.phase() == RareCandyController.Phase.NEXT && f.controller.current() == null,
            "coordinate correction during travel did not invalidate the old destination");
        check(!f.backend.walking, "coordinate correction left the old walk active");
        check(!f.controller.nativeEvent("spun", old, true, null, f.now),
            "old destination result survived coordinate correction");
        f.controller.tick(f.now);
        check(f.controller.current() != null && f.controller.current().lat == 40.02 && f.backend.walking,
            "corrected quest was not selected for a fresh walk");
        f.controller.stop();
    }

    private static void skippingTravelCancelsOldDestination() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("A", 40.01, -73.01, "a"), f.entry("B", 40.02, -73.02, "b"));
        f.controller.start(RareCandyController.Travel.WALK, false);
        check(f.backend.walking, "test did not start walking");
        check(f.controller.skip(), "travelling quest could not be skipped");
        check(!f.backend.walking, "skip left the old destination walking");
        check(f.controller.phase() == RareCandyController.Phase.NEXT && f.controller.current() == null,
            "skip did not enter the next-stop transition");
        f.controller.tick(f.now);
        check(f.controller.current() != null && !f.controller.current().fortId.equals("a"),
            "skip did not advance to another quest");
        f.controller.stop();
    }

    private static void skippingReadyQuestCancelsOutlivedWalk() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("A", 40.0001, -73.0001, "a"), f.entry("B", 40.02, -73.02, "b"));
        f.controller.start(RareCandyController.Travel.WALK, false);
        check(f.controller.phase() == RareCandyController.Phase.READY, "test did not enter READY");
        f.backend.walking = true; // an arrival notification can precede the route's final heartbeat
        check(f.controller.skip(), "READY quest could not be skipped");
        check(!f.backend.walking, "READY skip left the outlived walk active");
        f.controller.stop();
    }

    private static void nextQuestFollowsOrderingAndCompletion() {
        Fixture f = new Fixture();
        f.snapshot(f.entry("B", 40.02, -73.02, "b"), f.entry("A", 40.0, -73.0, "a"));
        f.controller.setSortMode(RareCandyController.SORT_NAME);
        check(f.controller.nextQuest().fortId.equals("a"), "nextQuest ignored name ordering");
        f.controller.start(RareCandyController.Travel.TELEPORT, true);
        f.arm();
        long generation = f.backend.generation;
        check(f.controller.nativeEvent("spun", generation, true, null, f.now), "could not complete first quest");
        f.controller.stop();
        check(f.controller.nextQuest().fortId.equals("b"), "nextQuest did not resume after a completed quest");
        f.controller.stop();
    }

    private static void ambiguousMatchRefusesWithoutAdvancing() {
        Fixture f = new Fixture();
        RareCandyData.Entry a = f.entry("A", 40.0, -73.0, "a");
        f.snapshot(a);
        f.controller.start(RareCandyController.Travel.TELEPORT, true);
        f.arm();
        long generation = f.backend.generation;
        check(f.controller.nativeEvent("target-ambiguous", generation, false, null, f.now),
            "ambiguous event rejected");
        check(!f.controller.running() && f.controller.phase() == RareCandyController.Phase.ERROR,
            "ambiguous target did not fail closed");
        check(!f.backend.active, "ambiguous target remained armed");
    }

    private static void sortedQuestViewsMatchFarmOrdering() {
        Fixture f = new Fixture();
        RareCandyData.Entry z = f.entry("Zulu", 40.0, -73.0, "z", 1);
        RareCandyData.Entry a = f.entry("Alpha", 40.02, -73.02, "a", 3);
        RareCandyData.Entry b = f.entry("Beta", 40.01, -73.01, "b", 3);
        List<RareCandyData.Entry> source = Arrays.asList(z, a, b);
        f.snapshot(z, a, b);
        List<RareCandyData.Entry> nearest = RareCandyController.sortQuests(source, RareCandyController.SORT_NEAREST, 40, -73);
        check(nearest.equals(Arrays.asList(z, b, a)), "nearest view order is wrong");
        check(nearest.equals(f.controller.quests()), "nearest view and farm disagree");
        List<RareCandyData.Entry> candy = RareCandyController.sortQuests(source, RareCandyController.SORT_CANDY, 40, -73);
        check(candy.equals(Arrays.asList(b, a, z)), "candy view did not sort amount then distance");
        f.controller.setSortMode(RareCandyController.SORT_CANDY);
        check(candy.equals(f.controller.quests()), "candy view and farm disagree");
        List<RareCandyData.Entry> name = RareCandyController.sortQuests(source, RareCandyController.SORT_NAME, 40, -73);
        check(name.equals(Arrays.asList(a, b, z)), "name view order is wrong");
        f.controller.setSortMode(RareCandyController.SORT_NAME);
        check(name.equals(f.controller.quests()), "name view and farm disagree");
        check(source.equals(Arrays.asList(z, a, b)), "sorting mutated the feed snapshot");
        check(RareCandyController.sortQuests(source, RareCandyController.SORT_NEAREST, Double.NaN, -73).equals(name),
            "nearest without a location should fall back to name");
        check(RareCandyController.sortQuests(source, RareCandyController.SORT_NEAREST, 40.02, -73.02).get(0) == a,
            "nearest view did not follow a new position");
        try { nearest.clear(); throw new AssertionError("sorted view was mutable"); } catch (UnsupportedOperationException expected) { }
    }

    private static void sortingLoopAndTeleportConfirmation() {
        Fixture f = new Fixture();
        RareCandyData.Entry a = f.entry("A", 40.0, -73.0, "a");
        RareCandyData.Entry b = f.entry("B", 40.01, -73.01, "b");
        f.snapshot(a, b);
        f.controller.setSortMode(RareCandyController.SORT_NAME);
        check(f.controller.quests().get(0).fortId.equals("a"), "name sorting failed");
        f.controller.setTravel(RareCandyController.Travel.TELEPORT);
        f.controller.start(RareCandyController.Travel.TELEPORT, false);
        check(!f.controller.running(), "unconfirmed teleport started");
        f.controller.start(RareCandyController.Travel.TELEPORT, true);
        check(f.controller.running(), "confirmed teleport did not start");
        check(f.backend.autopilotStops == 1, "starting the farm did not revoke the original Autopilot");
        f.controller.setLoop(false);
        check(!f.controller.loop(), "loop preference did not change");
        f.controller.stop();
    }
}
