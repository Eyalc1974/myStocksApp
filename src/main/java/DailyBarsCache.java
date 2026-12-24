import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

final class DailyBarsCache {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LocalTime DAILY_REFRESH_CUTOFF = LocalTime.of(17, 0);

    private final Path directory;
    private final ZoneId zone;
    private final Clock clock;
    private final ConcurrentHashMap<String, Object> symbolLocks = new ConcurrentHashMap<>();

    DailyBarsCache(Path directory, ZoneId zone, Clock clock) {
        this.directory = directory;
        this.zone = zone;
        this.clock = clock;
    }

    String get(String symbol, Supplier<String> fetcher) {
        if (symbol == null || symbol.isBlank()) return fetcher.get();
        String normalized = symbol.trim().toUpperCase(Locale.ROOT);
        Object lock = symbolLocks.computeIfAbsent(normalized, ignored -> new Object());
        synchronized (lock) {
            LocalDate today = LocalDate.now(clock.withZone(zone));
            boolean afterClose = LocalTime.now(clock.withZone(zone)).compareTo(DAILY_REFRESH_CUTOFF) >= 0;
            Path file = directory.resolve(normalized + ".json");
            String cached = readCached(file, today, afterClose);
            if (cached != null) return cached;

            String response = fetcher.get();
            if (!hasDailySeries(response)) return response;
            writeCached(file, today, afterClose, response);
            return response;
        }
    }

    private String readCached(Path file, LocalDate today, boolean afterClose) {
        if (!Files.exists(file)) return null;
        try {
            JsonNode root = JSON.readTree(file.toFile());
            if (!today.toString().equals(root.path("sessionDate").asText())
                    || root.path("afterClose").asBoolean() != afterClose) {
                return null;
            }
            String data = root.path("data").asText("");
            return hasDailySeries(data) ? data : null;
        } catch (Exception e) {
            System.err.println("[DailyBarsCache] Could not read cache " + file + ": " + e.getMessage());
            return null;
        }
    }

    private void writeCached(Path file, LocalDate today, boolean afterClose, String data) {
        try {
            Files.createDirectories(directory);
            ObjectNode root = JSON.createObjectNode();
            root.put("sessionDate", today.toString());
            root.put("afterClose", afterClose);
            root.put("fetchedAtEpochMs", clock.millis());
            root.put("data", data);
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            JSON.writeValue(temporary.toFile(), root);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicMoveFailure) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            System.err.println("[DailyBarsCache] Could not persist daily bars for "
                + file.getFileName() + ": " + e.getMessage());
        }
    }

    private boolean hasDailySeries(String data) {
        if (data == null || data.isBlank()) return false;
        try {
            JsonNode root = JSON.readTree(data);
            return root.path("Time Series (Daily)").isObject()
                || root.path("Time Series (Daily) - DATA DELAYED BY 15 MINUTES").isObject()
                || root.path("Time Series (Daily) - DATA DELAYED").isObject();
        } catch (Exception e) {
            return false;
        }
    }
}
