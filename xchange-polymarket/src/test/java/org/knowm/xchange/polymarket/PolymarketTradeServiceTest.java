package org.knowm.xchange.polymarket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.knowm.xchange.ExchangeSpecification;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.Order.OrderType;
import org.knowm.xchange.dto.trade.LimitOrder;

import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end test for the Polymarket signed-order place + cancel flow.
 *
 * The OkHttpClient is mocked so the suite stays offline. We verify the
 * request shape (URL, headers, body fields) rather than a fixed signature
 * fixture — the signer is covered by
 * {@link org.knowm.xchange.polymarket.clob.PolymarketEIP712SignerTest}.
 */
class PolymarketTradeServiceTest {

    // Signing key + address pair must be self-consistent — the new pre-place
    // check rejects any combination where the key doesn't derive to the address.
    // ECKeyPair.create(SIGNING_KEY) yields exactly the address below.
    private static final String SIGNING_KEY = "0x4af1bceebf7f3634ec3cff8a2c38e51178d5d4ce585c52d6043e5e2cc3418bb0";
    private static final String ADDRESS = "0x29c76e6ad8f28bb1004902578fb108c507be341b";
    private static final String API_KEY = "5e29b7d3-8a4d-4f4d-9b8a-1e2f3a4b5c6d";
    private static final String API_SECRET = "MTIzNDU2Nzg5MGFiY2RlZjEyMzQ1Njc4OTBhYmNkZWY=";
    private static final String PASSPHRASE = "test-passphrase";
    private static final String TOKEN_ID =
            "21742635242834006530489945200236402324908953931649808801550993071375924765352";

    private PolymarketExchange exchange;
    private PolymarketTradeService tradeService;
    private OkHttpClient mockClient;
    private Call mockCall;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        exchange = new PolymarketExchange();
        ExchangeSpecification spec = exchange.getDefaultExchangeSpecification();
        spec.setUserName(ADDRESS);
        spec.setApiKey(API_KEY);
        spec.setSecretKey(API_SECRET);
        spec.setExchangeSpecificParametersItem("passphrase", PASSPHRASE);
        spec.setExchangeSpecificParametersItem("address", ADDRESS);
        spec.setExchangeSpecificParametersItem("signing_key", SIGNING_KEY);
        spec.setExchangeSpecificParametersItem("signature_type", "0");
        java.util.Map<String, String> tokenIds = new java.util.HashMap<>();
        tokenIds.put("BTC-5M-UP/USDC", TOKEN_ID);
        spec.setExchangeSpecificParametersItem("token_ids", tokenIds);
        exchange.applySpecification(spec);

        tradeService = (PolymarketTradeService) exchange.getTradeService();

        mockClient = mock(OkHttpClient.class);
        mockCall = mock(Call.class);
        injectHttpClient(tradeService, mockClient);
        when(mockClient.newCall(any(Request.class))).thenReturn(mockCall);
    }

    @Test
    void placeLimitOrder_buildsSignedOrderAndPostsToClob() throws IOException {
        Response ok = jsonResponse(200, "{\"success\":true,\"orderID\":\"0x1234abcd\"}");
        when(mockCall.execute()).thenReturn(ok);

        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("10"))
                .limitPrice(new BigDecimal("0.42"))
                .build();

        String orderId = tradeService.placeLimitOrder(order);
        assertThat(orderId).isEqualTo("0x1234abcd");

        org.mockito.ArgumentCaptor<Request> requestCaptor = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient, times(1)).newCall(requestCaptor.capture());
        Request req = requestCaptor.getValue();

        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.url().toString()).isEqualTo("https://clob.polymarket.com/order");
        assertThat(req.header("POLY_ADDRESS")).isEqualTo(ADDRESS);
        assertThat(req.header("POLY_API_KEY")).isEqualTo(API_KEY);
        assertThat(req.header("POLY_PASSPHRASE")).isEqualTo(PASSPHRASE);
        assertThat(req.header("POLY_SIGNATURE")).isNotBlank();
        assertThat(req.header("POLY_TIMESTAMP")).isNotBlank();
        assertThat(req.header("Content-Type")).contains("application/json");

        okio.Buffer buf = new okio.Buffer();
        req.body().writeTo(buf);
        String bodyJson = buf.readUtf8();
        JsonNode root = mapper.readTree(bodyJson);
        JsonNode signed = root.path("order");

        // The HMAC header must sign exactly what was sent (timestamp + POST + /order
        // + body) and must be URL-SAFE base64, per the reference clients.
        String expectedHmac = PolymarketAccountService.buildPolyHmacSignature(
                API_SECRET, Long.parseLong(req.header("POLY_TIMESTAMP")), "POST", "/order", bodyJson);
        assertThat(req.header("POLY_SIGNATURE")).isEqualTo(expectedHmac);
        assertThat(req.header("POLY_SIGNATURE")).matches("^[A-Za-z0-9_=-]+$"); // no '+' or '/'

        // Top-level body keys must be exactly those of the reference order_to_json.
        java.util.List<String> keys = new java.util.ArrayList<>();
        root.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("order", "owner", "orderType", "postOnly");
        assertThat(root.path("postOnly").isBoolean()).isTrue();
        assertThat(root.path("postOnly").asBoolean()).isFalse();

        // salt is a JSON NUMBER (not a string) that fits a signed 64-bit integer.
        assertThat(signed.path("salt").isIntegralNumber()).isTrue();
        assertThat(signed.path("salt").canConvertToLong()).isTrue();
        assertThat(signed.path("salt").asLong()).isNotNegative();

        assertThat(signed.path("maker").asText()).isEqualToIgnoringCase(ADDRESS);
        assertThat(signed.path("signer").asText()).isEqualToIgnoringCase(ADDRESS);
        assertThat(signed.path("taker").asText()).isEqualTo("0x0000000000000000000000000000000000000000");
        assertThat(signed.path("tokenId").asText()).isEqualTo(TOKEN_ID);
        // 10 contracts × 0.42 USDC = 4.20 USDC = 4_200_000 (6-decimal scale)
        assertThat(signed.path("makerAmount").asText()).isEqualTo("4200000");
        assertThat(signed.path("takerAmount").asText()).isEqualTo("10000000");
        assertThat(signed.path("expiration").asText()).isEqualTo("0");
        assertThat(signed.path("nonce").asText()).isEqualTo("0");
        assertThat(signed.path("feeRateBps").asText()).isEqualTo("0");
        assertThat(signed.path("side").isTextual()).isTrue();
        assertThat(signed.path("side").asText()).isEqualTo("BUY");
        assertThat(signed.path("signatureType").asInt()).isEqualTo(0); // EOA
        String sig = signed.path("signature").asText();
        assertThat(sig).startsWith("0x");
        assertThat(sig.length()).isEqualTo(2 + 130); // 65 bytes × 2 hex chars + 0x
        assertThat(root.path("owner").asText()).isEqualTo(API_KEY);
        assertThat(root.path("orderType").asText()).isEqualTo("GTC");
    }

    @Test
    void placeLimitOrder_subCentPrice_roundsHalfUpToSixDecimals() throws IOException {
        Response ok = jsonResponse(200, "{\"orderID\":\"x\"}");
        when(mockCall.execute()).thenReturn(ok);

        // 10 × 0.4255 = 4.255 USDC. At 6 decimals: 4_255_000.
        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("10"))
                .limitPrice(new BigDecimal("0.4255"))
                .build();
        tradeService.placeLimitOrder(order);

        org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient).newCall(cap.capture());
        okio.Buffer buf = new okio.Buffer();
        cap.getValue().body().writeTo(buf);
        JsonNode root = mapper.readTree(buf.readUtf8());
        assertThat(root.path("order").path("makerAmount").asText()).isEqualTo("4255000");
        assertThat(root.path("order").path("takerAmount").asText()).isEqualTo("10000000");
    }

    @Test
    void placeLimitOrder_fractionalContractSize_roundsHalfUpInsteadOfTruncating() throws IOException {
        Response ok = jsonResponse(200, "{\"orderID\":\"x\"}");
        when(mockCall.execute()).thenReturn(ok);

        // 7.1234567 contracts at 0.50: contract precision capped at 6 decimals,
        // so 7.1234567 → 7.123457 → 7_123_457 (HALF_UP), NOT 7_123_456 (truncated).
        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("7.1234567"))
                .limitPrice(new BigDecimal("0.50"))
                .build();
        tradeService.placeLimitOrder(order);

        org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient).newCall(cap.capture());
        okio.Buffer buf = new okio.Buffer();
        cap.getValue().body().writeTo(buf);
        JsonNode root = mapper.readTree(buf.readUtf8());
        assertThat(root.path("order").path("takerAmount").asText()).isEqualTo("7123457");
    }

    @Test
    void placeLimitOrder_sellSideEncodesSideOne() throws IOException {
        Response ok = jsonResponse(200, "{\"success\":true,\"orderID\":\"abc\"}");
        when(mockCall.execute()).thenReturn(ok);

        LimitOrder order = new LimitOrder.Builder(OrderType.ASK, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("7"))
                .limitPrice(new BigDecimal("0.60"))
                .build();

        tradeService.placeLimitOrder(order);

        org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient).newCall(cap.capture());
        okio.Buffer buf = new okio.Buffer();
        cap.getValue().body().writeTo(buf);
        JsonNode root = mapper.readTree(buf.readUtf8());
        // SELL: makerAmount is contracts the maker sells; takerAmount is USDC they receive.
        assertThat(root.path("order").path("makerAmount").asText()).isEqualTo("7000000");
        assertThat(root.path("order").path("takerAmount").asText()).isEqualTo("4200000");
        assertThat(root.path("order").path("side").asText()).isEqualTo("SELL");
    }

    @Test
    void placeLimitOrder_signingKeyDoesNotMatchAddress_throwsImmediately() {
        // Re-init with a signing key that derives to a DIFFERENT address from
        // the configured POLYMARKET_ADDRESS — every signed order would be
        // rejected by the venue, so fail loud at place time.
        ExchangeSpecification spec = exchange.getExchangeSpecification();
        // Address stays as CAFEBABE..., but signing key now derives to a
        // completely different EOA. Pick a fresh deterministic key.
        spec.setExchangeSpecificParametersItem("signing_key",
                "0x1111111111111111111111111111111111111111111111111111111111111111");

        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("1"))
                .limitPrice(new BigDecimal("0.5"))
                .build();

        IOException ex = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> tradeService.placeLimitOrder(order));
        assertThat(ex.getMessage()).contains("derives to").contains("configured address");
    }

    @Test
    void placeLimitOrder_signingKeyEmpty_throws() {
        ExchangeSpecification spec = exchange.getExchangeSpecification();
        spec.setExchangeSpecificParametersItem("signing_key", "");

        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("1")).limitPrice(new BigDecimal("0.5")).build();

        IOException ex = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> tradeService.placeLimitOrder(order));
        assertThat(ex.getMessage()).contains("signing_key");
    }

    @Test
    void placeLimitOrder_signingKeyMalformedHex_throws() {
        ExchangeSpecification spec = exchange.getExchangeSpecification();
        spec.setExchangeSpecificParametersItem("signing_key", "0xnothex");

        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("1")).limitPrice(new BigDecimal("0.5")).build();

        IOException ex = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> tradeService.placeLimitOrder(order));
        assertThat(ex.getMessage()).containsIgnoringCase("parse");
    }

    @Test
    void placeLimitOrder_missingTokenId_throws() {
        ExchangeSpecification spec = exchange.getExchangeSpecification();
        spec.setExchangeSpecificParametersItem("token_ids", new java.util.HashMap<String, String>());

        // Stub the dynamic resolver to return null so we hit the IOException
        // path even with an empty static map.
        org.knowm.xchange.polymarket.clob.PolymarketTokenResolver stubResolver =
                mock(org.knowm.xchange.polymarket.clob.PolymarketTokenResolver.class);
        when(stubResolver.resolveTokenId(any(String.class), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(null);
        tradeService.setTokenResolver(stubResolver);

        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("1"))
                .limitPrice(new BigDecimal("0.5"))
                .build();

        org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> tradeService.placeLimitOrder(order));
    }

    @Test
    void placeLimitOrder_fallsBackToDynamicResolverWhenNoStaticMap() throws IOException {
        ExchangeSpecification spec = exchange.getExchangeSpecification();
        spec.setExchangeSpecificParametersItem("token_ids", new java.util.HashMap<String, String>());

        String dynamicToken = "99999999999999999999999999999999999999999999999999999999999999999999999";
        org.knowm.xchange.polymarket.clob.PolymarketTokenResolver stubResolver =
                mock(org.knowm.xchange.polymarket.clob.PolymarketTokenResolver.class);
        when(stubResolver.resolveTokenId(any(String.class), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(dynamicToken);
        tradeService.setTokenResolver(stubResolver);

        Response ok = jsonResponse(200, "{\"orderID\":\"x\"}");
        when(mockCall.execute()).thenReturn(ok);

        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("1"))
                .limitPrice(new BigDecimal("0.5"))
                .build();
        tradeService.placeLimitOrder(order);

        org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient).newCall(cap.capture());
        okio.Buffer buf = new okio.Buffer();
        cap.getValue().body().writeTo(buf);
        JsonNode root = mapper.readTree(buf.readUtf8());
        assertThat(root.path("order").path("tokenId").asText()).isEqualTo(dynamicToken);
    }

    @Test
    void getOrder_filled_returnsFilledStatusAndSize() throws IOException {
        Response ok = jsonResponse(200,
                "{\"id\":\"0xabc\",\"status\":\"MATCHED\",\"side\":\"BUY\"," +
                        "\"price\":\"0.55\",\"original_size\":\"10\",\"size_matched\":\"10\"}");
        when(mockCall.execute()).thenReturn(ok);

        java.util.Collection<org.knowm.xchange.dto.Order> orders = tradeService.getOrder("0xabc");
        assertThat(orders).hasSize(1);
        org.knowm.xchange.dto.Order o = orders.iterator().next();
        assertThat(o.getStatus()).isEqualTo(org.knowm.xchange.dto.Order.OrderStatus.FILLED);
        assertThat(o.getId()).isEqualTo("0xabc");
        assertThat(o.getCumulativeAmount()).isEqualByComparingTo(new BigDecimal("10"));
        assertThat(o.getAveragePrice()).isEqualByComparingTo(new BigDecimal("0.55"));

        org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient).newCall(cap.capture());
        Request req = cap.getValue();
        assertThat(req.method()).isEqualTo("GET");
        // Path-style per py-clob-client (GET_ORDER = "/data/order/" + id), no ?id= query.
        assertThat(req.url().toString()).isEqualTo("https://clob.polymarket.com/data/order/0xabc");
        // The HMAC signs the full path including the order id, with no body.
        String expectedHmac = PolymarketAccountService.buildPolyHmacSignature(
                API_SECRET, Long.parseLong(req.header("POLY_TIMESTAMP")), "GET", "/data/order/0xabc", "");
        assertThat(req.header("POLY_SIGNATURE")).isEqualTo(expectedHmac);
    }

    @Test
    void getOrder_live_returnsOpenStatus() throws IOException {
        Response ok = jsonResponse(200,
                "{\"id\":\"0xdef\",\"status\":\"LIVE\",\"side\":\"SELL\"," +
                        "\"price\":\"0.42\",\"original_size\":\"7\",\"size_matched\":\"0\"}");
        when(mockCall.execute()).thenReturn(ok);

        java.util.Collection<org.knowm.xchange.dto.Order> orders = tradeService.getOrder("0xdef");
        assertThat(orders.iterator().next().getStatus())
                .isEqualTo(org.knowm.xchange.dto.Order.OrderStatus.OPEN);
    }

    @Test
    void getOrder_httpFailure_skipsId() throws IOException {
        Response failed = jsonResponse(500, "boom");
        when(mockCall.execute()).thenReturn(failed);
        java.util.Collection<org.knowm.xchange.dto.Order> orders = tradeService.getOrder("0xbad");
        assertThat(orders).isEmpty();
    }

    @Test
    void cancelOrder_postsDeleteWithHmacHeaders() throws IOException {
        Response ok = jsonResponse(200, "{\"canceled\":[\"0xabc123\"]}");
        when(mockCall.execute()).thenReturn(ok);

        boolean result = tradeService.cancelOrder("0xabc123");
        assertThat(result).isTrue();

        org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient).newCall(cap.capture());
        Request req = cap.getValue();
        assertThat(req.method()).isEqualTo("DELETE");
        assertThat(req.url().toString()).isEqualTo("https://clob.polymarket.com/order");
        assertThat(req.header("POLY_ADDRESS")).isEqualTo(ADDRESS);
        assertThat(req.header("POLY_API_KEY")).isEqualTo(API_KEY);
        assertThat(req.header("POLY_PASSPHRASE")).isEqualTo(PASSPHRASE);
        assertThat(req.header("POLY_SIGNATURE")).isNotBlank();
        assertThat(req.header("POLY_TIMESTAMP")).isNotBlank();

        okio.Buffer buf = new okio.Buffer();
        req.body().writeTo(buf);
        String bodyJson = buf.readUtf8();
        JsonNode root = mapper.readTree(bodyJson);
        assertThat(root.path("orderID").asText()).isEqualTo("0xabc123");
        String expectedHmac = PolymarketAccountService.buildPolyHmacSignature(
                API_SECRET, Long.parseLong(req.header("POLY_TIMESTAMP")), "DELETE", "/order", bodyJson);
        assertThat(req.header("POLY_SIGNATURE")).isEqualTo(expectedHmac);
    }

    @Test
    void placeLimitOrder_venueReturns200WithSuccessFalse_throwsWithErrorMsg() throws IOException {
        Response ok = jsonResponse(200, "{\"success\":false,\"errorMsg\":\"not enough balance\"}");
        when(mockCall.execute()).thenReturn(ok);

        LimitOrder order = new LimitOrder.Builder(OrderType.BID, new CurrencyPair("BTC-5M-UP", "USDC"))
                .originalAmount(new BigDecimal("1"))
                .limitPrice(new BigDecimal("0.5"))
                .build();

        IOException ex = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> tradeService.placeLimitOrder(order));
        assertThat(ex.getMessage()).contains("not enough balance");
    }

    private static Response jsonResponse(int code, String body) {
        return new Response.Builder()
                .request(new Request.Builder().url("https://clob.polymarket.com/order").build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("ok")
                .body(ResponseBody.create(body, MediaType.get("application/json")))
                .build();
    }

    private static void injectHttpClient(PolymarketTradeService svc, OkHttpClient client) throws Exception {
        Field f = PolymarketTradeService.class.getDeclaredField("client");
        f.setAccessible(true);
        f.set(svc, client);
    }
}
