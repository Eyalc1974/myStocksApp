import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
