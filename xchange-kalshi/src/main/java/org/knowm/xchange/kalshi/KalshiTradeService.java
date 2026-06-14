package org.knowm.xchange.kalshi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.*;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.Order;
import org.knowm.xchange.dto.Order.OrderStatus;
import org.knowm.xchange.dto.Order.OrderType;
import org.knowm.xchange.dto.trade.LimitOrder;
import org.knowm.xchange.dto.trade.MarketOrder;
import org.knowm.xchange.dto.trade.OpenOrders;
import org.knowm.xchange.dto.trade.StopOrder;
import org.knowm.xchange.dto.trade.UserTrades;
import org.knowm.xchange.exceptions.ExchangeException;
import org.knowm.xchange.service.trade.TradeService;
import org.knowm.xchange.service.trade.params.CancelOrderParams;
import org.knowm.xchange.service.trade.params.CancelOrderByIdParams;
import org.knowm.xchange.service.trade.params.TradeHistoryParams;
import org.knowm.xchange.service.trade.params.orders.OpenOrdersParams;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.UUID;

public class KalshiTradeService implements TradeService {

  private final KalshiExchange exchange;
  private final OkHttpClient client = new OkHttpClient();
  private final ObjectMapper mapper = new ObjectMapper();

  public KalshiTradeService(KalshiExchange exchange) {
    this.exchange = exchange;
  }

  @Override
  public OpenOrders getOpenOrders() throws IOException {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  @Override
  public OpenOrders getOpenOrders(OpenOrdersParams params) throws IOException {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  @Override
  public String placeMarketOrder(MarketOrder marketOrder) throws IOException {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  @Override
  public String placeLimitOrder(LimitOrder limitOrder) throws IOException {
    String apiKey = exchange.getExchangeSpecification().getApiKey();
    KalshiDigest digest = exchange.getSignatureCreator();
    if (apiKey == null || digest == null) {
      throw new ExchangeException("Exchange credentials not configured");
    }

    // The caller passes our internal pair name (e.g. "BTC-5M-UP") as the
    // instrument base. Kalshi expects its rolling-series ticker (e.g.
    // "BTC-13JUN26-T60000"). Resolve via the kalshi_tickers spec map
    // populated by BinaryExchangeGateway; fall back to the raw base if no
    // mapping is configured (covers ad-hoc tests that already pass a real
    // Kalshi ticker).
    String pairBase = limitOrder.getInstrument().toString();
    if (pairBase.contains("/")) pairBase = pairBase.split("/")[0];
    String ticker = resolveKalshiTicker(pairBase);

    // Derive Kalshi `side` (yes/no) from our pair direction. Pre-fix this
    // field was omitted, so Kalshi defaulted unpredictably and DOWN orders
    // ended up buying YES contracts.
    boolean isDown = pairBase.toUpperCase().contains("-DOWN");
    String side = isDown ? "no" : "yes";

    String action = limitOrder.getType() == OrderType.BID ? "buy" : "sell";

    BigDecimal limitPrice = limitOrder.getLimitPrice();
    // Kalshi prices the YES and NO legs in integer cents (1¢ = 0.01). Round
    // HALF_UP rather than truncate — `intValue()` alone would silently floor
    // 0.555 → 55¢ and lose 0.5¢ of operator intent. Also clamp to [1, 99] so
    // an out-of-range limit doesn't generate a 0 or 100 cent (degenerate) order.
    int sideCents = limitPrice.multiply(BigDecimal.valueOf(100))
            .setScale(0, java.math.RoundingMode.HALF_UP).intValue();
    sideCents = Math.max(1, Math.min(99, sideCents));
    int yesPriceCents = isDown ? (100 - sideCents) : sideCents;
    int noPriceCents = 100 - yesPriceCents;

    BigDecimal amount = limitOrder.getOriginalAmount();
    int count = amount.intValue();

    String clientOrderId = "tr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    String path = "/portfolio/orders";

    ObjectNode body = mapper.createObjectNode();
    body.put("ticker", ticker);
    body.put("action", action);
    body.put("side", side);
    body.put("type", "limit");
    body.put("yes_price", yesPriceCents);
    body.put("no_price", noPriceCents);
    body.put("count", count);
    body.put("client_order_id", clientOrderId);

    String jsonBody = mapper.writeValueAsString(body);
    String timestamp = KalshiDigest.getCalibratedTimestamp(digest);
    String signature = digest.sign(timestamp, "POST", "/trade-api/v2" + path);

    Request request = new Request.Builder()
        .url(exchange.getExchangeSpecification().getSslUri() + path)
        .post(RequestBody.create(jsonBody, MediaType.get("application/json; charset=utf-8")))
        .addHeader("KALSHI-ACCESS-KEY", apiKey)
        .addHeader("KALSHI-ACCESS-SIGNATURE", signature)
        .addHeader("KALSHI-ACCESS-TIMESTAMP", timestamp)
        .addHeader("Content-Type", "application/json")
        .build();

    try (Response response = client.newCall(request).execute()) {
      String responseBody = response.body() != null ? response.body().string() : "";
      if (response.isSuccessful()) {
        JsonNode resp = mapper.readTree(responseBody);
        return resp.path("order").path("order_id").asText(clientOrderId);
      } else {
        throw new ExchangeException("Kalshi order placement failed HTTP " + response.code() + ": " + responseBody);
      }
    }
  }

  @Override
  public String placeStopOrder(StopOrder stopOrder) throws IOException {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  @Override
  public boolean cancelOrder(String orderId) throws IOException {
    String apiKey = exchange.getExchangeSpecification().getApiKey();
    KalshiDigest digest = exchange.getSignatureCreator();
    if (apiKey == null || digest == null) {
      throw new ExchangeException("Exchange credentials not configured");
    }

    String path = "/portfolio/orders/" + orderId;
    String timestamp = KalshiDigest.getCalibratedTimestamp(digest);
    String signature = digest.sign(timestamp, "DELETE", "/trade-api/v2" + path);

    Request request = new Request.Builder()
        .url(exchange.getExchangeSpecification().getSslUri() + path)
        .delete()
        .addHeader("KALSHI-ACCESS-KEY", apiKey)
        .addHeader("KALSHI-ACCESS-SIGNATURE", signature)
        .addHeader("KALSHI-ACCESS-TIMESTAMP", timestamp)
        .build();

    try (Response response = client.newCall(request).execute()) {
      if (response.isSuccessful()) {
        return true;
      } else {
        String responseBody = response.body() != null ? response.body().string() : "";
        throw new ExchangeException("Kalshi order cancellation failed HTTP " + response.code() + ": " + responseBody);
      }
    }
  }

  @Override
  public boolean cancelOrder(CancelOrderParams orderParams) throws IOException {
    if (orderParams instanceof CancelOrderByIdParams) {
      return cancelOrder(((CancelOrderByIdParams) orderParams).getOrderId());
    }
    throw new UnsupportedOperationException("CancelOrderParams must implement CancelOrderByIdParams");
  }

  @Override
  public UserTrades getTradeHistory(TradeHistoryParams params) throws IOException {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  @Override
  public TradeHistoryParams createTradeHistoryParams() {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  @Override
  public OpenOrdersParams createOpenOrdersParams() {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  @Override
  public void verifyOrder(LimitOrder limitOrder) {
  }

  @Override
  public void verifyOrder(MarketOrder marketOrder) {
  }

  /**
   * Returns the current Kalshi-reported state of each given order id.
   *
   * Kalshi response under {@code GET /portfolio/orders/{order_id}}:
   * <pre>
   *   { "order": { "order_id", "status": "resting"|"executed"|"canceled",
   *                "yes_price"|"no_price" (cents), "filled_quantity",
   *                "remaining_quantity", "side", ... } }
   * </pre>
   * Each successfully-resolved id yields a {@link LimitOrder} with status,
   * cumulative filled amount and a {@code limitPrice} populated from the YES
   * price (price for a YES leg; 1 - NO price for a NO leg). Failures don't
   * abort the batch — they're logged and the corresponding id is omitted.
   */
  @Override
  public Collection<Order> getOrder(String... orderIds) throws IOException {
    String apiKey = exchange.getExchangeSpecification().getApiKey();
    KalshiDigest digest = exchange.getSignatureCreator();
    if (apiKey == null || digest == null) {
      throw new ExchangeException("Exchange credentials not configured");
    }
    java.util.List<Order> out = new ArrayList<>();
    for (String orderId : orderIds) {
      try {
        out.add(fetchOrder(orderId, apiKey, digest));
      } catch (Exception e) {
        // Skip individual failures; caller can detect via the missing entry.
      }
    }
    return out;
  }

  private LimitOrder fetchOrder(String orderId, String apiKey, KalshiDigest digest) throws IOException {
    String path = "/portfolio/orders/" + orderId;
    String timestamp = KalshiDigest.getCalibratedTimestamp(digest);
    String signature = digest.sign(timestamp, "GET", "/trade-api/v2" + path);

    Request request = new Request.Builder()
        .url(exchange.getExchangeSpecification().getSslUri() + path)
        .get()
        .addHeader("KALSHI-ACCESS-KEY", apiKey)
        .addHeader("KALSHI-ACCESS-SIGNATURE", signature)
        .addHeader("KALSHI-ACCESS-TIMESTAMP", timestamp)
        .build();

    try (Response response = client.newCall(request).execute()) {
      String body = response.body() != null ? response.body().string() : "";
      if (!response.isSuccessful()) {
        throw new ExchangeException("Kalshi getOrder failed HTTP " + response.code() + ": " + body);
      }
      JsonNode order = mapper.readTree(body).path("order");
      if (order.isMissingNode()) {
        throw new ExchangeException("Kalshi getOrder response missing `order` field: " + body);
      }
      String status = order.path("status").asText("");
      OrderStatus xchangeStatus;
      switch (status) {
        case "executed":  xchangeStatus = OrderStatus.FILLED; break;
        case "resting":   xchangeStatus = OrderStatus.OPEN; break;
        case "canceled":
        case "cancelled": xchangeStatus = OrderStatus.CANCELED; break;
        case "rejected":  xchangeStatus = OrderStatus.REJECTED; break;
        default:          xchangeStatus = OrderStatus.UNKNOWN; break;
      }

      String sideStr = order.path("side").asText("yes");
      boolean isYes = "yes".equalsIgnoreCase(sideStr);
      OrderType type = isYes ? OrderType.BID : OrderType.ASK;

      int priceCents = isYes
          ? order.path("yes_price").asInt(0)
          : order.path("no_price").asInt(0);
      BigDecimal limitPrice = BigDecimal.valueOf(priceCents)
          .divide(BigDecimal.valueOf(100), 4, java.math.RoundingMode.HALF_UP);
      // For NO legs the contract price is (1 - noPriceDollars) on the YES scale;
      // the executed entry price for a SELL is the YES probability they exited at.
      if (!isYes) {
        limitPrice = BigDecimal.ONE.subtract(limitPrice);
      }

      BigDecimal filled = BigDecimal.valueOf(order.path("filled_quantity").asInt(0));
      BigDecimal remaining = BigDecimal.valueOf(order.path("remaining_quantity").asInt(0));
      BigDecimal original = filled.add(remaining);
      if (original.signum() == 0) original = BigDecimal.ONE; // avoid 0 amount

      String ticker = order.path("ticker").asText(orderId);
      CurrencyPair pair = new CurrencyPair(ticker, "USD");

      LimitOrder out = new LimitOrder.Builder(type, pair)
          .id(orderId)
          .originalAmount(original)
          .cumulativeAmount(filled)
          .averagePrice(limitPrice)
          .limitPrice(limitPrice)
          .orderStatus(xchangeStatus)
          .timestamp(new Date())
          .build();
      return out;
    }
  }

  /**
   * Translates an internal Binarytrader pair name ("BTC-5M-UP") into the
   * Kalshi rolling-series ticker that Lich + the BinaryExchangeGateway
   * configured. If no mapping is set, returns the input unchanged so legacy
   * code that already passes a Kalshi ticker still works.
   */
  @SuppressWarnings("unchecked")
  private String resolveKalshiTicker(String pairBase) {
    Object raw = exchange.getExchangeSpecification().getExchangeSpecificParametersItem("kalshi_tickers");
    if (raw instanceof java.util.Map) {
      java.util.Map<String, String> map = (java.util.Map<String, String>) raw;
      String resolved = map.get(pairBase);
      if (resolved != null && !resolved.isBlank()) return resolved;
    }
    return pairBase;
  }
}
