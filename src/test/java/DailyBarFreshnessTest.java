import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DailyBarFreshnessTest {
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    @Test
    void acceptsLatestTradingDayWithPositiveVolumeBeforeMarketClose() {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 24, 10, 0, 0, 0, NEW_YORK);
        String json = dailySeries("2026-12-23", "114.17", "125000");

        assertNull(DailyBarFreshness.rejectionReason(json, now));
    }

    @Test
    void rejectsDelistedSymbolWithStaleLastBar() {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 24, 10, 0, 0, 0, NEW_YORK);
        String reason = DailyBarFreshness.rejectionReason(
            dailySeries("2024-10-04", "63.50", "1000"), now);

        assertTrue(reason.contains("stale daily bar date 2024-10-04"));
        assertTrue(reason.contains("expected latest trading day 2026-12-23"));
    }

    @Test
    void rejectsAllReviewedDelistedTickersFromTheSignalUniverse() {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 24, 10, 0, 0, 0, NEW_YORK);
        Map<String, String> lastBars = new LinkedHashMap<>();
        lastBars.put("CTLT", "2024-12-17");
        lastBars.put("MRO", "2024-11-21");
        lastBars.put("SWN", "2024-09-30");
        lastBars.put("QRVO", "2026-10-02");

        for (Map.Entry<String, String> ticker : lastBars.entrySet()) {
            String reason = DailyBarFreshness.rejectionReason(
                dailySeries(ticker.getValue(), "114.17", "1000"), now);
            assertTrue(reason.startsWith("stale daily bar date"), ticker.getKey() + " should be rejected");
        }
    }

    @Test
    void rejectsLatestBarWithZeroVolume() {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 24, 10, 0, 0, 0, NEW_YORK);
        String reason = DailyBarFreshness.rejectionReason(
            dailySeries("2026-12-23", "114.17", "0"), now);

        assertEquals("latest daily bar has zero volume", reason);
    }

    @Test
    void rejectsUnchangedCloseAcrossThreeZeroVolumeSessions() {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 24, 10, 0, 0, 0, NEW_YORK);
        String json = """
            {
              "Time Series (Daily)": {
                "2026-12-21": {"4. close": "114.17", "5. volume": "0"},
                "2026-12-22": {"4. close": "114.17", "5. volume": "0"},
                "2026-12-23": {"4. close": "114.17", "5. volume": "0"}
              }
            }
            """;

        assertEquals(
            "unchanged close across 3 zero-volume sessions",
            DailyBarFreshness.rejectionReason(json, now));
    }

    @Test
    void computesLatestSessionAcrossMarketHolidaysAndWeekends() {
        ZonedDateTime mondayAfterGoodFriday = ZonedDateTime.of(2026, 4, 6, 9, 0, 0, 0, NEW_YORK);
        ZonedDateTime tuesdayAfterChristmasWeekend = ZonedDateTime.of(2026, 12, 29, 9, 0, 0, 0, NEW_YORK);

        assertEquals(LocalDate.of(2026, 4, 2), DailyBarFreshness.expectedLatestSession(mondayAfterGoodFriday));
        assertEquals(LocalDate.of(2026, 12, 28), DailyBarFreshness.expectedLatestSession(tuesdayAfterChristmasWeekend));
    }

    private static String dailySeries(String date, String close, String volume) {
        return """
            {
              "Time Series (Daily)": {
                "%s": {
                  "4. close": "%s",
                  "5. volume": "%s"
                }
              }
            }
            """.formatted(date, close, volume);
    }
}
