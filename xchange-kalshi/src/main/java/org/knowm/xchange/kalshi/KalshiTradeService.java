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

    // Our -DOWN pairs trade the NO leg of the same Kalshi series.
    boolean isDown = pairBase.toUpperCase().contains("-DOWN");

    // === Kalshi V2 events order endpoint ==================================
    // The legacy POST /portfolio/orders returns 410 deprecated_v1_order_endpoint
    // (verified 2026-12). The current endpoint is POST /portfolio/events/orders
    // and expresses orders in YES-BOOK terms:
    //   side  = "bid" (buy YES) | "ask" (sell YES)
    //   price = YES price in DOLLARS as a fixed-point string (e.g. "0.5600")
    //   count = contracts as a fixed-point string (e.g. "10.00")
    // Our contract legs map onto the YES book as:
    //   buy YES / sell NO  -> bid     sell YES / buy NO -> ask
    // (a resting NO buy IS a YES ask at 1 - noPrice, and vice versa).
    boolean buyContract = limitOrder.getType() == OrderType.BID;
    String bookSide = (buyContract != isDown) ? "bid" : "ask";

    BigDecimal limitPrice = limitOrder.getLimitPrice();
    // The caller quotes OUR contract's price (NO price for -DOWN pairs);
    // convert to the YES scale, round to the venue's cent grid HALF_UP and
    // clamp to [0.01, 0.99] so an out-of-range limit can't produce a
    // degenerate 0/1 order.
    BigDecimal yesPrice = isDown ? BigDecimal.ONE.subtract(limitPrice) : limitPrice;
    yesPrice = yesPrice.setScale(2, java.math.RoundingMode.HALF_UP)
            .max(new BigDecimal("0.01"))
            .min(new BigDecimal("0.99"));
    String priceStr = yesPrice.setScale(4, java.math.RoundingMode.HALF_UP).toPlainString();

    BigDecimal amount = limitOrder.getOriginalAmount();
    // Whole contracts (legacy behavior), serialized in the fp-string format.
    long contracts = Math.max(1L, amount.setScale(0, java.math.RoundingMode.DOWN).longValue());
    String countStr = contracts + ".00";

    String clientOrderId = "tr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    String path = "/portfolio/events/orders";

    ObjectNode body = mapper.createObjectNode();
    body.put("ticker", ticker);
    body.put("client_order_id", clientOrderId);
    body.put("side", bookSide);
    body.put("count", countStr);
    body.put("price", priceStr);
    body.put("time_in_force", "good_till_canceled");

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

    // Legacy DELETE /portfolio/orders/{id} is 410-deprecated; cancels moved to
    // the V2 events order endpoint (verified 2026-12).
    String path = "/portfolio/events/orders/" + orderId;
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

      // V2 responses expose outcome/book sides and *_dollars/*_fp fields;
      // older payload shapes carried side + integer cents + *_quantity. Parse
      // the new fields first and fall back so both shapes resolve.
      String outcomeSide = order.hasNonNull("outcome_side")
          ? order.path("outcome_side").asText("yes")
          : order.path("side").asText("yes");
      boolean isYes = "yes".equalsIgnoreCase(outcomeSide);
      OrderType type;
      String bookSide = order.path("book_side").asText("");
      if ("bid".equalsIgnoreCase(bookSide)) {
        type = OrderType.BID;
      } else if ("ask".equalsIgnoreCase(bookSide)) {
        type = OrderType.ASK;
      } else {
        type = isYes ? OrderType.BID : OrderType.ASK; // legacy heuristic
      }

      BigDecimal limitPrice;
      if (order.hasNonNull("yes_price_dollars") || order.hasNonNull("no_price_dollars")) {
        limitPrice = isYes
            ? new BigDecimal(order.path("yes_price_dollars").asText("0"))
            : new BigDecimal(order.path("no_price_dollars").asText("0"));
      } else {
        int priceCents = isYes
            ? order.path("yes_price").asInt(0)
            : order.path("no_price").asInt(0);
        limitPrice = BigDecimal.valueOf(priceCents)
            .divide(BigDecimal.valueOf(100), 4, java.math.RoundingMode.HALF_UP);
      }
      // For NO legs the contract price is (1 - noPriceDollars) on the YES scale;
      // the executed entry price for a SELL is the YES probability they exited at.
      if (!isYes) {
        limitPrice = BigDecimal.ONE.subtract(limitPrice);
      }

      BigDecimal filled = order.hasNonNull("fill_count_fp")
          ? new BigDecimal(order.path("fill_count_fp").asText("0"))
          : BigDecimal.valueOf(order.path("filled_quantity").asInt(0));
      BigDecimal remaining = order.hasNonNull("remaining_count_fp")
          ? new BigDecimal(order.path("remaining_count_fp").asText("0"))
          : BigDecimal.valueOf(order.path("remaining_quantity").asInt(0));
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
