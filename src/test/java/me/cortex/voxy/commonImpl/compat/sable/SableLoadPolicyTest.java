package me.cortex.voxy.commonImpl.compat.sable;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Field;
import static org.junit.jupiter.api.Assertions.*;

class SableLoadPolicyTest {
    private Object client, server;
    private static Field field(String name) throws Exception {
        var field = SableContraptionRenderDistance.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
    @BeforeEach void save() throws Exception {
        client = field("runtimeClientConfig").get(null);
        server = field("serverLoadConfig").get(null);
    }
    @AfterEach void restore() throws Exception {
        field("runtimeClientConfig").set(null, client);
        field("serverLoadConfig").set(null, server);
    }

    @Test void loadingAndRenderingAreIndependentAndLoadingCannotExceedDisplay() {
        SableContraptionRenderDistance.updateClientConfig(true, 16, 0, false, 32, 4);
        assertEquals(0, SableContraptionRenderDistance.clientLoadPolicy(8, 0).rangeBlocks());
        assertEquals(512, SableContraptionRenderDistance.resolveRenderDistanceChunks(8, 16, 0));
        SableContraptionRenderDistance.updateClientConfig(true, 16, 0, true, 32, 4);
        assertEquals(512, SableContraptionRenderDistance.clientLoadPolicy(8, 0).rangeBlocks());
        SableContraptionRenderDistance.updateClientConfig(true, 16, 16, true, 32, 4);
        assertEquals(256, SableContraptionRenderDistance.clientLoadPolicy(8, 0).rangeBlocks());
        SableContraptionRenderDistance.updateClientConfig(false, 16, 16, true, 32, 4);
        assertEquals(0, SableContraptionRenderDistance.clientLoadPolicy(8, 0).rangeBlocks());
    }

    @Test void dedicatedPolicyIgnoresClientSwitchAndHonorsTrackingRange() {
        SableContraptionRenderDistance.updateClientConfig(false, 0, 0, false, 8, 1);
        SableContraptionRenderDistance.updateServerConfig(true, 64, 7);
        assertEquals(new SableContraptionRenderDistance.LoadPolicy(800, 7),
                SableContraptionRenderDistance.serverLoadPolicy(800));
        assertEquals(1024, SableContraptionRenderDistance.serverLoadPolicy(2048).rangeBlocks());
        SableContraptionRenderDistance.updateServerConfig(false, 64, 7);
        assertEquals(0, SableContraptionRenderDistance.serverLoadPolicy(2048).rangeBlocks());
    }

    @Test void invalidRangesAndBudgetsStayBounded() {
        SableContraptionRenderDistance.updateServerConfig(true, Integer.MAX_VALUE, Integer.MAX_VALUE);
        assertEquals(new SableContraptionRenderDistance.LoadPolicy(3072, 64),
                SableContraptionRenderDistance.serverLoadPolicy(5000));
        assertEquals(0, SableContraptionRenderDistance.serverLoadPolicy(Double.NaN).rangeBlocks());
        SableContraptionRenderDistance.updateClientConfig(true, Double.NaN, 0, true, 32, 4);
        assertEquals(0, SableContraptionRenderDistance.clientLoadPolicy(8, 0).rangeBlocks());
        SableContraptionRenderDistance.updateServerConfig(true, -1, -1);
        assertEquals(new SableContraptionRenderDistance.LoadPolicy(128, 1),
                SableContraptionRenderDistance.serverLoadPolicy(5000));
    }
}
