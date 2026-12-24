import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AlpacaSellOrderGuardTest {

    @Test
    void clampsSellToUnreservedLongQuantity() {
        assertEquals(5.0, AlpacaTradingClient.clampSellQuantity(100.0, 8.0, 3.0), 0.0);
    }

    @Test
    void refusesSellWithoutLongShares() {
        assertEquals(0.0, AlpacaTradingClient.clampSellQuantity(100.0, 0.0, 0.0), 0.0);
    }
}
