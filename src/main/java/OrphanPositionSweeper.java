import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

public final class OrphanPositionSweeper {

    private OrphanPositionSweeper() {}

    public static void sweepDuringMarketHours() {
        if (!AlpacaTradingClient.isRegularMarketTime()) return;
        AlpacaTradingClient client = TradingManager.getAlpacaClient();
        if (client == null) return;

        try {
            if (!client.isBrokerMarketOpen()) return;
            List<JsonNode> positions = client.getOpenPositionsOrThrow();
            List<JsonNode> openOrders = client.getOpenOrdersOrThrow();
            for (JsonNode position : positions) {
                String symbol = position.path("symbol").asText("");
                if (symbol.isEmpty() || !"long".equalsIgnoreCase(position.path("side").asText("long"))) continue;

                double quantity = Math.max(0, position.path("qty").asDouble(0));
                if (quantity <= 0) continue;

                List<JsonNode> symbolOrders = new ArrayList<>();
                for (JsonNode order : openOrders) {
                    if (symbol.equalsIgnoreCase(order.path("symbol").asText(""))) symbolOrders.add(order);
                }

                double stopQuantity = 0;
                for (JsonNode order : symbolOrders) {
                    String type = order.path("type").asText("");
                    if ("sell".equalsIgnoreCase(order.path("side").asText())
                            && "stop".equalsIgnoreCase(type)) {
                        stopQuantity += Math.max(0,
                            order.path("qty").asDouble(0) - order.path("filled_qty").asDouble(0));
                    }
                }
                boolean missingProtectiveStop = stopQuantity < quantity;
                boolean lossLimitReached = position.path("unrealized_plpc").asDouble(0) <= -0.06;
                if (!missingProtectiveStop && !lossLimitReached) continue;

                String reason = lossLimitReached ? "unrealized loss reached -6%" : "protective stop missing";
                System.err.println("[OrphanPositionSweeper] Closing " + symbol + " (" + reason + ")");

                for (JsonNode order : symbolOrders) {
                    String type = order.path("type").asText("");
                    String side = order.path("side").asText("");
                    boolean restingLimit = "limit".equalsIgnoreCase(type);
                    boolean restingSellStop = "sell".equalsIgnoreCase(side)
                        && ("stop".equalsIgnoreCase(type) || "stop_limit".equalsIgnoreCase(type));
                    if (restingLimit || restingSellStop) {
                        String orderId = order.path("id").asText("");
                        if (orderId.isEmpty() || !client.cancelOrder(orderId)) {
                            System.err.println("[OrphanPositionSweeper] Failed to cancel order " +
                                orderId + " for " + symbol + "; market close skipped");
                            quantity = 0;
                            break;
                        }
                    }
                }
                if (quantity <= 0) continue;

                JsonNode closeOrder = client.sellMarket(symbol, quantity);
                if (closeOrder == null) {
                    System.err.println("[OrphanPositionSweeper] Market close was blocked for " + symbol);
                }
            }
        } catch (Exception e) {
            System.err.println("[OrphanPositionSweeper] Broker sync/sweep failed: " + e.getMessage());
        }
    }
}
