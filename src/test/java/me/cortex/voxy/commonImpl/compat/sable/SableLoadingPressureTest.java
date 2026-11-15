package me.cortex.voxy.commonImpl.compat.sable;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SableLoadingPressureTest {
    @Test void pressureUsesSeparateStopAndRecoveryThresholds() {
        var pressure = new SableLoadingPressure();
        assertTrue(pressure.allow(.75, 10, 100));
        assertFalse(pressure.allow(.76, 10, 100));
        assertFalse(pressure.allow(.6, 10, 100));
        assertFalse(pressure.allow(.5, 10, 100));
        assertTrue(pressure.allow(.49, 10, 100));
    }

    @Test void overloadedTicksRequireTenPercentRecoveryMargin() {
        var pressure = new SableLoadingPressure();
        assertFalse(pressure.allow(0, 100, 100));
        assertFalse(pressure.allow(0, 90, 100));
        assertTrue(pressure.allow(0, 89, 100));
    }
}
