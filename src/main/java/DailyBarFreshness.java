import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class DailyBarFreshness {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final LocalTime DAILY_BAR_UPDATE_CUTOFF = LocalTime.of(17, 0);
    private static final int ZERO_VOLUME_FLATLINE_SESSIONS = 3;

    private DailyBarFreshness() {}

    static String rejectionReason(String json, ZonedDateTime now) {
        if (json == null || json.isBlank()) return "daily response is empty";

        try {
            JsonNode root = JSON.readTree(json);
            JsonNode series = dailyTimeSeries(root);
            if (series == null) return "daily time series is missing";

            TreeMap<LocalDate, JsonNode> bars = new TreeMap<>();
            series.fields().forEachRemaining(field -> {
                try {
                    bars.put(LocalDate.parse(field.getKey()), field.getValue());
                } catch (RuntimeException ignored) {
                    // Ignore metadata fields that are not dates.
                }
            });
            if (bars.isEmpty()) return "daily time series has no dated bars";

            LocalDate latestDate = bars.lastKey();
            LocalDate expectedDate = expectedLatestSession(now);
            if (!latestDate.equals(expectedDate)) {
                return "stale daily bar date " + latestDate + "; expected latest trading day " + expectedDate;
            }

            List<Map.Entry<LocalDate, JsonNode>> latestBars = new ArrayList<>(bars.entrySet());
            JsonNode latestBar = latestBars.get(latestBars.size() - 1).getValue();
            Double latestClose = readDouble(latestBar, "4. close", "4a. close (USD)");
            Long latestVolume = readLong(latestBar, "6. volume", "5. volume");
            if (latestClose == null || latestClose <= 0) return "latest daily bar has no valid close";
            if (latestVolume == null) return "latest daily bar has no valid volume";

            if (latestBars.size() >= ZERO_VOLUME_FLATLINE_SESSIONS) {
                boolean unchangedZeroVolume = true;
                for (int i = latestBars.size() - ZERO_VOLUME_FLATLINE_SESSIONS; i < latestBars.size(); i++) {
                    JsonNode bar = latestBars.get(i).getValue();
                    Double close = readDouble(bar, "4. close", "4a. close (USD)");
                    Long volume = readLong(bar, "6. volume", "5. volume");
                    if (close == null || Double.compare(close, latestClose) != 0 || volume == null || volume != 0) {
                        unchangedZeroVolume = false;
                        break;
                    }
                }
                if (unchangedZeroVolume) {
                    return "unchanged close across " + ZERO_VOLUME_FLATLINE_SESSIONS + " zero-volume sessions";
                }
            }

            if (latestVolume == 0) return "latest daily bar has zero volume";
            if (latestVolume < 0) return "latest daily bar has invalid negative volume";
            return null;
        } catch (Exception e) {
            return "could not validate daily bars: " + e.getMessage();
        }
    }

    static LocalDate expectedLatestSession(ZonedDateTime now) {
        ZonedDateTime nowNewYork = now.withZoneSameInstant(NEW_YORK);
        LocalDate date = nowNewYork.toLocalDate();
        if (nowNewYork.toLocalTime().isBefore(DAILY_BAR_UPDATE_CUTOFF)) {
            date = date.minusDays(1);
        }
        while (!isMarketSession(date)) {
            date = date.minusDays(1);
        }
        return date;
    }

    private static JsonNode dailyTimeSeries(JsonNode root) {
        if (root == null || !root.isObject()) return null;
        JsonNode series = root.get("Time Series (Daily)");
        if (series == null || !series.isObject()) {
            series = root.get("Time Series (Daily) - DATA DELAYED BY 15 MINUTES");
        }
        if (series == null || !series.isObject()) {
            series = root.get("Time Series (Daily) - DATA DELAYED");
        }
        return series != null && series.isObject() ? series : null;
    }

    private static Double readDouble(JsonNode bar, String primary, String fallback) {
        JsonNode value = bar.get(primary);
        if (value == null) value = bar.get(fallback);
        if (value == null) return null;
        try {
            double parsed = value.isNumber() ? value.asDouble() : Double.parseDouble(value.asText());
            return Double.isFinite(parsed) ? parsed : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Long readLong(JsonNode bar, String primary, String fallback) {
        JsonNode value = bar.get(primary);
        if (value == null) value = bar.get(fallback);
        if (value == null) return null;
        try {
            return value.isNumber() ? value.asLong() : Long.parseLong(value.asText().replace(",", ""));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isMarketSession(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY && !marketHolidays(date.getYear()).contains(date);
    }

    private static Set<LocalDate> marketHolidays(int year) {
        Set<LocalDate> holidays = new HashSet<>();
        for (int holidayYear = year - 1; holidayYear <= year + 1; holidayYear++) {
            addObservedFixedHoliday(holidays, LocalDate.of(holidayYear, 1, 1));
            if (holidayYear >= 2022) addObservedFixedHoliday(holidays, LocalDate.of(holidayYear, 6, 19));
            addObservedFixedHoliday(holidays, LocalDate.of(holidayYear, 7, 4));
            addObservedFixedHoliday(holidays, LocalDate.of(holidayYear, 12, 25));
        }
        holidays.add(nthWeekday(year, 1, DayOfWeek.MONDAY, 3));
        holidays.add(nthWeekday(year, 2, DayOfWeek.MONDAY, 3));
        holidays.add(easterSunday(year).minusDays(2));
        holidays.add(lastWeekday(year, 5, DayOfWeek.MONDAY));
        holidays.add(nthWeekday(year, 9, DayOfWeek.MONDAY, 1));
        holidays.add(nthWeekday(year, 11, DayOfWeek.THURSDAY, 4));
        return holidays;
    }

    private static void addObservedFixedHoliday(Set<LocalDate> holidays, LocalDate actualDate) {
        if (actualDate.getDayOfWeek() == DayOfWeek.SATURDAY) {
            holidays.add(actualDate.minusDays(1));
        } else if (actualDate.getDayOfWeek() == DayOfWeek.SUNDAY) {
            holidays.add(actualDate.plusDays(1));
        } else {
            holidays.add(actualDate);
        }
    }

    private static LocalDate nthWeekday(int year, int month, DayOfWeek day, int occurrence) {
        return LocalDate.of(year, month, 1)
            .with(TemporalAdjusters.dayOfWeekInMonth(occurrence, day));
    }

    private static LocalDate lastWeekday(int year, int month, DayOfWeek day) {
        return LocalDate.of(year, month, 1).with(TemporalAdjusters.lastInMonth(day));
    }

    private static LocalDate easterSunday(int year) {
        int a = year % 19;
        int b = year / 100;
        int c = year % 100;
        int d = b / 4;
        int e = b % 4;
        int f = (b + 8) / 25;
        int g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4;
        int k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31;
        int day = (h + l - 7 * m + 114) % 31 + 1;
        return LocalDate.of(year, month, day);
    }
}
