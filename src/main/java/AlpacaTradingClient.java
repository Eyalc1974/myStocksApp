import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * AlpacaTradingClient - Handles real trading operations via Alpaca API using HTTP requests
 * 
 * Supports:
 * - Buy/Sell orders with market and limit types
 * - Bracket orders with take-profit and stop-loss
 * - Position management
 * - Account information retrieval
 */
public class AlpacaTradingClient {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final ReentrantLock SELL_ORDER_LOCK = new ReentrantLock();
    
    private String apiKey;
    private String apiSecret;
    private String baseUrl;
    private boolean usePaperTrading;
    private boolean initialized = false;
    private HttpClient httpClient;
    private ObjectMapper objectMapper;
    
    public AlpacaTradingClient(String apiKey, String apiSecret, boolean usePaperTrading) {
        this.apiKey = apiKey;
        this.apiSecret = apiSecret;
        this.usePaperTrading = usePaperTrading;
        this.baseUrl = usePaperTrading ? "https://paper-api.alpaca.markets" : "https://api.alpaca.markets";
        this.httpClient = HttpClient.newHttpClient();
        this.objectMapper = new ObjectMapper();
    }
    
    public boolean initialize() {
        try {
            // Test connection by getting account info
            JsonNode account = getAccount();
            if (account != null) {
                initialized = true;
                System.out.println("[AlpacaTradingClient] Successfully connected to Alpaca " + 
                    (usePaperTrading ? "Paper Trading" : "Live Trading"));
                System.out.println("[AlpacaTradingClient] Account ID: " + account.path("id").asText());
                System.out.println("[AlpacaTradingClient] Buying Power: $" + account.path("buying_power").asText());
                return true;
            }
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Failed to initialize: " + e.getMessage());
            e.printStackTrace();
        }
        return false;
    }
    
    public boolean isInitialized() {
        return initialized;
    }
    
    /**
     * Get account information
     */
    public JsonNode getAccount() throws Exception {
        return get("/v2/account");
    }
    
    /**
     * Get current buying power
     */
    public double getBuyingPower() {
        try {
            JsonNode account = getAccount();
            String buyingPower = account.path("buying_power").asText();
            return buyingPower != null && !buyingPower.isEmpty() ? Double.parseDouble(buyingPower) : 0.0;
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting buying power: " + e.getMessage());
            return 0.0;
        }
    }
    
    /**
     * Get current cash balance
     */
    public double getCashBalance() {
        try {
            JsonNode account = getAccount();
            String cash = account.path("cash").asText();
            return cash != null && !cash.isEmpty() ? Double.parseDouble(cash) : 0.0;
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting cash balance: " + e.getMessage());
            return 0.0;
        }
    }
    
    /**
     * Get portfolio equity (total account value including positions)
     */
    public double getPortfolioValue() {
        try {
            JsonNode account = getAccount();
            String equity = account.path("equity").asText();
            return equity != null && !equity.isEmpty() ? Double.parseDouble(equity) : 0.0;
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting portfolio value: " + e.getMessage());
            return 0.0;
        }
    }
    
    /**
     * Get account summary (cash, equity, buying power)
     */
    public String getAccountSummary() {
        try {
            JsonNode account = getAccount();
            double cash = account.path("cash").asDouble();
            double equity = account.path("equity").asDouble();
            double buyingPower = account.path("buying_power").asDouble();
            double longMarketValue = account.path("long_market_value").asDouble();
            
            return String.format(
                "Account Summary:\n" +
                "  Cash: $%.2f\n" +
                "  Equity: $%.2f\n" +
                "  Buying Power: $%.2f\n" +
                "  Long Market Value: $%.2f\n" +
                "  P/L: $%.2f",
                cash, equity, buyingPower, longMarketValue, (equity - cash)
            );
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting account summary: " + e.getMessage());
            return "Error: " + e.getMessage();
        }
    }
    
    /**
     * Get all open positions
     */
    public List<JsonNode> getOpenPositions() {
        try {
            JsonNode response = get("/v2/positions");
            List<JsonNode> positions = new ArrayList<>();
            if (response.isArray()) {
                for (JsonNode node : response) {
                    positions.add(node);
                }
            }
            return positions;
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting positions: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    public List<JsonNode> getOpenPositionsOrThrow() throws Exception {
        return toJsonList(get("/v2/positions"));
    }
    
    /**
     * Get all orders
     */
    public List<JsonNode> getAllOrders() {
        try {
            JsonNode response = get("/v2/orders");
            List<JsonNode> orders = new ArrayList<>();
            if (response.isArray()) {
                for (JsonNode node : response) {
                    orders.add(node);
                }
            }
            return orders;
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting orders: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    public List<JsonNode> getOpenOrdersOrThrow() throws Exception {
        return toJsonList(get("/v2/orders?status=open&nested=false"));
    }

    public List<JsonNode> getClosedOrdersOrThrow() throws Exception {
        List<JsonNode> orders = new ArrayList<>();
        Set<String> pageTokens = new java.util.HashSet<>();
        String pageToken = null;
        while (true) {
            String path = "/v2/orders?status=closed&limit=500&nested=true&direction=desc";
            if (pageToken != null) {
                path += "&page_token=" + URLEncoder.encode(pageToken, StandardCharsets.UTF_8);
            }
            List<JsonNode> page = toJsonList(get(path));
            orders.addAll(page);
            if (page.size() < 500) return orders;

            String nextPageToken = page.get(page.size() - 1).path("id").asText("");
            if (nextPageToken.isBlank() || !pageTokens.add(nextPageToken)) {
                throw new IllegalStateException("Alpaca closed-order pagination returned an invalid cursor");
            }
            pageToken = nextPageToken;
        }
    }

    private List<JsonNode> toJsonList(JsonNode response) {
        List<JsonNode> items = new ArrayList<>();
        if (response != null && response.isArray()) {
            response.forEach(items::add);
        }
        return items;
    }
    
    /**
     * Place a market buy order
     */
    public JsonNode buyMarket(String symbol, double quantity) throws Exception {
        return buyMarket(symbol, quantity, "day");
    }
    
    /**
     * Place a market buy order with specified time in force
     */
    public JsonNode buyMarket(String symbol, double quantity, String timeInForce) throws Exception {
        throw new IllegalStateException("Market BUY orders are disabled; use a capped limit order");
    }
    
    /**
     * Place a limit buy order
     */
    public JsonNode buyLimit(String symbol, double quantity, double limitPrice) throws Exception {
        return buyLimit(symbol, quantity, limitPrice, "day");
    }
    
    /**
     * Place a limit buy order with specified time in force
     */
    public JsonNode buyLimit(String symbol, double quantity, double limitPrice, String timeInForce) throws Exception {
        if (!initialized) {
            throw new IllegalStateException("Alpaca client not initialized");
        }
        
        validateBuyOrder(symbol, quantity, limitPrice);
        if (!isRegularEntryTime()) {
            throw new IllegalStateException("Buy orders are blocked outside 09:45-16:00 ET");
        }
        requireBrokerMarketOpen();
        System.out.println("[AlpacaTradingClient] Placing limit BUY order: " + symbol + " qty=" + quantity + 
            " limit=" + limitPrice);
        
        Map<String, Object> orderData = new HashMap<>();
        orderData.put("symbol", symbol);
        orderData.put("qty", quantity);
        orderData.put("side", "buy");
        orderData.put("type", "limit");
        orderData.put("time_in_force", timeInForce);
        orderData.put("limit_price", limitPrice);
        orderData.put("client_order_id", newEntryClientOrderId());
        
        return post("/v2/orders", orderData);
    }

    public JsonNode buyLimitBracket(String symbol, double quantity, double limitPrice,
            double takeProfitPrice, double stopLossPrice) throws Exception {
        if (!initialized) {
            throw new IllegalStateException("Alpaca client not initialized");
        }
        if (!isRegularEntryTime()) {
            throw new IllegalStateException("Buy orders are blocked outside 09:45-16:00 ET");
        }
        requireBrokerMarketOpen();
        validateBuyOrder(symbol, quantity, limitPrice);
        if (!Double.isFinite(takeProfitPrice) || !Double.isFinite(stopLossPrice)
                || takeProfitPrice <= limitPrice || stopLossPrice <= 0 || stopLossPrice >= limitPrice) {
            throw new IllegalArgumentException("Invalid bracket take-profit or stop-market price");
        }

        Map<String, Object> orderData = new HashMap<>();
        orderData.put("symbol", symbol);
        orderData.put("qty", quantity);
        orderData.put("side", "buy");
        orderData.put("type", "limit");
        orderData.put("time_in_force", "gtc");
        orderData.put("limit_price", roundPrice(limitPrice));
        orderData.put("client_order_id", newEntryClientOrderId());
        orderData.put("order_class", "bracket");
        orderData.put("take_profit", Map.of("limit_price", roundPrice(takeProfitPrice)));
        orderData.put("stop_loss", Map.of("stop_price", roundPrice(stopLossPrice)));
        return post("/v2/orders", orderData);
    }
    
    /**
     * Place a market sell order
     */
    public JsonNode sellMarket(String symbol, double quantity) throws Exception {
        return sellMarket(symbol, quantity, "day");
    }
    
    /**
     * Place a market sell order with specified time in force
     */
    public JsonNode sellMarket(String symbol, double quantity, String timeInForce) throws Exception {
        if (!initialized) {
            throw new IllegalStateException("Alpaca client not initialized");
        }
        SELL_ORDER_LOCK.lock();
        try {
            double safeQuantity = getSellableQuantity(symbol, quantity);
            if (safeQuantity <= 0) return null;
            requireRegularSellTime();
            requireBrokerMarketOpen();
            System.out.println("[AlpacaTradingClient] Placing market SELL order: " + symbol + " qty=" + safeQuantity);

            Map<String, Object> orderData = new HashMap<>();
            orderData.put("symbol", symbol);
            orderData.put("qty", safeQuantity);
            orderData.put("side", "sell");
            orderData.put("type", "market");
            orderData.put("time_in_force", timeInForce);
            return post("/v2/orders", orderData);
        } finally {
            SELL_ORDER_LOCK.unlock();
        }
    }
    
    /**
     * Place a limit sell order
     */
    public JsonNode sellLimit(String symbol, double quantity, double limitPrice) throws Exception {
        return sellLimit(symbol, quantity, limitPrice, "day");
    }
    
    /**
     * Place a limit sell order with specified time in force
     */
    public JsonNode sellLimit(String symbol, double quantity, double limitPrice, String timeInForce) throws Exception {
        if (!initialized) {
            throw new IllegalStateException("Alpaca client not initialized");
        }
        
        SELL_ORDER_LOCK.lock();
        try {
            double safeQuantity = getSellableQuantity(symbol, quantity);
            if (safeQuantity <= 0) return null;
            requireRegularSellTime();
            requireBrokerMarketOpen();
            System.out.println("[AlpacaTradingClient] Placing limit SELL order: " + symbol + " qty=" + safeQuantity +
                " limit=" + limitPrice);

            Map<String, Object> orderData = new HashMap<>();
            orderData.put("symbol", symbol);
            orderData.put("qty", safeQuantity);
            orderData.put("side", "sell");
            orderData.put("type", "limit");
            orderData.put("time_in_force", timeInForce);
            orderData.put("limit_price", limitPrice);
            return post("/v2/orders", orderData);
        } finally {
            SELL_ORDER_LOCK.unlock();
        }
    }
    
    /**
     * Place a bracket order with take-profit and stop-loss
     */
    public JsonNode placeBracketOrder(String symbol, double quantity, String side, 
            double takeProfitPrice, double stopLossPrice, Double stopLossLimitPrice) throws Exception {
        if (!initialized) {
            throw new IllegalStateException("Alpaca client not initialized");
        }
        if ("buy".equalsIgnoreCase(side)) {
            throw new IllegalStateException("Market-entry bracket orders are disabled; use buyLimitBracket");
        }
        if (!"sell".equalsIgnoreCase(side)) {
            throw new IllegalArgumentException("Bracket side must be sell");
        }

        SELL_ORDER_LOCK.lock();
        try {
            double safeQuantity = getSellableQuantity(symbol, quantity);
            if (safeQuantity <= 0) return null;
            requireRegularSellTime();
            requireBrokerMarketOpen();

            System.out.println("[AlpacaTradingClient] Placing BRACKET order: " + symbol + " qty=" + safeQuantity +
                " side=" + side + " TP=" + takeProfitPrice + " SL=" + stopLossPrice);

            Map<String, Object> orderData = new HashMap<>();
            orderData.put("symbol", symbol);
            orderData.put("qty", safeQuantity);
            orderData.put("side", side);
            orderData.put("type", "market");
            orderData.put("time_in_force", "day");
            orderData.put("order_class", "bracket");
            orderData.put("take_profit", Map.of("limit_price", takeProfitPrice));
            orderData.put("stop_loss", Map.of("stop_price", stopLossPrice));
            return post("/v2/orders", orderData);
        } finally {
            SELL_ORDER_LOCK.unlock();
        }
    }
    
    /**
     * Place a bracket buy order (market entry with TP and SL)
     */
    public JsonNode buyBracket(String symbol, double quantity, double takeProfitPrice, 
            double stopLossPrice, Double stopLossLimitPrice) throws Exception {
        double currentPrice = getCurrentPrice(symbol);
        if (currentPrice <= 0) throw new IllegalStateException("Could not fetch a current price for " + symbol);
        return buyLimitBracket(symbol, quantity, roundPrice(currentPrice * 1.001), takeProfitPrice, stopLossPrice);
    }
    
    /**
     * Cancel an order by ID
     */
    public boolean cancelOrder(String orderId) {
        try {
            delete("/v2/orders/" + orderId);
            System.out.println("[AlpacaTradingClient] Cancelled order: " + orderId);
            return true;
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Failed to cancel order " + orderId + ": " + e.getMessage());
            return false;
        }
    }
    
    /**
     * Cancel all open orders
     */
    public int cancelAllOrders() {
        try {
            delete("/v2/orders");
            System.out.println("[AlpacaTradingClient] Cancelled all orders");
            return 1;
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Failed to cancel all orders: " + e.getMessage());
            return 0;
        }
    }
    
    /**
     * Close a position (sell all shares)
     */
    public JsonNode closePosition(String symbol) throws Exception {
        double heldQuantity = getLongPositionQuantity(symbol);
        if (heldQuantity <= 0) {
            System.err.println("[AlpacaTradingClient] Refusing to close " + symbol + ": no long position is held");
            return null;
        }
        return sellMarket(symbol, heldQuantity);
    }
    
    /**
     * Get current price for a symbol (using latest bar)
     */
    public double getCurrentPrice(String symbol) {
        try {
            // Try snapshot endpoint first
            JsonNode snapshot = get("/v2/stocks/" + symbol + "/snapshot");
            if (snapshot != null) {
                JsonNode latestTrade = snapshot.path("latestTrade");
                if (latestTrade != null && !latestTrade.isMissingNode()) {
                    return latestTrade.path("p").asDouble();
                }
            }
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Snapshot endpoint failed for " + symbol + ", trying bars...");
        }
        
        try {
            // Fallback to bars endpoint
            JsonNode bars = get("/v2/stocks/" + symbol + "/bars?timeframe=1Min&limit=1");
            if (bars != null && bars.has("bars") && bars.get("bars").isArray()) {
                JsonNode barArray = bars.get("bars");
                if (barArray.size() > 0) {
                    JsonNode latestBar = barArray.get(0);
                    return latestBar.path("c").asDouble(); // Close price
                }
            }
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting current price for " + symbol + ": " + e.getMessage());
        }
        return 0.0;
    }
    
    /**
     * Get position for a specific symbol
     */
    public JsonNode getPosition(String symbol) {
        try {
            return get("/v2/positions/" + symbol);
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting position for " + symbol + ": " + e.getMessage());
            return null;
        }
    }

    public JsonNode getPositionOrThrow(String symbol) throws Exception {
        validateSymbol(symbol);
        try {
            return get("/v2/positions/" + symbol.trim().toUpperCase());
        } catch (RuntimeException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("HTTP 404:")) return null;
            throw e;
        }
    }

    public double getLongPositionQuantity(String symbol) throws Exception {
        JsonNode position = getPositionOrThrow(symbol);
        if (position == null || !"long".equalsIgnoreCase(position.path("side").asText("long"))) return 0;
        double quantity = position.path("qty").asDouble(0);
        return Math.max(0, quantity);
    }

    private double getSellableQuantity(String symbol, double requestedQuantity) throws Exception {
        validateSymbol(symbol);
        if (!Double.isFinite(requestedQuantity) || requestedQuantity <= 0) {
            System.err.println("[AlpacaTradingClient] Refusing invalid sell quantity for " + symbol + ": " + requestedQuantity);
            return 0;
        }
        double heldQuantity = getLongPositionQuantity(symbol);
        if (heldQuantity <= 0) {
            System.err.println("[AlpacaTradingClient] Refusing SELL for " + symbol + ": no long position is held");
            return 0;
        }

        double pendingSellQuantity = 0;
        for (JsonNode order : getOpenOrdersOrThrow()) {
            if (symbol.equalsIgnoreCase(order.path("symbol").asText())
                    && "sell".equalsIgnoreCase(order.path("side").asText())) {
                pendingSellQuantity += Math.max(0,
                    order.path("qty").asDouble(0) - order.path("filled_qty").asDouble(0));
            }
        }
        double clampedQuantity = clampSellQuantity(requestedQuantity, heldQuantity, pendingSellQuantity);
        if (clampedQuantity <= 0) {
            System.err.println("[AlpacaTradingClient] Refusing duplicate SELL for " + symbol +
                ": held=" + heldQuantity + ", already ordered=" + pendingSellQuantity);
            return 0;
        }
        if (clampedQuantity < requestedQuantity) {
            System.err.println("[AlpacaTradingClient] Clamped SELL for " + symbol + " from " +
                requestedQuantity + " to " + clampedQuantity + " shares (available long quantity)");
        }
        return clampedQuantity;
    }

    static double clampSellQuantity(double requestedQuantity, double heldQuantity, double pendingSellQuantity) {
        if (!Double.isFinite(requestedQuantity) || requestedQuantity <= 0
                || !Double.isFinite(heldQuantity) || heldQuantity <= 0
                || !Double.isFinite(pendingSellQuantity) || pendingSellQuantity < 0) {
            return 0;
        }
        return Math.min(requestedQuantity, Math.max(0, heldQuantity - pendingSellQuantity));
    }

    public static boolean isRegularEntryTime() {
        ZonedDateTime now = ZonedDateTime.now(NEW_YORK);
        LocalTime time = now.toLocalTime();
        return isWeekday(now) && !time.isBefore(LocalTime.of(9, 45)) && time.isBefore(LocalTime.of(16, 0));
    }

    public static boolean isRegularMarketTime() {
        ZonedDateTime now = ZonedDateTime.now(NEW_YORK);
        LocalTime time = now.toLocalTime();
        return isWeekday(now) && !time.isBefore(LocalTime.of(9, 30)) && time.isBefore(LocalTime.of(16, 0));
    }

    public boolean isBrokerMarketOpen() throws Exception {
        return get("/v2/clock").path("is_open").asBoolean(false);
    }

    private void requireBrokerMarketOpen() throws Exception {
        if (!isBrokerMarketOpen()) {
            throw new IllegalStateException("Alpaca reports the market is closed; order submission aborted");
        }
    }

    private static boolean isRegularSellTime() {
        ZonedDateTime now = ZonedDateTime.now(NEW_YORK);
        LocalTime time = now.toLocalTime();
        return isWeekday(now) && !time.isBefore(LocalTime.of(9, 35)) && time.isBefore(LocalTime.of(16, 0));
    }

    private static boolean isWeekday(ZonedDateTime now) {
        DayOfWeek day = now.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
    }

    private static void requireRegularSellTime() {
        if (!isRegularSellTime()) {
            throw new IllegalStateException("Sell orders are blocked outside 09:35-16:00 ET");
        }
    }

    private static void validateSymbol(String symbol) {
        if (symbol == null || !symbol.trim().matches("[A-Za-z0-9.\\-]{1,16}")) {
            throw new IllegalArgumentException("Invalid ticker symbol");
        }
    }

    private static double roundPrice(double price) {
        return Math.round(price * 100.0) / 100.0;
    }

    private static void validateBuyOrder(String symbol, double quantity, double limitPrice) {
        validateSymbol(symbol);
        if (!Double.isFinite(quantity) || quantity <= 0 || !Double.isFinite(limitPrice) || limitPrice <= 0
                || quantity * limitPrice > 1050.0) {
            throw new IllegalArgumentException("Buy order exceeds the $1,050 notional cap or has invalid sizing");
        }
    }

    private static String newEntryClientOrderId() {
        return "mystocks-entry-" + UUID.randomUUID().toString().replace("-", "");
    }
    
    /**
     * Check if we have an open position for a symbol
     */
    public boolean hasPosition(String symbol) {
        return getPosition(symbol) != null;
    }
    
    /**
     * Get list of ticker symbols for all open positions
     */
    public List<String> getOwnedTickers() {
        List<String> tickers = new ArrayList<>();
        List<JsonNode> positions = getOpenPositions();
        for (JsonNode position : positions) {
            String symbol = position.path("symbol").asText();
            if (symbol != null && !symbol.isEmpty()) {
                tickers.add(symbol);
            }
        }
        return tickers;
    }
    
    /**
     * Get order by ID
     */
    public JsonNode getOrder(String orderId) {
        try {
            return get("/v2/orders/" + orderId);
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error getting order " + orderId + ": " + e.getMessage());
            return null;
        }
    }

    public JsonNode getOrderOrThrow(String orderId) throws Exception {
        if (orderId == null || !orderId.matches("[A-Za-z0-9-]{1,64}")) {
            throw new IllegalArgumentException("Invalid order ID");
        }
        return get("/v2/orders/" + orderId);
    }
    
    /**
     * Check if a ticker is valid and active on Alpaca
     */
    public boolean isTickerValid(String symbol) {
        try {
            JsonNode asset = get("/v2/assets/" + symbol);
            if (asset != null && asset.has("status")) {
                String status = asset.path("status").asText();
                boolean isActive = "active".equals(status);
                boolean isTradable = asset.has("tradable") && asset.path("tradable").asBoolean();
                System.out.println("[AlpacaTradingClient] Ticker " + symbol + " status: " + status + ", tradable: " + isTradable);
                return isActive && isTradable;
            }
            return false;
        } catch (Exception e) {
            System.err.println("[AlpacaTradingClient] Error validating ticker " + symbol + ": " + e.getMessage());
            return false;
        }
    }

    public java.util.Set<String> getActiveTradableSymbols() throws Exception {
        if (!initialized) {
            throw new IllegalStateException("Alpaca client not initialized");
        }
        JsonNode assets = get("/v2/assets?status=active&tradable=true");
        if (assets == null || !assets.isArray()) {
            throw new IllegalStateException("Alpaca active-assets response is not an array");
        }
        java.util.Set<String> symbols = new java.util.HashSet<>();
        for (JsonNode asset : assets) {
            String symbol = asset.path("symbol").asText("").trim().toUpperCase();
            String status = asset.path("status").asText("");
            boolean tradable = asset.path("tradable").asBoolean(false);
            String assetClass = asset.path("class").asText("us_equity");
            if (!symbol.isEmpty() && "active".equalsIgnoreCase(status) && tradable
                && "us_equity".equalsIgnoreCase(assetClass)) {
                symbols.add(symbol);
            }
        }
        if (symbols.isEmpty()) {
            throw new IllegalStateException("Alpaca active-assets response contained no tradable US equities");
        }
        return symbols;
    }
    
    /**
     * Shutdown the client
     */
    public void shutdown() {
        httpClient = null;
        initialized = false;
        System.out.println("[AlpacaTradingClient] Shutdown complete");
    }
    
    // HTTP Helper Methods
    
    private JsonNode get(String endpoint) throws Exception {
        System.out.println("[AlpacaTradingClient] GET: " + baseUrl + endpoint);
        
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + endpoint))
            .header("APCA-API-KEY-ID", apiKey)
            .header("APCA-API-SECRET-KEY", apiSecret)
            .header("Accept", "application/json")
            .GET()
            .build();
        
        HttpResponse<String> response = httpClient.send(request, 
            HttpResponse.BodyHandlers.ofString());
        
        System.out.println("[AlpacaTradingClient] Response status: " + response.statusCode());
        
        if (response.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + response.statusCode() + ": " + response.body());
        }
        
        return objectMapper.readTree(response.body());
    }
    
    private JsonNode post(String endpoint, Map<String, Object> data) throws Exception {
        String jsonBody = objectMapper.writeValueAsString(data);
        
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + endpoint))
            .header("APCA-API-KEY-ID", apiKey)
            .header("APCA-API-SECRET-KEY", apiSecret)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
            .build();
        
        HttpResponse<String> response = httpClient.send(request, 
            HttpResponse.BodyHandlers.ofString());
        
        if (response.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + response.statusCode() + ": " + response.body());
        }
        
        return objectMapper.readTree(response.body());
    }
    
    private JsonNode delete(String endpoint) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + endpoint))
            .header("APCA-API-KEY-ID", apiKey)
            .header("APCA-API-SECRET-KEY", apiSecret)
            .header("Accept", "application/json")
            .DELETE()
            .build();
        
        HttpResponse<String> response = httpClient.send(request, 
            HttpResponse.BodyHandlers.ofString());
        
        if (response.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + response.statusCode() + ": " + response.body());
        }
        
        return objectMapper.readTree(response.body());
    }
    
    /**
     * Configuration class for Alpaca settings
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AlpacaConfig {
        public String apiKey;
        public String apiSecret;
        public String baseUrl;
        public boolean usePaperTrading = true;
    }
}
