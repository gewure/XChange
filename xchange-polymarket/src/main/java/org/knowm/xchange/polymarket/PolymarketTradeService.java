package org.knowm.xchange.polymarket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.knowm.xchange.Exchange;
import org.knowm.xchange.dto.Order;
import org.knowm.xchange.dto.Order.OrderType;
import org.knowm.xchange.dto.trade.LimitOrder;
import org.knowm.xchange.dto.trade.MarketOrder;
import org.knowm.xchange.dto.trade.OpenOrders;
import org.knowm.xchange.dto.trade.StopOrder;
import org.knowm.xchange.dto.trade.UserTrades;
import org.knowm.xchange.polymarket.clob.PolymarketDomain;
import org.knowm.xchange.polymarket.clob.PolymarketEIP712Signer;
import org.knowm.xchange.polymarket.clob.PolymarketOrder;
import org.knowm.xchange.polymarket.clob.PolymarketTokenResolver;
import org.knowm.xchange.service.trade.TradeService;
import org.knowm.xchange.service.trade.params.CancelOrderByIdParams;
import org.knowm.xchange.service.trade.params.CancelOrderParams;
import org.knowm.xchange.service.trade.params.TradeHistoryParams;
import org.knowm.xchange.service.trade.params.orders.OpenOrdersParams;
import org.web3j.crypto.ECKeyPair;
import org.web3j.utils.Numeric;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.util.Collection;
import java.util.Map;

/**
 * Polymarket CLOB trade service.
 *
 * Submits EIP-712 signed orders to the Polymarket CLOB REST API. Order
 * signing is delegated to {@link PolymarketEIP712Signer}; HMAC L2 auth
 * headers reuse the same construction as {@link PolymarketAccountService}.
 *
 * Spec parameters consumed (set by the caller via ExchangeSpecification):
 * <ul>
 *   <li>{@code address} (or username) — POLY_ADDRESS and order maker/signer</li>
 *   <li>{@code apiKey} — POLY_API_KEY and {@code owner} body field</li>
 *   <li>{@code secretKey} — base64-encoded HMAC secret for POLY_SIGNATURE</li>
 *   <li>{@code passphrase} — POLY_PASSPHRASE</li>
 *   <li>{@code signing_key} — hex-encoded EOA private key for EIP-712 signing</li>
 *   <li>{@code signature_type} — "0" (EOA, default), "1" (POLY_PROXY), "2" (POLY_GNOSIS_SAFE)</li>
 *   <li>{@code funder} — optional proxy/safe owner when signature_type != 0</li>
 *   <li>{@code token_ids} — {@code Map<String,String>} of CurrencyPair.toString() → tokenId</li>
 * </ul>
 */
public class PolymarketTradeService implements TradeService {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final String POLYMARKET_CLOB_HOST = "https://clob.polymarket.com";
    private static final int USDC_DECIMALS = 6;
    private static final int CONTRACT_DECIMALS = 6;

    private final Exchange exchange;
    @SuppressWarnings("unused")
    private final Polymarket polymarket;
    private OkHttpClient client = new OkHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();
    private PolymarketTokenResolver tokenResolver = new PolymarketTokenResolver();

    public PolymarketTradeService(Exchange exchange, Polymarket polymarket) {
        this.exchange = exchange;
        this.polymarket = polymarket;
    }

    /** Test hook: override the resolver so the suite stays offline. */
    void setTokenResolver(PolymarketTokenResolver resolver) {
        this.tokenResolver = resolver;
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
        throw new UnsupportedOperationException("Polymarket CLOB only accepts limit orders");
    }

    @Override
    public String placeLimitOrder(LimitOrder limitOrder) throws IOException {
        Credentials creds = readCredentials();
        ECKeyPair signingKey = readSigningKey(creds);
        String tokenId = lookupTokenId(limitOrder);
        PolymarketOrder signed = buildOrder(limitOrder, creds, tokenId);

        byte[] signature = PolymarketEIP712Signer.sign(PolymarketDomain.polygonCtfExchange(), signed, signingKey);
        String signatureHex = Numeric.toHexString(signature);

        // Wire encoding must match Polymarket's reference clients (py-clob-client /
        // python-order-utils SignedOrder.dict()): salt is a JSON NUMBER, the uint256
        // fields are decimal strings, side is the STRING "BUY"/"SELL" (the EIP-712
        // struct keeps uint8 0/1 — only the JSON transport differs), signatureType
        // is an integer and signature is the 0x-prefixed 65-byte hex signature.
        ObjectNode orderNode = mapper.createObjectNode();
        orderNode.put("salt", signed.salt().longValueExact());
        orderNode.put("maker", signed.maker());
        orderNode.put("signer", signed.signer());
        orderNode.put("taker", signed.taker());
        orderNode.put("tokenId", signed.tokenId().toString());
        orderNode.put("makerAmount", signed.makerAmount().toString());
        orderNode.put("takerAmount", signed.takerAmount().toString());
        orderNode.put("expiration", signed.expiration().toString());
        orderNode.put("nonce", signed.nonce().toString());
        orderNode.put("feeRateBps", signed.feeRateBps().toString());
        orderNode.put("side", signed.side().name());
        orderNode.put("signatureType", signed.signatureType().value());
        orderNode.put("signature", signatureHex);

        // Top-level body per the reference order_to_json: order, owner (the API key),
        // orderType, postOnly (always present, false for plain GTC orders).
        ObjectNode body = mapper.createObjectNode();
        body.set("order", orderNode);
        body.put("owner", creds.apiKey);
        body.put("orderType", "GTC");
        body.put("postOnly", false);

        String bodyJson = mapper.writeValueAsString(body);
        String path = "/order";
        long timestamp = System.currentTimeMillis() / 1000L;
        String hmacSig = PolymarketAccountService.buildPolyHmacSignature(
                creds.secret, timestamp, "POST", path, bodyJson);

        Request req = new Request.Builder()
                .url(POLYMARKET_CLOB_HOST + path)
                .post(RequestBody.create(bodyJson, JSON))
                .header("POLY_ADDRESS", creds.address)
                .header("POLY_API_KEY", creds.apiKey)
                .header("POLY_PASSPHRASE", creds.passphrase)
                .header("POLY_TIMESTAMP", String.valueOf(timestamp))
                .header("POLY_SIGNATURE", hmacSig)
                .header("Content-Type", "application/json")
                .build();

        try (Response response = client.newCall(req).execute()) {
            String respBody = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw new IOException("Polymarket order placement failed HTTP "
                        + response.code() + ": " + respBody);
            }
            JsonNode root = mapper.readTree(respBody);
            // The venue can reply 200 with success=false; surface the error message.
            if (root.path("success").isBoolean() && !root.path("success").asBoolean()) {
                throw new IOException("Polymarket rejected the order: "
                        + root.path("errorMsg").asText(respBody));
            }
            // Polymarket has returned the order id under various keys across API
            // revisions; tolerate the common ones.
            for (String key : new String[]{"orderID", "order_id", "id"}) {
                JsonNode n = root.path(key);
                if (!n.isMissingNode() && !n.asText().isEmpty()) {
                    return n.asText();
                }
            }
            JsonNode order = root.path("order");
            if (order.isObject()) {
                for (String key : new String[]{"orderID", "order_id", "id"}) {
                    JsonNode n = order.path(key);
                    if (!n.isMissingNode() && !n.asText().isEmpty()) {
                        return n.asText();
                    }
                }
            }
            throw new IOException("Polymarket order placement succeeded but response had no order id: "
                    + respBody);
        }
    }

    @Override
    public String placeStopOrder(StopOrder stopOrder) throws IOException {
        throw new UnsupportedOperationException("Polymarket CLOB does not support stop orders");
    }

    @Override
    public boolean cancelOrder(String orderId) throws IOException {
        Credentials creds = readCredentials();
        ObjectNode body = mapper.createObjectNode();
        body.put("orderID", orderId);
        String bodyJson = mapper.writeValueAsString(body);

        String path = "/order";
        long timestamp = System.currentTimeMillis() / 1000L;
        String hmacSig = PolymarketAccountService.buildPolyHmacSignature(
                creds.secret, timestamp, "DELETE", path, bodyJson);

        Request req = new Request.Builder()
                .url(POLYMARKET_CLOB_HOST + path)
                .delete(RequestBody.create(bodyJson, JSON))
                .header("POLY_ADDRESS", creds.address)
                .header("POLY_API_KEY", creds.apiKey)
                .header("POLY_PASSPHRASE", creds.passphrase)
                .header("POLY_TIMESTAMP", String.valueOf(timestamp))
                .header("POLY_SIGNATURE", hmacSig)
                .header("Content-Type", "application/json")
                .build();

        try (Response response = client.newCall(req).execute()) {
            if (!response.isSuccessful()) {
                String respBody = response.body() != null ? response.body().string() : "";
                throw new IOException("Polymarket cancel failed HTTP "
                        + response.code() + ": " + respBody);
            }
            return true;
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
     * Polymarket exposes order status via the data API under
     * {@code GET /data/order/<orderID>}. Response shape (per Polymarket
     * py-clob-client):
     * <pre>
     *   { "id", "status": "LIVE"|"MATCHED"|"CANCELED"|...,
     *     "side": "BUY"|"SELL", "price", "original_size", "size_matched" }
     * </pre>
     * Each id that resolves yields an {@link org.knowm.xchange.dto.trade.LimitOrder}
     * with status, cumulative filled, and the average fill price (or the limit
     * price for still-open orders).
     */
    @Override
    public Collection<Order> getOrder(String... orderIds) throws IOException {
        Credentials creds;
        try {
            creds = readCredentials();
        } catch (Exception e) {
            throw new IOException("Polymarket credentials missing: " + e.getMessage(), e);
        }
        java.util.List<Order> out = new java.util.ArrayList<>();
        for (String orderId : orderIds) {
            try {
                Order o = fetchOrder(orderId, creds);
                if (o != null) out.add(o);
            } catch (Exception e) {
                // Skip individual failures.
            }
        }
        return out;
    }

    private LimitOrder fetchOrder(String orderId, Credentials creds) throws IOException {
        // py-clob-client: GET_ORDER = "/data/order/" + orderId — PATH-style, not a
        // query parameter. The order id is part of the signed request path.
        String path = "/data/order/" + orderId;
        long timestamp = System.currentTimeMillis() / 1000L;
        String hmacSig = PolymarketAccountService.buildPolyHmacSignature(
                creds.secret, timestamp, "GET", path, "");

        Request req = new Request.Builder()
                .url(POLYMARKET_CLOB_HOST + path)
                .get()
                .header("POLY_ADDRESS", creds.address)
                .header("POLY_API_KEY", creds.apiKey)
                .header("POLY_PASSPHRASE", creds.passphrase)
                .header("POLY_TIMESTAMP", String.valueOf(timestamp))
                .header("POLY_SIGNATURE", hmacSig)
                .build();

        try (Response response = client.newCall(req).execute()) {
            String body = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw new IOException("Polymarket getOrder failed HTTP " + response.code() + ": " + body);
            }
            JsonNode node = mapper.readTree(body);
            // Some Polymarket responses wrap the order under "data" or return it directly.
            JsonNode order = node.has("id") ? node : node.path("data");
            if (order.isMissingNode() || !order.has("status")) {
                return null;
            }
            String status = order.path("status").asText("").toUpperCase(java.util.Locale.ROOT);
            Order.OrderStatus xchangeStatus;
            switch (status) {
                case "MATCHED":
                case "FILLED":   xchangeStatus = Order.OrderStatus.FILLED; break;
                case "LIVE":
                case "OPEN":     xchangeStatus = Order.OrderStatus.OPEN; break;
                case "CANCELED":
                case "CANCELLED":xchangeStatus = Order.OrderStatus.CANCELED; break;
                case "REJECTED": xchangeStatus = Order.OrderStatus.REJECTED; break;
                default:         xchangeStatus = Order.OrderStatus.UNKNOWN; break;
            }
            boolean isBuy = "BUY".equalsIgnoreCase(order.path("side").asText("BUY"));
            BigDecimal price = order.has("price") ? new BigDecimal(order.path("price").asText("0")) : BigDecimal.ZERO;
            BigDecimal original = order.has("original_size") ? new BigDecimal(order.path("original_size").asText("0")) : BigDecimal.ONE;
            BigDecimal matched = order.has("size_matched") ? new BigDecimal(order.path("size_matched").asText("0")) : BigDecimal.ZERO;

            return new LimitOrder.Builder(isBuy ? OrderType.BID : OrderType.ASK,
                    new org.knowm.xchange.currency.CurrencyPair("YES", "USDC"))
                    .id(orderId)
                    .originalAmount(original)
                    .cumulativeAmount(matched)
                    .averagePrice(price)
                    .limitPrice(price)
                    .orderStatus(xchangeStatus)
                    .timestamp(new java.util.Date())
                    .build();
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────────────

    private PolymarketOrder buildOrder(LimitOrder lo, Credentials creds, String tokenId) {
        BigDecimal price = lo.getLimitPrice();
        BigDecimal size = lo.getOriginalAmount();
        if (price == null || size == null) {
            throw new IllegalArgumentException("LimitOrder must have a limit price and original amount");
        }
        // Polymarket uses 6-decimal scaling for both USDC and outcome contracts.
        // setScale(HALF_UP) applies before the move so fractional precision below
        // the grid is rounded rather than silently truncated by toBigInteger().
        BigInteger contractsScaled = size.setScale(CONTRACT_DECIMALS, RoundingMode.HALF_UP)
                .movePointRight(CONTRACT_DECIMALS).toBigInteger();
        BigInteger usdcScaled = price.multiply(size).setScale(USDC_DECIMALS, RoundingMode.HALF_UP)
                .movePointRight(USDC_DECIMALS).toBigInteger();

        boolean isBuy = lo.getType() == OrderType.BID;
        BigInteger makerAmount = isBuy ? usdcScaled : contractsScaled;
        BigInteger takerAmount = isBuy ? contractsScaled : usdcScaled;

        // Use the funder when configured (POLY_PROXY / POLY_GNOSIS_SAFE), else the EOA.
        String maker = creds.funder != null && !creds.funder.isEmpty() ? creds.funder : creds.address;

        // 63-bit random salt: the reference clients serialize salt as a JSON NUMBER,
        // so keep it within a signed 64-bit integer (longValueExact at serialization).
        BigInteger salt = BigInteger.valueOf(random.nextLong() & Long.MAX_VALUE);

        return PolymarketOrder.builder()
                .salt(salt)
                .maker(maker)
                .signer(creds.address)
                .taker("0x0000000000000000000000000000000000000000")
                .tokenId(new BigInteger(tokenId))
                .makerAmount(makerAmount)
                .takerAmount(takerAmount)
                .expiration(BigInteger.ZERO)
                .nonce(BigInteger.ZERO)
                .feeRateBps(BigInteger.ZERO)
                .side(isBuy ? PolymarketOrder.Side.BUY : PolymarketOrder.Side.SELL)
                .signatureType(creds.signatureType)
                .build();
    }

    @SuppressWarnings("unchecked")
    private String lookupTokenId(LimitOrder lo) throws IOException {
        String pairKey = lo.getInstrument().toString();
        // 1) Operator override via the static token_ids spec map wins. Useful for
        //    testing against a fixed market or when gamma-api is down.
        Object raw = exchange.getExchangeSpecification().getExchangeSpecificParametersItem("token_ids");
        if (raw instanceof Map) {
            Map<String, String> tokenIds = (Map<String, String>) raw;
            String fromMap = tokenIds.get(pairKey);
            if (fromMap != null && !fromMap.isBlank()) return fromMap;
        }
        // 2) Otherwise dynamically resolve via gamma-api. The resolver caches
        //    within a window so we don't spam the endpoint on a hot signal.
        String resolved = tokenResolver.resolveTokenId(pairKey, System.currentTimeMillis() / 1000L);
        if (resolved != null && !resolved.isBlank()) return resolved;
        throw new IOException("No tokenId for pair " + pairKey
                + " — neither token_ids override nor gamma-api lookup yielded a value.");
    }

    private Credentials readCredentials() {
        Credentials c = new Credentials();
        c.apiKey = exchange.getExchangeSpecification().getApiKey();
        c.secret = exchange.getExchangeSpecification().getSecretKey();
        c.passphrase = (String) exchange.getExchangeSpecification().getExchangeSpecificParametersItem("passphrase");
        c.address = (String) exchange.getExchangeSpecification().getExchangeSpecificParametersItem("address");
        if (c.address == null) {
            c.address = (String) exchange.getExchangeSpecification().getExchangeSpecificParametersItem("wallet_address");
        }
        if (c.address == null) {
            c.address = exchange.getExchangeSpecification().getUserName();
        }
        c.funder = (String) exchange.getExchangeSpecification().getExchangeSpecificParametersItem("funder");
        Object sigType = exchange.getExchangeSpecification().getExchangeSpecificParametersItem("signature_type");
        int sigInt = 0;
        if (sigType instanceof Number) sigInt = ((Number) sigType).intValue();
        else if (sigType instanceof String && !((String) sigType).isBlank()) sigInt = Integer.parseInt(((String) sigType).trim());
        c.signatureType = PolymarketOrder.SignatureType.fromValue(sigInt);
        return c;
    }

    private ECKeyPair readSigningKey(Credentials creds) throws IOException {
        String key = (String) exchange.getExchangeSpecification().getExchangeSpecificParametersItem("signing_key");
        if (key == null || key.isBlank()) {
            throw new IOException("Polymarket placeLimitOrder requires signing_key spec parameter (hex-encoded EOA private key)");
        }
        ECKeyPair pair;
        try {
            pair = ECKeyPair.create(Numeric.toBigInt(key));
        } catch (Exception e) {
            throw new IOException("Failed to parse Polymarket signing key: " + e.getMessage(), e);
        }
        // Verify the key derives to the configured signer address. Mismatches are
        // catastrophic (every order would be rejected by the CTF Exchange's
        // recover() check) and should fail loudly at place time, not silently
        // 401 at the venue. Skipped only for POLY_PROXY/POLY_GNOSIS_SAFE where
        // the maker is a contract address; signer must still match the EOA but
        // we keep that requirement explicit on the caller.
        if (creds.signatureType == PolymarketOrder.SignatureType.EOA && creds.address != null) {
            String derived = "0x" + org.web3j.crypto.Keys.getAddress(pair);
            if (!derived.equalsIgnoreCase(creds.address)) {
                throw new IOException("Polymarket signing_key derives to " + derived
                        + " but configured address is " + creds.address
                        + " — every signed order would be rejected by the venue. Check POLYMARKET_ADDRESS / POLYMARKET_SIGNING_KEY.");
            }
        }
        return pair;
    }

    private static final class Credentials {
        String apiKey;
        String secret;
        String passphrase;
        String address;
        String funder;
        PolymarketOrder.SignatureType signatureType;
    }
}
