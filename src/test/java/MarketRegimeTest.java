import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketRegimeTest {
    @Test
    void classifiesMarketChangeSeparatelyFromSmaDistance() {
        assertEquals(AIToolAgent.RegimeLevel.HEALTHY,
            AIToolAgent.classifyMarketRegime(true, 1.14, 0.79));
        assertEquals(AIToolAgent.RegimeLevel.VERY_WEAK,
            AIToolAgent.classifyMarketRegime(true, 1.14, -2.1));
        assertEquals(AIToolAgent.RegimeLevel.VERY_WEAK,
            AIToolAgent.classifyMarketRegime(false, -2.1, 0.2));
    }

    @Test
    void smaHysteresisRetainsPriorStateInsideNoiseBand() {
        assertTrue(AIToolAgent.aboveSma20WithHysteresis(100.05, 100, true));
        assertFalse(AIToolAgent.aboveSma20WithHysteresis(99.95, 100, false));
        assertTrue(AIToolAgent.aboveSma20WithHysteresis(100.05, 100, null));
        assertFalse(AIToolAgent.aboveSma20WithHysteresis(99.85, 100, true));
    }

    @Test
    void classificationHysteresisPreventsNoiseAroundRegimeThresholds() {
        assertEquals(AIToolAgent.RegimeLevel.HEALTHY,
            AIToolAgent.classifyMarketRegime(true, -0.05, -1.05, AIToolAgent.RegimeLevel.HEALTHY));
        assertEquals(AIToolAgent.RegimeLevel.WEAK,
            AIToolAgent.classifyMarketRegime(true, -0.05, -0.95, AIToolAgent.RegimeLevel.WEAK));
        assertEquals(AIToolAgent.RegimeLevel.VERY_WEAK,
            AIToolAgent.classifyMarketRegime(false, -1.95, -1.95, AIToolAgent.RegimeLevel.VERY_WEAK));
        assertEquals(AIToolAgent.RegimeLevel.WEAK,
            AIToolAgent.classifyMarketRegime(false, -1.95, -1.95, AIToolAgent.RegimeLevel.WEAK));
        assertEquals(AIToolAgent.RegimeLevel.HEALTHY,
            AIToolAgent.classifyMarketRegime(true, -0.05, -0.95));
    }

    @Test
    void executionGuardRejectsUnavailableUnknownAndStaleRegime() {
        java.time.ZonedDateTime now = java.time.ZonedDateTime.parse("2026-12-30T10:00:00-05:00[America/New_York]");
        long freshTimestamp = now.toInstant().toEpochMilli() - java.time.Duration.ofMinutes(10).toMillis();
        long staleTimestamp = now.toInstant().toEpochMilli() - java.time.Duration.ofMinutes(31).toMillis();

        assertNotNull(AIToolAgent.regimeEntryBlockReason(
            AIToolAgent.RegimeLevel.HEALTHY, 0, now));
        assertNotNull(AIToolAgent.regimeEntryBlockReason(
            AIToolAgent.RegimeLevel.UNKNOWN, freshTimestamp, now));
        assertTrue(AIToolAgent.regimeEntryBlockReason(
            AIToolAgent.RegimeLevel.HEALTHY, staleTimestamp, now).startsWith("regime data stale:"));
        assertNotNull(AIToolAgent.regimeEntryBlockReason(
            AIToolAgent.RegimeLevel.VERY_WEAK, freshTimestamp, now));
        assertNull(AIToolAgent.regimeEntryBlockReason(
            AIToolAgent.RegimeLevel.HEALTHY, freshTimestamp, now));
        assertNull(AIToolAgent.regimeEntryBlockReason(
            AIToolAgent.RegimeLevel.WEAK, freshTimestamp, now));
    }
}
