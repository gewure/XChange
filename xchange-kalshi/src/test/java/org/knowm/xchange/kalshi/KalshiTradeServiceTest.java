package org.knowm.xchange.kalshi;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.knowm.xchange.ExchangeSpecification;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.Order.OrderType;
import org.knowm.xchange.dto.trade.LimitOrder;
import org.knowm.xchange.exceptions.ExchangeException;
import okhttp3.*;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class KalshiTradeServiceTest {

  static {
    System.setProperty("kalshi.skip.clock.calibration", "true");
  }

  private KalshiExchange exchange;
  private KalshiDigest digest;
  private KalshiTradeService tradeService;
  private OkHttpClient mockClient;
  private Call mockCall;
  private Response mockResponse;
  private ResponseBody mockResponseBody;
  private Request dummyRequest;

  @BeforeEach
  void setUp() throws Exception {
    exchange = mock(KalshiExchange.class);
    digest = mock(KalshiDigest.class);
    
    ExchangeSpecification spec = new ExchangeSpecification(KalshiExchange.class);
    spec.setApiKey("test-api-key");
    spec.setSecretKey("test-secret-key");
    spec.setSslUri("https://external-api.kalshi.com/trade-api/v2");
    
    when(exchange.getExchangeSpecification()).thenReturn(spec);
    when(exchange.getSignatureCreator()).thenReturn(digest);
    when(digest.sign(any(), any(), any())).thenReturn("test-signature");
    
    tradeService = new KalshiTradeService(exchange);
    
    // Mock OkHttpClient
    mockClient = mock(OkHttpClient.class);
    mockCall = mock(Call.class);
    
    mockResponseBody = ResponseBody.create(
        "{}",
        MediaType.get("application/json")
    );
    
    dummyRequest = new Request.Builder().url("https://external-api.kalshi.com").build();
    mockResponse = new Response.Builder()
        .request(dummyRequest)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(mockResponseBody)
        .build();
    
    when(mockClient.newCall(any(Request.class))).thenReturn(mockCall);
    when(mockCall.execute()).thenReturn(mockResponse);
    
    Field clientField = KalshiTradeService.class.getDeclaredField("client");
    clientField.setAccessible(true);
    clientField.set(tradeService, mockClient);
  }

  @Test
  void testPlaceLimitOrder_stripsTickerSlashSuccessfully() throws Exception {
    // Arrange
    CurrencyPair pair = new CurrencyPair("BTC-26MAY26-T60000", "USD");
    LimitOrder order = new LimitOrder.Builder(OrderType.BID, pair)
        .originalAmount(BigDecimal.valueOf(10))
        .limitPrice(BigDecimal.valueOf(0.55))
        .build();
    
    mockResponseBody = ResponseBody.create(
        "{\"order\":{\"order_id\":\"ord-12345\"}}",
        MediaType.get("application/json")
    );
    mockResponse = new Response.Builder()
        .request(dummyRequest)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(mockResponseBody)
        .build();
    when(mockCall.execute()).thenReturn(mockResponse);
    
    ArgumentCaptor<Request> requestCaptor = ArgumentCaptor.forClass(Request.class);
    
    // Act
    String orderId = tradeService.placeLimitOrder(order);
    
    // Assert
    assertThat(orderId).isEqualTo("ord-12345");
    verify(mockClient).newCall(requestCaptor.capture());
    
    Request sentRequest = requestCaptor.getValue();
    assertThat(sentRequest.url().toString()).isEqualTo("https://external-api.kalshi.com/trade-api/v2/portfolio/events/orders");
    assertThat(sentRequest.header("KALSHI-ACCESS-KEY")).isEqualTo("test-api-key");
    assertThat(sentRequest.header("KALSHI-ACCESS-SIGNATURE")).isEqualTo("test-signature");
    
    // Verify JSON body contains stripped ticker
    RequestBody body = sentRequest.body();
    okio.Buffer buffer = new okio.Buffer();
    body.writeTo(buffer);
    String bodyString = buffer.readUtf8();
    
    assertThat(bodyString).contains("\"ticker\":\"BTC-26MAY26-T60000\"");
    assertThat(bodyString).contains("\"side\":\"bid\"");
    assertThat(bodyString).contains("\"price\":\"0.5500\"");
    assertThat(bodyString).contains("\"count\":\"10.00\"");
    assertThat(bodyString).contains("\"time_in_force\":\"good_till_canceled\"");
  }

  @Test
  void testPlaceLimitOrder_missingCredentials_throwsException() {
    // Arrange
    when(exchange.getExchangeSpecification()).thenReturn(new ExchangeSpecification(KalshiExchange.class));
    CurrencyPair pair = new CurrencyPair("BTC-26MAY26-T60000", "USD");
    LimitOrder order = new LimitOrder.Builder(OrderType.BID, pair)
        .originalAmount(BigDecimal.valueOf(10))
        .limitPrice(BigDecimal.valueOf(0.55))
        .build();
    
    // Act & Assert
    assertThatThrownBy(() -> tradeService.placeLimitOrder(order))
        .isInstanceOf(ExchangeException.class)
        .hasMessageContaining("Exchange credentials not configured");
  }

  @Test
  void testCancelOrder_success() throws Exception {
    // Arrange
    ArgumentCaptor<Request> requestCaptor = ArgumentCaptor.forClass(Request.class);

    // Act
    boolean cancelled = tradeService.cancelOrder("ord-12345");

    // Assert
    assertThat(cancelled).isTrue();
    verify(mockClient).newCall(requestCaptor.capture());

    Request sentRequest = requestCaptor.getValue();
    assertThat(sentRequest.url().toString()).isEqualTo("https://external-api.kalshi.com/trade-api/v2/portfolio/events/orders/ord-12345");
    assertThat(sentRequest.method()).isEqualTo("DELETE");
  }

  @Test
  void placeLimitOrder_upPair_resolvesToConfiguredKalshiTickerAndYesSide() throws Exception {
    // Arrange — operator's per-pair ticker mapping (mirrors Lich's leecher map).
    java.util.Map<String, String> tickerMap = new java.util.HashMap<>();
    tickerMap.put("BTC-5M-UP", "BTC-13JUN26-T60000");
    exchange.getExchangeSpecification().setExchangeSpecificParametersItem("kalshi_tickers", tickerMap);

    CurrencyPair pair = new CurrencyPair("BTC-5M-UP", "USD");
    LimitOrder order = new LimitOrder.Builder(OrderType.BID, pair)
        .originalAmount(BigDecimal.valueOf(10))
        .limitPrice(BigDecimal.valueOf(0.60))
        .build();

    mockResponseBody = ResponseBody.create("{\"order\":{\"order_id\":\"ord-up\"}}",
        MediaType.get("application/json"));
    mockResponse = new Response.Builder().request(dummyRequest).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body(mockResponseBody).build();
    when(mockCall.execute()).thenReturn(mockResponse);

    String id = tradeService.placeLimitOrder(order);
    assertThat(id).isEqualTo("ord-up");

    ArgumentCaptor<Request> cap = ArgumentCaptor.forClass(Request.class);
    verify(mockClient).newCall(cap.capture());
    okio.Buffer buf = new okio.Buffer();
    cap.getValue().body().writeTo(buf);
    String body = buf.readUtf8();
    assertThat(body).contains("\"ticker\":\"BTC-13JUN26-T60000\"");
    assertThat(body).contains("\"side\":\"bid\"");
    assertThat(body).contains("\"price\":\"0.6000\"");
  }

  @Test
  void placeLimitOrder_downPair_usesNoSideAndInvertsPriceToNo() throws Exception {
    java.util.Map<String, String> tickerMap = new java.util.HashMap<>();
    tickerMap.put("BTC-5M-DOWN", "BTC-13JUN26-T60000");
    exchange.getExchangeSpecification().setExchangeSpecificParametersItem("kalshi_tickers", tickerMap);

    // For a DOWN pair, our internal "price" is the probability of DOWN (i.e. the NO price).
    // Operator-facing limit 0.60 means: buy NO contracts at 60 cents each.
    CurrencyPair pair = new CurrencyPair("BTC-5M-DOWN", "USD");
    LimitOrder order = new LimitOrder.Builder(OrderType.BID, pair)
        .originalAmount(BigDecimal.valueOf(10))
        .limitPrice(BigDecimal.valueOf(0.60))
        .build();

    mockResponseBody = ResponseBody.create("{\"order\":{\"order_id\":\"ord-dn\"}}",
        MediaType.get("application/json"));
    mockResponse = new Response.Builder().request(dummyRequest).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body(mockResponseBody).build();
    when(mockCall.execute()).thenReturn(mockResponse);

    tradeService.placeLimitOrder(order);

    ArgumentCaptor<Request> cap = ArgumentCaptor.forClass(Request.class);
    verify(mockClient).newCall(cap.capture());
    okio.Buffer buf = new okio.Buffer();
    cap.getValue().body().writeTo(buf);
    String body = buf.readUtf8();
    assertThat(body).contains("\"ticker\":\"BTC-13JUN26-T60000\"");
    assertThat(body).contains("\"side\":\"ask\"");
    // Buying NO at 0.60 rests on the YES book as an ASK at 1 - 0.60.
    assertThat(body).contains("\"price\":\"0.4000\"");
  }

  @Test
  void placeLimitOrder_subCentLimit_roundsHalfUpToInteger() throws Exception {
    java.util.Map<String, String> tickerMap = new java.util.HashMap<>();
    tickerMap.put("BTC-5M-UP", "BTC-13JUN26-T60000");
    exchange.getExchangeSpecification().setExchangeSpecificParametersItem("kalshi_tickers", tickerMap);

    CurrencyPair pair = new CurrencyPair("BTC-5M-UP", "USD");
    // 0.555 → 55.5¢ → HALF_UP → 56¢. Pre-fix the .intValue() floor would have
    // sent 55¢ and lost 0.5¢ of operator intent on every order with a 4th-digit
    // price.
    LimitOrder order = new LimitOrder.Builder(OrderType.BID, pair)
        .originalAmount(BigDecimal.valueOf(10))
        .limitPrice(new BigDecimal("0.555"))
        .build();

    mockResponseBody = ResponseBody.create("{\"order\":{\"order_id\":\"ord-r\"}}",
        MediaType.get("application/json"));
    mockResponse = new Response.Builder().request(dummyRequest).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body(mockResponseBody).build();
    when(mockCall.execute()).thenReturn(mockResponse);

    tradeService.placeLimitOrder(order);

    ArgumentCaptor<Request> cap = ArgumentCaptor.forClass(Request.class);
    verify(mockClient).newCall(cap.capture());
    okio.Buffer buf = new okio.Buffer();
    cap.getValue().body().writeTo(buf);
    String body = buf.readUtf8();
    assertThat(body).contains("\"price\":\"0.5600\"");
  }

  @Test
  void placeLimitOrder_outOfRangePrice_clampsToValidCentsRange() throws Exception {
    java.util.Map<String, String> tickerMap = new java.util.HashMap<>();
    tickerMap.put("BTC-5M-UP", "BTC-13JUN26-T60000");
    exchange.getExchangeSpecification().setExchangeSpecificParametersItem("kalshi_tickers", tickerMap);

    // Pathological input — operator code somewhere produced a price >1.0.
    // We clamp to 99¢ rather than emit a 100¢ order which Kalshi would reject.
    CurrencyPair pair = new CurrencyPair("BTC-5M-UP", "USD");
    LimitOrder order = new LimitOrder.Builder(OrderType.BID, pair)
        .originalAmount(BigDecimal.valueOf(1))
        .limitPrice(new BigDecimal("1.5"))
        .build();
    mockResponseBody = ResponseBody.create("{\"order\":{\"order_id\":\"x\"}}",
        MediaType.get("application/json"));
    mockResponse = new Response.Builder().request(dummyRequest).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body(mockResponseBody).build();
    when(mockCall.execute()).thenReturn(mockResponse);

    tradeService.placeLimitOrder(order);

    ArgumentCaptor<Request> cap = ArgumentCaptor.forClass(Request.class);
    verify(mockClient).newCall(cap.capture());
    okio.Buffer buf = new okio.Buffer();
    cap.getValue().body().writeTo(buf);
    String body = buf.readUtf8();
    assertThat(body).contains("\"price\":\"0.9900\"");
  }

  @Test
  void getOrder_executedYes_returnsFilledStatusAndFillPrice() throws Exception {
    mockResponseBody = ResponseBody.create(
        "{\"order\":{\"order_id\":\"ord-x\",\"status\":\"executed\",\"side\":\"yes\"," +
                "\"yes_price\":62,\"no_price\":38,\"filled_quantity\":10,\"remaining_quantity\":0," +
                "\"ticker\":\"BTC-13JUN26-T60000\"}}",
        MediaType.get("application/json"));
    mockResponse = new Response.Builder().request(dummyRequest).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body(mockResponseBody).build();
    when(mockCall.execute()).thenReturn(mockResponse);

    java.util.Collection<org.knowm.xchange.dto.Order> orders = tradeService.getOrder("ord-x");
    assertThat(orders).hasSize(1);
    org.knowm.xchange.dto.Order o = orders.iterator().next();
    assertThat(o.getStatus()).isEqualTo(org.knowm.xchange.dto.Order.OrderStatus.FILLED);
    assertThat(o.getId()).isEqualTo("ord-x");
    assertThat(o.getCumulativeAmount()).isEqualByComparingTo(BigDecimal.valueOf(10));
    assertThat(o.getAveragePrice()).isEqualByComparingTo(new BigDecimal("0.62"));

    ArgumentCaptor<Request> cap = ArgumentCaptor.forClass(Request.class);
    verify(mockClient).newCall(cap.capture());
    Request req = cap.getValue();
    assertThat(req.method()).isEqualTo("GET");
    assertThat(req.url().toString()).isEqualTo("https://external-api.kalshi.com/trade-api/v2/portfolio/orders/ord-x");
  }

  @Test
  void getOrder_restingNoSide_invertsPriceTo1MinusNoCents() throws Exception {
    mockResponseBody = ResponseBody.create(
        "{\"order\":{\"order_id\":\"ord-y\",\"status\":\"resting\",\"side\":\"no\"," +
                "\"yes_price\":40,\"no_price\":58,\"filled_quantity\":0,\"remaining_quantity\":5," +
                "\"ticker\":\"BTC-13JUN26-T60000\"}}",
        MediaType.get("application/json"));
    mockResponse = new Response.Builder().request(dummyRequest).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body(mockResponseBody).build();
    when(mockCall.execute()).thenReturn(mockResponse);

    java.util.Collection<org.knowm.xchange.dto.Order> orders = tradeService.getOrder("ord-y");
    org.knowm.xchange.dto.Order o = orders.iterator().next();
    assertThat(o.getStatus()).isEqualTo(org.knowm.xchange.dto.Order.OrderStatus.OPEN);
    // NO leg → 1 - 0.58 = 0.42 (the equivalent YES probability)
    assertThat(o.getAveragePrice()).isEqualByComparingTo(new BigDecimal("0.42"));
    assertThat(o.getCumulativeAmount()).isEqualByComparingTo(BigDecimal.ZERO);
  }

  @Test
  void getOrder_canceledStatus_returnsCanceled() throws Exception {
    mockResponseBody = ResponseBody.create(
        "{\"order\":{\"order_id\":\"ord-z\",\"status\":\"canceled\",\"side\":\"yes\"," +
                "\"yes_price\":50,\"no_price\":50,\"filled_quantity\":0,\"remaining_quantity\":0," +
                "\"ticker\":\"BTC-13JUN26-T60000\"}}",
        MediaType.get("application/json"));
    mockResponse = new Response.Builder().request(dummyRequest).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body(mockResponseBody).build();
    when(mockCall.execute()).thenReturn(mockResponse);

    java.util.Collection<org.knowm.xchange.dto.Order> orders = tradeService.getOrder("ord-z");
    assertThat(orders.iterator().next().getStatus())
        .isEqualTo(org.knowm.xchange.dto.Order.OrderStatus.CANCELED);
  }

  @Test
  void getOrder_httpError_swallowsAndSkipsId() throws Exception {
    mockResponseBody = ResponseBody.create("error", MediaType.get("text/plain"));
    mockResponse = new Response.Builder().request(dummyRequest).protocol(Protocol.HTTP_1_1)
        .code(500).message("Server Error").body(mockResponseBody).build();
    when(mockCall.execute()).thenReturn(mockResponse);

    java.util.Collection<org.knowm.xchange.dto.Order> orders = tradeService.getOrder("ord-fail");
    assertThat(orders).isEmpty();
  }

  /**
   * V2 read shape: outcome_side/book_side plus *_dollars/*_fp fields must be
   * preferred over the legacy cents/quantity fields when present.
   */
  @Test
  void testGetOrder_parsesV2DollarAndFpFields() throws Exception {
    mockResponseBody = ResponseBody.create(
        "{\"order\":{\"order_id\":\"ord-v2\",\"status\":\"executed\","
            + "\"outcome_side\":\"yes\",\"book_side\":\"bid\","
            + "\"yes_price_dollars\":\"0.6200\",\"no_price_dollars\":\"0.3800\","
            + "\"fill_count_fp\":\"10.00\",\"remaining_count_fp\":\"0.00\","
            + "\"ticker\":\"BTC-26MAY26-T60000\"}}",
        MediaType.get("application/json"));
    mockResponse = new Response.Builder()
        .request(dummyRequest)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(mockResponseBody)
        .build();
    when(mockCall.execute()).thenReturn(mockResponse);

    java.util.Collection<org.knowm.xchange.dto.Order> orders = tradeService.getOrder("ord-v2");

    assertThat(orders).hasSize(1);
    org.knowm.xchange.dto.Order o = orders.iterator().next();
    assertThat(o.getStatus()).isEqualTo(org.knowm.xchange.dto.Order.OrderStatus.FILLED);
    assertThat(o.getType()).isEqualTo(OrderType.BID);
    assertThat(o.getAveragePrice()).isEqualByComparingTo("0.6200");
    assertThat(o.getCumulativeAmount()).isEqualByComparingTo("10.00");
  }
}
