import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class SwingRiskManagerTest {

    @Test
    void clampsSwingStopAndTakeProfitToConfiguredRiskBands() {
        SwingRiskManager.OrderPlan plan = SwingRiskManager.calculateSwingExit("TEST", 100.0, 1.0, 95.0);

        assertEquals(96.5, plan.stopLossPrice, 0.001);
        assertEquals(108.75, plan.takeProfitPrice, 0.001);
        assertEquals(3.5, plan.riskPercent, 0.001);
    }

    @Test
    void capsSwingSizingAtMaximumNotional() {
        SwingRiskManager.OrderPlan plan = SwingRiskManager.calculateSwingExit("TEST", 2000.0, 20.0, 1900.0);

        assertFalse(plan.isAccepted());
        assertEquals(0, plan.shares);
    }
}
