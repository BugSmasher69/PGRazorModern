package dev.pgrazor;

/** The Java producer and native consumer must agree on the battery transport payload. */
public final class ControlBatteryConfigTest {
    public static void main(String[] args) {
        Control.setProximityPocketMode(false);
        Control.setBatteryLowRes(false);
        Control.setBatteryLowQuality(false);
        Control.setBatteryNoWorld(false);
        Control.setBatteryFpsTarget(0);
        require("B3|0|00|0|0|0", Control.batteryConfig());
        Control.setBatteryFpsTarget(20);
        require("B3|0|20|0|0|0", Control.batteryConfig());
        Control.setBatteryFpsTarget(45);
        require("B3|0|45|0|0|0", Control.batteryConfig());
        Control.setBatteryFpsTarget(60); // Invalid choices leave the previous valid target unchanged.
        require("B3|0|45|0|0|0", Control.batteryConfig());
        Control.setBatteryLowRes(true);
        Control.setBatteryLowQuality(true);
        Control.setBatteryNoWorld(true);
        require("B3|1|45|1|0|1", Control.batteryConfig());
        if (Control.batteryConfig().length() != 13) throw new AssertionError("Battery payload must be 13 characters");
        System.out.println("PASS: battery Java payload for 00/20/45 FPS and flags");
    }

    private static void require(String expected, String actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
