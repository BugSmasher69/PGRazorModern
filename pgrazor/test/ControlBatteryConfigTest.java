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
        Control.setBatteryFpsTarget(60);
        require("B3|0|60|0|0|0", Control.batteryConfig());
        for (int invalid : new int[]{-1, 30, 90}) {
            Control.setBatteryFpsTarget(invalid);
            require("B3|0|60|0|0|0", Control.batteryConfig());
        }
        Control.setBatteryLowRes(true);
        Control.setBatteryLowQuality(true);
        Control.setBatteryNoWorld(true);
        require("B3|1|60|1|0|1", Control.batteryConfig());
        if (Control.batteryConfig().length() != 13) throw new AssertionError("Battery payload must be 13 characters");
        if (Control.batteryFpsTarget() != 60) throw new AssertionError("60 FPS did not become the active target");
        Control.cycleBatteryFpsTarget();
        require("B3|1|00|1|0|1", Control.batteryConfig());
        for (int fps : new int[]{20, 45, 60, 0}) {
            Control.cycleBatteryFpsTarget();
            if (Control.batteryFpsTarget() != fps) throw new AssertionError("Unexpected next FPS target: " + fps);
        }
        System.out.println("PASS: battery Java payload, cycle and flags for 00/20/45/60 FPS");
    }

    private static void require(String expected, String actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
