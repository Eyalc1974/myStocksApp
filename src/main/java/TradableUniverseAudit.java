import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

final class TradableUniverseAudit {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();
    private static final Path CACHE_FILE = Paths.get(
        System.getenv().getOrDefault("DATA_DIR", "newStrategies"), "tradable-universe-audit.json");
    private static final Set<String> LOGGED_REMOVALS = ConcurrentHashMap.newKeySet();
    private static final int REFRESH_DAYS = 7;

    private static Set<String> alpacaSymbols = new HashSet<>();
    private static Set<String> alphaVantageActiveSymbols = new HashSet<>();
    private static Set<String> alphaVantageDelistedSymbols = new HashSet<>();
    private static LocalDate alpacaUpdated;
    private static LocalDate alphaVantageActiveUpdated;
    private static LocalDate alphaVantageDelistedUpdated;
    private static boolean loaded;

    private TradableUniverseAudit() {}

    static synchronized List<String> filter(Collection<String> symbols) {
        loadCache();
        refreshIfDue();

        Set<String> allowedSymbols = allowedSymbols();
        if (allowedSymbols.isEmpty()) {
            System.err.println("[Universe Audit] No successful Alpaca or Alpha Vantage listing audit; scan universe is empty");
            return new ArrayList<>();
        }

        List<String> filtered = new ArrayList<>();
        for (String symbol : symbols) {
            String normalized = symbol == null ? "" : symbol.trim().toUpperCase();
            if (normalized.isEmpty()) continue;
            if (allowedSymbols.contains(normalized)) {
                filtered.add(normalized);
            } else {
                logRemovalOnce(normalized, rejectionReason(normalized));
            }
        }
        return filtered;
    }

    static synchronized Set<String> intersectForTesting(
        Collection<String> source,
        Set<String> alpaca,
        Set<String> alphaVantageActive) {
        Set<String> result = new LinkedHashSet<>();
        for (String symbol : source) {
            String normalized = symbol == null ? "" : symbol.trim().toUpperCase();
            if (normalized.isEmpty()) continue;
            boolean inAlpaca = alpaca == null || alpaca.isEmpty() || alpaca.contains(normalized);
            boolean inAlphaVantage = alphaVantageActive == null || alphaVantageActive.isEmpty()
                || alphaVantageActive.contains(normalized);
            if (inAlpaca && inAlphaVantage) result.add(normalized);
        }
        return result;
    }

    private static Set<String> allowedSymbols() {
        if (!alpacaSymbols.isEmpty() && !alphaVantageActiveSymbols.isEmpty()) {
            return intersectForTesting(alpacaSymbols, alpacaSymbols, alphaVantageActiveSymbols);
        }
        if (!alpacaSymbols.isEmpty()) return alpacaSymbols;
        return alphaVantageActiveSymbols;
    }

    private static String rejectionReason(String symbol) {
        if (alphaVantageDelistedSymbols.contains(symbol)) return "Alpha Vantage LISTING_STATUS=delisted";
        if (!alphaVantageActiveSymbols.isEmpty() && !alphaVantageActiveSymbols.contains(symbol)) {
            return "not in Alpha Vantage active listing";
        }
        if (!alpacaSymbols.isEmpty() && !alpacaSymbols.contains(symbol)) {
            return "not active/tradable in Alpaca";
        }
        return "not in the audited active universe";
    }

    private static void refreshIfDue() {
        LocalDate today = LocalDate.now();
        boolean changed = false;
        if (isDue(alpacaUpdated, today)) {
            try {
                AlpacaTradingClient client = TradingManager.getAlpacaClient();
                if (client == null) {
                    System.out.println("[Universe Audit] Alpaca asset audit unavailable (broker client not configured)");
                } else {
                    Set<String> fresh = client.getActiveTradableSymbols();
                    logRemovedAlpacaSymbols(fresh);
                    alpacaSymbols = fresh;
                    alpacaUpdated = today;
                    changed = true;
                    System.out.println("[Universe Audit] Alpaca active/tradable US equities: " + fresh.size());
                }
            } catch (Exception e) {
                System.err.println("[Universe Audit] Alpaca asset audit failed: " + e.getMessage());
            }
        }

        String apiKey = alphaVantageApiKey();
        if (isDue(alphaVantageActiveUpdated, today)) {
            try {
                Set<String> fresh = fetchAlphaVantageListing(apiKey, "active");
                alphaVantageActiveSymbols = fresh;
                alphaVantageActiveUpdated = today;
                changed = true;
                System.out.println("[Universe Audit] Alpha Vantage active listings: " + fresh.size());
            } catch (Exception e) {
                System.err.println("[Universe Audit] Alpha Vantage active-listing audit failed: " + e.getMessage());
            }
        }
        if (isDue(alphaVantageDelistedUpdated, today)) {
            try {
                Set<String> fresh = fetchAlphaVantageListing(apiKey, "delisted");
                alphaVantageDelistedSymbols = fresh;
                alphaVantageDelistedUpdated = today;
                changed = true;
                System.out.println("[Universe Audit] Alpha Vantage delisted listings: " + fresh.size());
            } catch (Exception e) {
                System.err.println("[Universe Audit] Alpha Vantage delisted-listing audit failed: " + e.getMessage());
            }
        }
        if (changed) saveCache();
    }

    private static boolean isDue(LocalDate updated, LocalDate today) {
        return updated == null || !updated.plusDays(REFRESH_DAYS).isAfter(today);
    }

    private static Set<String> fetchAlphaVantageListing(String apiKey, String state) throws Exception {
        String url = "https://www.alphavantage.co/query?function=LISTING_STATUS&state="
            + state + "&apikey=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(30))
            .GET()
            .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode());
        }
        Set<String> symbols = parseAlphaVantageListing(response.body(), state);
        if (symbols.isEmpty()) {
            throw new IOException("LISTING_STATUS returned no " + state + " stock symbols");
        }
        return symbols;
    }

    static Set<String> parseAlphaVantageListing(String csv, String expectedState) throws IOException {
        if (csv == null || csv.isBlank()) throw new IOException("empty LISTING_STATUS response");
        String[] lines = csv.split("\\r?\\n");
        if (lines.length < 2 || !lines[0].toLowerCase().contains("symbol")) {
            throw new IOException("invalid LISTING_STATUS CSV response");
        }
        Set<String> symbols = new TreeSet<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            String[] fields = line.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1);
            if (fields.length < 6) continue;

            String symbol = unquote(fields[0]).trim().toUpperCase();
            String exchange = unquote(fields[2]).trim();
            String assetType = unquote(fields[3]).trim();
            String status = unquote(fields[fields.length - 1]).trim();
            if (!status.equalsIgnoreCase(expectedState)
                || !("NYSE".equalsIgnoreCase(exchange) || "NASDAQ".equalsIgnoreCase(exchange))
                || !"Stock".equalsIgnoreCase(assetType)
                || symbol.isEmpty()) {
                continue;
            }
            symbols.add(symbol);
        }
        if (symbols.isEmpty()) throw new IOException("no matching " + expectedState + " stocks in CSV");
        return symbols;
    }

    private static String unquote(String value) {
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1).replace("\"\"", "\"");
        }
        return trimmed;
    }

    private static String alphaVantageApiKey() {
        String key = System.getenv("ALPHAVANTAGE_API_KEY");
        if (key == null || key.isBlank()) key = System.getenv("ALPHA_VANTAGE_API_KEY");
        return key == null || key.isBlank() ? "demo" : key;
    }

    private static void logRemovedAlpacaSymbols(Set<String> fresh) {
        Set<String> sourceUniverse = new HashSet<>(LongTermCandidateFinder.getAllSectorTickersRawForAudit());
        sourceUniverse.removeAll(fresh);
        for (String symbol : sourceUniverse) {
            logRemovalOnce(symbol, "not active/tradable in Alpaca");
        }
    }

    private static void logRemovalOnce(String symbol, String reason) {
        if (LOGGED_REMOVALS.add(symbol)) {
            System.out.println("[Universe Audit][REMOVED] " + symbol + " | " + reason);
        }
    }

    private static void loadCache() {
        if (loaded) return;
        loaded = true;
        if (!Files.exists(CACHE_FILE)) return;
        try {
            JsonNode root = JSON.readTree(Files.readString(CACHE_FILE));
            alpacaSymbols = readSymbols(root.path("alpacaSymbols"));
            alphaVantageActiveSymbols = readSymbols(root.path("alphaVantageActiveSymbols"));
            alphaVantageDelistedSymbols = readSymbols(root.path("alphaVantageDelistedSymbols"));
            alpacaUpdated = readDate(root.path("alpacaUpdated"));
            alphaVantageActiveUpdated = readDate(root.path("alphaVantageActiveUpdated"));
            alphaVantageDelistedUpdated = readDate(root.path("alphaVantageDelistedUpdated"));
            System.out.println("[Universe Audit] Loaded cached listings from " + CACHE_FILE);
        } catch (Exception e) {
            System.err.println("[Universe Audit] Could not load cached listings: " + e.getMessage());
        }
    }

    private static Set<String> readSymbols(JsonNode node) {
        Set<String> symbols = new HashSet<>();
        if (node.isArray()) {
            for (JsonNode symbol : node) {
                String value = symbol.asText("").trim().toUpperCase();
                if (!value.isEmpty()) symbols.add(value);
            }
        }
        return symbols;
    }

    private static LocalDate readDate(JsonNode node) {
        if (!node.isTextual() || node.asText().isBlank()) return null;
        try {
            return LocalDate.parse(node.asText());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void saveCache() {
        try {
            Path parent = CACHE_FILE.getParent();
            if (parent != null) Files.createDirectories(parent);
            ObjectNode root = JSON.createObjectNode();
            root.put("alpacaUpdated", dateString(alpacaUpdated));
            root.put("alphaVantageActiveUpdated", dateString(alphaVantageActiveUpdated));
            root.put("alphaVantageDelistedUpdated", dateString(alphaVantageDelistedUpdated));
            writeSymbols(root.putArray("alpacaSymbols"), alpacaSymbols);
            writeSymbols(root.putArray("alphaVantageActiveSymbols"), alphaVantageActiveSymbols);
            writeSymbols(root.putArray("alphaVantageDelistedSymbols"), alphaVantageDelistedSymbols);
            JSON.writerWithDefaultPrettyPrinter().writeValue(CACHE_FILE.toFile(), root);
        } catch (Exception e) {
            System.err.println("[Universe Audit] Could not persist audited listings: " + e.getMessage());
        }
    }

    private static void writeSymbols(ArrayNode array, Set<String> symbols) {
        symbols.stream().sorted().forEach(array::add);
    }

    private static String dateString(LocalDate date) {
        return date == null ? "" : date.toString();
    }
}
