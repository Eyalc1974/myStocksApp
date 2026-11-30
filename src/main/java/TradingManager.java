import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.requests.GatewayIntent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * TradingManager - Unified trading manager supporting both fake/test and real trading modes
 * 
 * Features:
 * - Switch between fake (simulation) and real (Alpaca API) trading modes
 * - Configurable position sizes, stop-loss, take-profit
 * - Per-stock max loss limit ($30 default)
 * - Total capital limit ($5K default)
 * - Discord notifications for real trades
 */
public class TradingManager {
    
    private static Path CONFIG_PATH;
    private static TradingConfig config;
    private static AlpacaTradingClient alpacaClient;
    private static JDA discordJda;
    private static boolean initialized = false;
    
    // Base directory for data files - configurable via environment variable
    // Default: "." for local Windows development
    // Docker/Railway: Set DATA_DIR environment variable to appropriate path (e.g., "/data")
    private static final String DATA_DIR = System.getenv().getOrDefault("DATA_DIR", ".");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final double MAX_POSITION_NOTIONAL_USD = 1050.0;
    private static final ReentrantLock TRADE_EXECUTION_LOCK = new ReentrantLock();
    private static final Set<String> TRADED_TICKERS_TODAY = ConcurrentHashMap.newKeySet();
    private static final Path TRADED_TICKERS_FILE = Paths.get(DATA_DIR, "traded-tickers-today.json");
    private static final ActivePositionsStore BROKER_SNAPSHOT_STORE =
        new ActivePositionsStore(Paths.get(DATA_DIR, "finder-cache", "alpaca-broker-snapshot.json"));
    private static final ScheduledExecutorService ORDER_EXPIRY_EXECUTOR =
        Executors.newScheduledThreadPool(2, r -> {
            Thread thread = new Thread(r, "alpaca-order-expiry");
            thread.setDaemon(true);
            return thread;
        });
    private static String tradedTickersDate;
    private static boolean tradedTickersStateValid = true;
    private static volatile boolean orderExpirySweepStarted;

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class TradedTickersData {
        public String date;
        public Set<String> tickers = ConcurrentHashMap.newKeySet();
    }
    
    static {
        // Try to find config file in multiple locations
        String[] possiblePaths = {
            "trading-config.json",
            "./trading-config.json",
            "../trading-config.json",
            "../../trading-config.json"
        };
        
        for (String path : possiblePaths) {
            Path testPath = Paths.get(path);
            if (Files.exists(testPath)) {
                CONFIG_PATH = testPath.toAbsolutePath();
                System.out.println("[TradingManager] Found config at: " + CONFIG_PATH);
                break;
            }
        }
        
        if (CONFIG_PATH == null) {
            CONFIG_PATH = Paths.get("trading-config.json");
            System.err.println("[TradingManager] Config file not found, will use default path: " + CONFIG_PATH);
        }
    }
    
    /**
     * Set config path manually (useful for testing)
     */
    public static void setConfigPath(String path) {
        CONFIG_PATH = Paths.get(path);
        System.out.println("[TradingManager] Config path set to: " + CONFIG_PATH);
    }
    
    // Trading mode enum
    public enum TradingMode {
        FAKE,
        REAL
    }
    
    // Trade record for tracking
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TradeRecord {
        public String id;
        public String symbol;
        public TradingMode mode;
        public String side; // BUY or SELL
        public double quantity;
        public double price;
        public double totalValue;
        public String timestamp;
        public String status; // FILLED, PENDING, CANCELLED, FAILED
        public String orderId; // Alpaca order ID for real trades
        public String strategy;
        public double stopLossPrice;
        public double takeProfitPrice;
        public String exitReason;
        public double profitLoss;
        public double profitLossPct;
        
        public TradeRecord() {}
        
        public TradeRecord(String symbol, TradingMode mode, String side, double quantity, double price, String strategy) {
            this.id = java.util.UUID.randomUUID().toString();
            this.symbol = symbol;
            this.mode = mode;
            this.side = side;
            this.quantity = quantity;
            this.price = price;
            this.totalValue = quantity * price;
            this.timestamp = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            this.status = "PENDING";
            this.strategy = strategy;
        }
    }
    
    // Configuration class
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TradingConfig {
        public String description;
        public String tradingMode = "FAKE";
        
        public FakeTradingConfig fakeTrading = new FakeTradingConfig();
        public RealTradingConfig realTrading = new RealTradingConfig();
        public DiscordConfig discord = new DiscordConfig();
        public RiskManagementConfig riskManagement = new RiskManagementConfig();
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FakeTradingConfig {
        public boolean enabled = true;
        public double startingCapital = 5000.0;
        public double positionSize = 1000.0;
        public int maxPositions = 10;
        public double stopLossPct = 2.0;
        public double takeProfitPct = 4.0;
        public double trailingStopPct = 1.5;
        public double maxLossPerStock = 30.0;
        public String storePath = "daily-trading-sim.json";
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RealTradingConfig {
        public boolean enabled = false;
        public AlpacaConfig alpaca = new AlpacaConfig();
        public double startingCapital = 5000.0;
        public double positionSize = 1000.0;
        public int maxPositions = 10;
        public double stopLossPct = 2.0;
        public double takeProfitPct = 4.0;
        public double trailingStopPct = 1.5;
        public double maxLossPerStock = 30.0;
        public boolean useBracketOrders = true;
        public String storePath = "real-trading.json";
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AlpacaConfig {
        public String apiKey;
        public String apiSecret;
        public String baseUrl = "https://paper-api.alpaca.markets";
        public boolean usePaperTrading = true;
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DiscordConfig {
        public boolean enabled = true;
        public String webhookUrl;
        public String channelId;
        public boolean notifyOnBuy = true;
        public boolean notifyOnSell = true;
        public boolean notifyOnStopLoss = true;
        public boolean notifyOnTakeProfit = true;
        public boolean notifyOnError = true;
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RiskManagementConfig {
        public double maxDailyLossPct = 5.0;
        public double maxTotalLossPct = 10.0;
        public double maxPositionSizePct = 20.0;
        public boolean enableCircuitBreaker = true;
    }
    
    // Store for tracking trades
    private static final Map<String, TradeRecord> activeTrades = new ConcurrentHashMap<>();
    private static final List<TradeRecord> tradeHistory = new ArrayList<>();
    private static double currentCapital = 5000.0;
    private static double dailyLoss = 0.0;
    
    /**
     * Initialize the TradingManager
     */
    public static boolean initialize() {
        try {
            // Load configuration
            config = loadConfig();
            
            // Set current capital based on mode
            if (config.tradingMode.equals("REAL")) {
                currentCapital = config.realTrading.startingCapital;
                
                // Initialize Alpaca client if real trading is enabled
                String apiKey = config.realTrading.alpaca.apiKey;
                String apiSecret = config.realTrading.alpaca.apiSecret;
                boolean usePaperTrading = config.realTrading.alpaca.usePaperTrading;
                
                // Fallback to environment variables if config doesn't have credentials
                if ((apiKey == null || apiKey.isEmpty()) && System.getenv("ALPACA_API_KEY") != null) {
                    apiKey = System.getenv("ALPACA_API_KEY");
                    apiSecret = System.getenv("ALPACA_API_SECRET");
                    String paperTradingEnv = System.getenv("ALPACA_PAPER_TRADING");
                    if (paperTradingEnv != null) {
                        usePaperTrading = Boolean.parseBoolean(paperTradingEnv);
                    }
                    System.out.println("[TradingManager] Using Alpaca credentials from environment variables");
                }
                
                if (config.realTrading.enabled && apiKey != null && !apiKey.isEmpty()) {
                    alpacaClient = new AlpacaTradingClient(
                        apiKey,
                        apiSecret,
                        usePaperTrading
                    );
                    
                    if (!alpacaClient.initialize()) {
                        System.err.println("[TradingManager] Failed to initialize Alpaca client");
                        return false;
                    }
                    
                    // Get actual buying power from Alpaca
                    double alpacaBuyingPower = alpacaClient.getBuyingPower();
                    if (alpacaBuyingPower > 0) {
                        currentCapital = Math.min(currentCapital, alpacaBuyingPower);
                        System.out.println("[TradingManager] Using Alpaca buying power: $" + currentCapital);
                    }
                }
            } else {
                currentCapital = config.fakeTrading.startingCapital;
            }
            
            // Initialize Discord webhook if enabled
            if (config.discord.enabled && config.discord.webhookUrl != null 
                && !config.discord.webhookUrl.isEmpty()) {
                initializeDiscordWebhook();
            }
            
            initialized = true;
            startEntryOrderExpirySweep();
            System.out.println("[TradingManager] Initialized successfully in " + config.tradingMode + " mode");
            System.out.println("[TradingManager] Starting capital: $" + currentCapital);
            return true;
            
        } catch (Exception e) {
            System.err.println("[TradingManager] Initialization failed: " + e.getMessage());
            e.printStackTrace();
            return false;
        }
    }
    
    /**
     * Load configuration from file
     */
    private static TradingConfig loadConfig() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                ObjectMapper mapper = new ObjectMapper();
                return mapper.readValue(CONFIG_PATH.toFile(), TradingConfig.class);
            }
        } catch (Exception e) {
            System.err.println("[TradingManager] Error loading config: " + e.getMessage());
        }
        return new TradingConfig(); // Return default config
    }
    
    /**
     * Save configuration to file
     */
    public static boolean saveConfig() {
        try {
            ObjectMapper mapper = new ObjectMapper();
            mapper.writerWithDefaultPrettyPrinter().writeValue(CONFIG_PATH.toFile(), config);
            return true;
        } catch (Exception e) {
            System.err.println("[TradingManager] Error saving config: " + e.getMessage());
            return false;
        }
    }
    
    /**
     * Check if initialized
     */
    public static boolean isInitialized() {
        return initialized;
    }
    
    /**
     * Get current trading mode
     */
    public static TradingMode getTradingMode() {
        return TradingMode.valueOf(config.tradingMode);
    }
    
    /**
     * Check if in real trading mode
     */
    public static boolean isRealTrading() {
        return getTradingMode() == TradingMode.REAL && config.realTrading.enabled;
    }
    
    /**
     * Check if in fake trading mode
     */
    public static boolean isFakeTrading() {
        return getTradingMode() == TradingMode.FAKE && config.fakeTrading.enabled;
    }
    
    /**
     * Get current capital
     */
    public static double getCurrentCapital() {
        if (isRealTrading() && alpacaClient != null) {
            // Use portfolio value (total equity) instead of buying power
            // Buying power includes margin, equity is actual account value
            double portfolioValue = alpacaClient.getPortfolioValue();
            if (portfolioValue > 0) {
                return portfolioValue;
            }
            // Fallback to buying power if portfolio value unavailable
            return alpacaClient.getBuyingPower();
        }
        return currentCapital;
    }
    
    /**
     * Get account summary for monitoring
     */
    public static String getAccountSummary() {
        if (isRealTrading() && alpacaClient != null) {
            return alpacaClient.getAccountSummary();
        }
        return String.format("Simulation Mode - Capital: $%.2f", currentCapital);
    }
    
    /**
     * Check if account has sufficient funds for trading
     * Returns true if account value is above minimum threshold
     */
    public static boolean hasSufficientFunds(double minRequired) {
        double available = getCurrentCapital();
        boolean sufficient = available >= minRequired;
        System.out.println("[TradingManager] Funds check: available=$" + available + 
            ", required=$" + minRequired + ", sufficient=" + sufficient);
        return sufficient;
    }
    
    /**
     * Get position size for a trade
     * Uses ScoringConfig.investmentPerStock to sync with /settings page
     */
    public static double getPositionSize() {
        // Use the centralized investment per stock setting from ScoringConfig
        // This ensures /settings page controls both simulation and real trading
        return ScoringConfig.getInvestmentPerStock();
    }
    
    /**
     * Get max loss per stock
     */
    public static double getMaxLossPerStock() {
        if (isRealTrading()) {
            return config.realTrading.maxLossPerStock;
        }
        return config.fakeTrading.maxLossPerStock;
    }
    
    /**
     * Calculate stop-loss price based on entry price and max loss per stock
     */
    public static double calculateStopLossPrice(double entryPrice, double shares) {
        double maxLossPerStock = getMaxLossPerStock();
        double maxTotalLoss = maxLossPerStock * shares;
        double stopLossPct = (maxTotalLoss / (entryPrice * shares)) * 100;
        
        // Use the more restrictive of percentage-based or dollar-based stop loss
        double configStopLossPct = isRealTrading() ? config.realTrading.stopLossPct : config.fakeTrading.stopLossPct;
        double finalStopLossPct = Math.min(stopLossPct, configStopLossPct);
        
        // Ensure stop-loss is always below entry price (positive percentage)
        if (finalStopLossPct <= 0) {
            finalStopLossPct = configStopLossPct;
        }
        
        double stopLossPrice = entryPrice * (1 - finalStopLossPct / 100.0);
        // Round to 2 decimal places for Alpaca
        return Math.round(stopLossPrice * 100.0) / 100.0;
    }
    
    /**
     * Calculate take-profit price
     */
    public static double calculateTakeProfitPrice(double entryPrice) {
        double takeProfitPct = isRealTrading() ? config.realTrading.takeProfitPct : config.fakeTrading.takeProfitPct;
        double takeProfitPrice = entryPrice * (1 + takeProfitPct / 100.0);
        // Round to 2 decimal places for Alpaca
        return Math.round(takeProfitPrice * 100.0) / 100.0;
    }
    
    /**
     * Execute a buy order
     */
    public static TradeRecord buy(String symbol, double price, String strategy) {
        return buy(symbol, price, strategy, null, true);
    }
    
    /**
     * Execute a buy order with custom quantity
     */
    public static TradeRecord buy(String symbol, double price, String strategy, Double customQuantity) {
        return buy(symbol, price, strategy, customQuantity, true);
    }
    
    /**
     * Execute a swing trade buy with ATR-based risk management
     * Uses SwingRiskManager for volatility-adjusted sizing and structural stop loss
     */
    public static TradeRecord buySwing(String symbol, double currentPrice, double dailyAtr14, 
                                       double lowestLow3Days, String strategy) {
        if (!initialized) {
            System.err.println("[TradingManager] Not initialized");
            return null;
        }
        
        // Calculate order plan using SwingRiskManager
        SwingRiskManager.OrderPlan plan = SwingRiskManager.calculateSwingExit(
            symbol, currentPrice, dailyAtr14, lowestLow3Days
        );
        
        if (!plan.isAccepted()) {
            System.err.println("[TradingManager] Swing trade rejected for " + symbol + ": " + plan.rejectionReason);
            sendDiscordNotification("⚠️ **SWING TRADE REJECTED** - " + symbol + ": " + plan.rejectionReason);
            return null;
        }
        
        System.out.println("[TradingManager] Swing trade plan for " + symbol + ": " + plan.getSummary());
        
        return buy(symbol, currentPrice, strategy, (double) plan.shares, true,
            8, 2, plan.stopLossPrice, plan.takeProfitPrice);
    }
    
    /**
     * Execute a buy order with custom quantity and option to use limit order
     */
    public static TradeRecord buy(String symbol, double price, String strategy, Double customQuantity, boolean useLimitOrder) {
        return buy(symbol, price, strategy, customQuantity, useLimitOrder,
            isSwingStrategy(strategy) ? 8 : 5, isSwingStrategy(strategy) ? 2 : 1, null, null);
    }

    public static TradeRecord buy(String symbol, double price, String strategy, Double customQuantity,
            boolean useLimitOrder, int maxOpenPositions, int maxPerSector,
            Double suggestedStopLoss, Double suggestedTakeProfit) {
        TRADE_EXECUTION_LOCK.lock();
        try {
            return buyUnderExecutionLock(symbol, price, strategy, customQuantity, useLimitOrder,
                maxOpenPositions, maxPerSector, suggestedStopLoss, suggestedTakeProfit);
        } finally {
            TRADE_EXECUTION_LOCK.unlock();
        }
    }

    private static TradeRecord buyUnderExecutionLock(String symbol, double price, String strategy,
            Double customQuantity, boolean useLimitOrder, int maxOpenPositions, int maxPerSector,
            Double suggestedStopLoss, Double suggestedTakeProfit) {
        if (!initialized) {
            System.err.println("[TradingManager] Not initialized");
            return null;
        }
        if (symbol == null || !symbol.trim().matches("[A-Za-z0-9.\\-]{1,16}")
                || !Double.isFinite(price) || price <= 0) {
            System.err.println("[TradingManager] Rejecting invalid buy symbol or price");
            return null;
        }
        symbol = symbol.trim().toUpperCase();
        loadTradedTickersForToday();
        if (!tradedTickersStateValid) {
            System.err.println("[TradingManager] Same-day trade guard is unavailable; refusing buy for " + symbol);
            return null;
        }
        if (!AlpacaTradingClient.isRegularEntryTime()) {
            System.err.println("[TradingManager] Buy blocked outside 09:45-16:00 ET: " + symbol);
            return null;
        }
        if (TRADED_TICKERS_TODAY.contains(symbol)) {
            System.err.println("[TradingManager] Already traded " + symbol + " today; duplicate buy rejected");
            return null;
        }

        ActivePositionsStore.BrokerSnapshot brokerSnapshot = null;
        if (isRealTrading() && alpacaClient != null) {
            try {
                brokerSnapshot = BROKER_SNAPSHOT_STORE.syncWithAlpaca(alpacaClient);
                String candidateSector = sectorFor(symbol);
                Set<String> occupiedSymbols = new java.util.HashSet<>();
                Map<String, Integer> sectorCounts = new java.util.HashMap<>();
                for (JsonNode position : brokerSnapshot.positions) {
                    String heldSymbol = position.path("symbol").asText("").toUpperCase();
                    if (Math.abs(position.path("qty").asDouble(0)) <= 0) continue;
                    occupiedSymbols.add(heldSymbol);
                    sectorCounts.merge(sectorFor(heldSymbol), 1, Integer::sum);
                }
                for (JsonNode order : brokerSnapshot.openOrders) {
                    String orderedSymbol = order.path("symbol").asText("").toUpperCase();
                    if (orderedSymbol.isEmpty()) continue;
                    occupiedSymbols.add(orderedSymbol);
                    if (!"buy".equalsIgnoreCase(order.path("side").asText())) continue;
                    if (brokerSnapshot.positions.stream().noneMatch(p ->
                            orderedSymbol.equalsIgnoreCase(p.path("symbol").asText())
                                && Math.abs(p.path("qty").asDouble(0)) > 0)) {
                        sectorCounts.merge(sectorFor(orderedSymbol), 1, Integer::sum);
                    }
                }
                if (occupiedSymbols.contains(symbol)) {
                    System.err.println("[TradingManager] Already held or ordered " + symbol + "; buy rejected");
                    return null;
                }
                if (occupiedSymbols.size() >= maxOpenPositions) {
                    System.err.println("[TradingManager] Position cap reached (" + occupiedSymbols.size() +
                        "/" + maxOpenPositions + "); buy rejected for " + symbol);
                    return null;
                }
                if (sectorCounts.getOrDefault(candidateSector, 0) >= maxPerSector) {
                    System.err.println("[TradingManager] Sector cap reached for " + candidateSector +
                        "; buy rejected for " + symbol);
                    return null;
                }
            } catch (Exception e) {
                System.err.println("[TradingManager] Broker position/order sync failed; refusing buy: " + e.getMessage());
                return null;
            }
        }

        double configuredNotional = customQuantity != null ? customQuantity * price : getPositionSize();
        double limitPrice = roundPrice(price * 1.001);
        int maxAllowedShares = (int) Math.floor(MAX_POSITION_NOTIONAL_USD / Math.max(price, limitPrice));
        int calculatedShares = customQuantity != null
            ? (int) Math.floor(customQuantity)
            : (int) Math.floor(configuredNotional / price);
        int finalQuantity = Math.min(calculatedShares, maxAllowedShares);
        double positionSize = finalQuantity * price;
        if (finalQuantity <= 0 || finalQuantity * Math.max(price, limitPrice) > MAX_POSITION_NOTIONAL_USD) {
            System.err.println("[TradingManager] Buy rejected by $1,050 notional cap for " + symbol);
            return null;
        }
        if (customQuantity == null) {
            positionSize = Math.min(positionSize, configuredNotional);
        }

        double currentCapital = getCurrentCapital();
        System.out.println("[TradingManager] Account status before buy: " + getAccountSummary());
        double orderNotional = finalQuantity * limitPrice;
        if (orderNotional > currentCapital) {
            System.err.println("[TradingManager] Insufficient capital: need $" + orderNotional +
                ", have $" + currentCapital);
            sendDiscordNotification("❌ **BUY FAILED** - Insufficient capital for " + symbol + 
                " (need $" + orderNotional + ", have $" + currentCapital + ")");
            return null;
        }
        
        TradeRecord trade = new TradeRecord(symbol, getTradingMode(), "BUY", finalQuantity, price, strategy);
        trade.stopLossPrice = suggestedStopLoss != null ? suggestedStopLoss : calculateStopLossPrice(price, finalQuantity);
        trade.takeProfitPrice = suggestedTakeProfit != null ? suggestedTakeProfit : calculateTakeProfitPrice(price);
        
        if (isRealTrading() && alpacaClient != null) {
            // Validate ticker before placing order
            if (!alpacaClient.isTickerValid(symbol)) {
                System.err.println("[TradingManager] Ticker " + symbol + " is not valid or not active on Alpaca");
                sendDiscordNotification("❌ **BUY FAILED** - Ticker " + symbol + " is not valid or not active on Alpaca");
                return null;
            }
            
            // Execute real trade via Alpaca
            try {
                if (!reserveTickerForToday(symbol)) return null;
                JsonNode alpacaOrder = alpacaClient.buyLimitBracket(
                    symbol,
                    finalQuantity,
                    limitPrice,
                    trade.takeProfitPrice,
                    trade.stopLossPrice
                );
                
                if (alpacaOrder != null) {
                    trade.orderId = alpacaOrder.path("id").asText();
                    trade.status = alpacaOrder.path("status").asText();
                    System.out.println("[TradingManager] Real BUY order placed: " + trade.orderId);
                    scheduleOrderExpiry(trade.orderId);
                    
                    // Send Discord notification
                    sendDiscordNotification(buildBuyNotification(trade));
                } else {
                    sendDiscordNotification("❌ **BUY FAILED** - Alpaca returned null for " + symbol);
                    return null;
                }
            } catch (Exception e) {
                trade.status = "FAILED";
                String errorMsg = e.getMessage();
                System.err.println("[TradingManager] Real BUY failed for " + symbol + ": " + errorMsg);
                System.err.println("[TradingManager] Entry price: $" + price + ", Stop loss: $" + trade.stopLossPrice + ", Take profit: $" + trade.takeProfitPrice);
                sendDiscordNotification("❌ **BUY FAILED** - " + symbol + ": " + errorMsg);
                return null;
            }
        } else {
            // Fake trading - just record the trade
            if (!reserveTickerForToday(symbol)) return null;
            trade.status = "FILLED";
            currentCapital -= positionSize;
            System.out.println("[TradingManager] Fake BUY: " + symbol + " qty=" + finalQuantity + " price=" + price);
        }
        
        // Track the trade
        activeTrades.put(trade.id, trade);
        tradeHistory.add(trade);
        
        return trade;
    }

    private static boolean isSwingStrategy(String strategy) {
        if (strategy == null) return false;
        String normalized = strategy.toUpperCase();
        return normalized.contains("SWING") || normalized.startsWith("INST_")
            || normalized.contains("QUALITY_GROWTH") || normalized.contains("FUND_MOMENTUM");
    }

    private static String sectorFor(String symbol) {
        String sector = LongTermCandidateFinder.getSectorForTicker(symbol);
        return sector == null || sector.isBlank() ? "UNKNOWN" : sector.trim().toUpperCase();
    }

    private static double roundPrice(double price) {
        return Math.round(price * 100.0) / 100.0;
    }

    private static synchronized void loadTradedTickersForToday() {
        String today = LocalDate.now(NEW_YORK).toString();
        if (today.equals(tradedTickersDate)) return;
        TRADED_TICKERS_TODAY.clear();
        tradedTickersDate = today;
        tradedTickersStateValid = true;
        try {
            if (java.nio.file.Files.exists(TRADED_TICKERS_FILE)) {
                TradedTickersData data = new ObjectMapper().readValue(TRADED_TICKERS_FILE.toFile(), TradedTickersData.class);
                if (today.equals(data.date) && data.tickers != null) {
                    data.tickers.forEach(ticker -> TRADED_TICKERS_TODAY.add(ticker.toUpperCase()));
                }
            }
        } catch (Exception e) {
            System.err.println("[TradingManager] Could not load same-day trade guard: " + e.getMessage());
            tradedTickersStateValid = false;
        }
    }

    private static synchronized boolean reserveTickerForToday(String symbol) {
        loadTradedTickersForToday();
        if (!tradedTickersStateValid) return false;
        if (TRADED_TICKERS_TODAY.contains(symbol.toUpperCase())) return false;
        TRADED_TICKERS_TODAY.add(symbol.toUpperCase());
        try {
            Path parent = TRADED_TICKERS_FILE.getParent();
            if (parent != null) java.nio.file.Files.createDirectories(parent);
            TradedTickersData data = new TradedTickersData();
            data.date = tradedTickersDate;
            data.tickers = new java.util.HashSet<>(TRADED_TICKERS_TODAY);
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(TRADED_TICKERS_FILE.toFile(), data);
            return true;
        } catch (Exception e) {
            System.err.println("[TradingManager] Could not persist same-day trade guard: " + e.getMessage());
            tradedTickersStateValid = false;
            return false;
        }
    }

    public static AlpacaTradingClient getAlpacaClient() {
        return initialized && isRealTrading() ? alpacaClient : null;
    }

    public static boolean refreshBrokerSnapshot() {
        if (!initialized || !isRealTrading() || alpacaClient == null) return true;
        try {
            BROKER_SNAPSHOT_STORE.syncWithAlpaca(alpacaClient);
            return true;
        } catch (Exception e) {
            System.err.println("[TradingManager] Broker snapshot refresh failed: " + e.getMessage());
            return false;
        }
    }

    private static void scheduleOrderExpiry(String orderId) {
        ORDER_EXPIRY_EXECUTOR.schedule(() -> expireEntryOrder(orderId), 20, TimeUnit.MINUTES);
    }

    private static void startEntryOrderExpirySweep() {
        if (orderExpirySweepStarted) return;
        orderExpirySweepStarted = true;
        ORDER_EXPIRY_EXECUTOR.scheduleAtFixedRate(
            TradingManager::cancelStaleEntryOrders, 0, 1, TimeUnit.MINUTES);
    }

    private static void cancelStaleEntryOrders() {
        if (alpacaClient == null || !alpacaClient.isInitialized()) return;
        try {
            Instant expiryCutoff = Instant.now().minus(Duration.ofMinutes(20));
            for (JsonNode order : alpacaClient.getOpenOrdersOrThrow()) {
                if (!order.path("client_order_id").asText("").startsWith("mystocks-entry-")) continue;
                String createdAt = order.path("created_at").asText("");
                if (createdAt.isEmpty()) continue;
                Instant submittedAt = Instant.parse(createdAt);
                if (submittedAt.isBefore(expiryCutoff)) {
                    String orderId = order.path("id").asText("");
                    if (!orderId.isEmpty() && !alpacaClient.cancelOrder(orderId)) {
                        System.err.println("[TradingManager] Failed to cancel stale entry order " + orderId);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[TradingManager] Stale entry-order sweep failed: " + e.getMessage());
        }
    }

    private static void expireEntryOrder(String orderId) {
        if (alpacaClient == null) return;
        try {
            JsonNode order = alpacaClient.getOrderOrThrow(orderId);
            String status = order.path("status").asText("");
            if (!Set.of("new", "accepted", "pending_new", "partially_filled", "accepted_for_bidding")
                    .contains(status)) return;
            if (alpacaClient.cancelOrder(orderId)) return;
            System.err.println("[TradingManager] Failed to cancel expired entry order " + orderId + "; retrying");
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().startsWith("HTTP 404:")) return;
            System.err.println("[TradingManager] Could not verify expired entry order " +
                orderId + ": " + e.getMessage());
            if (alpacaClient.cancelOrder(orderId)) return;
        }
        ORDER_EXPIRY_EXECUTOR.schedule(() -> expireEntryOrder(orderId), 1, TimeUnit.MINUTES);
    }
    
    /**
     * Execute a sell order
     */
    public static TradeRecord sell(String symbol, double quantity, double price, String reason) {
        if (!initialized) {
            System.err.println("[TradingManager] Not initialized");
            return null;
        }
        
        TradeRecord trade = new TradeRecord(symbol, getTradingMode(), "SELL", quantity, price, "MANUAL");
        trade.exitReason = reason;
        
        if (isRealTrading() && alpacaClient != null) {
            // Execute real trade via Alpaca
            try {
                JsonNode alpacaOrder = alpacaClient.sellMarket(symbol, quantity);
                
                if (alpacaOrder != null) {
                    trade.orderId = alpacaOrder.path("id").asText();
                    trade.status = alpacaOrder.path("status").asText();
                    trade.quantity = alpacaOrder.path("qty").asDouble(quantity);
                    System.out.println("[TradingManager] Real SELL order placed: " + trade.orderId +
                        " | qty=" + trade.quantity);
                    
                    // Send Discord notification
                    sendDiscordNotification(buildSellNotification(trade));
                } else {
                    trade.status = "FAILED";
                    sendDiscordNotification("❌ **SELL FAILED** - Alpaca returned null for " + symbol);
                    return null;
                }
            } catch (Exception e) {
                trade.status = "FAILED";
                System.err.println("[TradingManager] Real SELL failed: " + e.getMessage());
                sendDiscordNotification("❌ **SELL FAILED** - " + symbol + ": " + e.getMessage());
                return null;
            }
        } else {
            // Fake trading
            trade.status = "FILLED";
            currentCapital += quantity * price;
            System.out.println("[TradingManager] Fake SELL: " + symbol + " qty=" + quantity + " price=" + price);
        }
        
        tradeHistory.add(trade);
        return trade;
    }
    
    /**
     * Close a position by trade ID
     */
    public static boolean closePosition(String tradeId, String reason) {
        TradeRecord trade = activeTrades.get(tradeId);
        if (trade == null) {
            System.err.println("[TradingManager] Trade not found: " + tradeId);
            return false;
        }
        
        if (isRealTrading() && alpacaClient != null) {
            try {
                JsonNode closeOrder = alpacaClient.closePosition(trade.symbol);
                if (closeOrder == null) return false;
                sendDiscordNotification(buildCloseNotification(trade, reason));
            } catch (Exception e) {
                System.err.println("[TradingManager] Failed to close position: " + e.getMessage());
                return false;
            }
        }
        
        activeTrades.remove(tradeId);
        return true;
    }
    
    /**
     * Get all active trades
     */
    public static List<TradeRecord> getActiveTrades() {
        return new ArrayList<>(activeTrades.values());
    }
    
    /**
     * Get trade history
     */
    public static List<TradeRecord> getTradeHistory() {
        return new ArrayList<>(tradeHistory);
    }
    
    /**
     * Initialize Discord webhook
     */
    private static void initializeDiscordWebhook() {
        // Webhook is handled via HTTP, not JDA bot
        System.out.println("[TradingManager] Discord webhook configured");
    }
    
    /**
     * Send Discord notification via webhook
     */
    private static void sendDiscordNotification(String message) {
        if (!config.discord.enabled || config.discord.webhookUrl == null 
            || config.discord.webhookUrl.isEmpty()) {
            return;
        }
        
        try {
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(config.discord.webhookUrl))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"content\": \"" + message.replace("\"", "\\\"") + "\"}"
                ))
                .build();
            
            client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            System.err.println("[TradingManager] Discord notification failed: " + e.getMessage());
        }
    }
    
    /**
     * Build buy notification message
     */
    private static String buildBuyNotification(TradeRecord trade) {
        return String.format(
            "🟢 **BUY ORDER PLACED**\n" +
            "Symbol: %s\n" +
            "Quantity: %.2f\n" +
            "Price: $%.2f\n" +
            "Total: $%.2f\n" +
            "Stop Loss: $%.2f\n" +
            "Take Profit: $%.2f\n" +
            "Strategy: %s\n" +
            "Order ID: %s",
            trade.symbol, trade.quantity, trade.price, trade.totalValue,
            trade.stopLossPrice, trade.takeProfitPrice, trade.strategy, trade.orderId
        );
    }
    
    /**
     * Build sell notification message
     */
    private static String buildSellNotification(TradeRecord trade) {
        return String.format(
            "🔴 **SELL ORDER PLACED**\n" +
            "Symbol: %s\n" +
            "Quantity: %.2f\n" +
            "Price: $%.2f\n" +
            "Total: $%.2f\n" +
            "Reason: %s\n" +
            "Order ID: %s",
            trade.symbol, trade.quantity, trade.price, trade.totalValue,
            trade.exitReason, trade.orderId
        );
    }
    
    /**
     * Build close notification message
     */
    private static String buildCloseNotification(TradeRecord trade, String reason) {
        return String.format(
            "⚠️ **POSITION CLOSED**\n" +
            "Symbol: %s\n" +
            "Reason: %s\n" +
            "Entry Price: $%.2f\n" +
            "Exit Price: $%.2f\n" +
            "P/L: $%.2f (%.2f%%)",
            trade.symbol, reason, trade.price, trade.price,
            trade.profitLoss, trade.profitLossPct
        );
    }
    
    /**
     * Shutdown the TradingManager
     */
    public static void shutdown() {
        if (alpacaClient != null) {
            alpacaClient.shutdown();
        }
        if (discordJda != null) {
            discordJda.shutdown();
        }
        initialized = false;
        System.out.println("[TradingManager] Shutdown complete");
    }
    
    /**
     * Get configuration
     */
    public static TradingConfig getConfig() {
        if (config == null) {
            config = loadConfig();
        }
        return config;
    }
}
