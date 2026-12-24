import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DailyBarsCacheTest {
    @TempDir
    Path directory;

    @Test
    void reusesDailyBarsWithinTheSameSession() {
        DailyBarsCache cache = cache("2026-12-23T15:00:00Z");
        AtomicInteger calls = new AtomicInteger();

        String first = cache.get("SPY", () -> {
            calls.incrementAndGet();
            return DAILY_BARS;
        });
        String second = cache.get("spy", () -> {
            calls.incrementAndGet();
            return DAILY_BARS;
        });

        assertEquals(DAILY_BARS, first);
        assertEquals(DAILY_BARS, second);
        assertEquals(1, calls.get());
    }

    @Test
    void refreshesAfterCloseAndOnTheNextSession() {
        AtomicInteger calls = new AtomicInteger();
        DailyBarsCache beforeClose = cache("2026-12-23T20:00:00Z");
        beforeClose.get("SPY", () -> bars(calls.incrementAndGet()));

        DailyBarsCache afterClose = cache("2026-12-23T23:00:00Z");
        afterClose.get("SPY", () -> bars(calls.incrementAndGet()));

        DailyBarsCache nextSession = cache("2026-12-24T15:00:00Z");
        nextSession.get("SPY", () -> bars(calls.incrementAndGet()));

        assertEquals(3, calls.get());
    }

    @Test
    void doesNotCacheAlphaVantageErrorPayloads() {
        DailyBarsCache cache = cache("2026-12-23T15:00:00Z");
        AtomicInteger calls = new AtomicInteger();

        String first = cache.get("SPY", () -> {
            calls.incrementAndGet();
            return "{\"Note\":\"API call frequency limit reached\"}";
        });
        String second = cache.get("SPY", () -> {
            calls.incrementAndGet();
            return DAILY_BARS;
        });

        assertEquals("{\"Note\":\"API call frequency limit reached\"}", first);
        assertEquals(DAILY_BARS, second);
        assertEquals(2, calls.get());
    }

    private DailyBarsCache cache(String instant) {
        Clock clock = Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
        return new DailyBarsCache(directory, ZoneId.of("America/New_York"), clock);
    }

    private String bars(int version) {
        return "{\"Time Series (Daily)\":{\"2026-12-23\":{\"4. close\":\""
            + version + "\"}}}";
    }

    private static final String DAILY_BARS =
        "{\"Time Series (Daily)\":{\"2026-12-23\":{\"4. close\":\"100\"}}}";
}
