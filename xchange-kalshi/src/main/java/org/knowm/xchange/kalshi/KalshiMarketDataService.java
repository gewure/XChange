package org.knowm.xchange.kalshi;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.knowm.xchange.Exchange;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.Order;
import org.knowm.xchange.dto.marketdata.OrderBook;
import org.knowm.xchange.dto.marketdata.Ticker;
import org.knowm.xchange.dto.marketdata.Trades;
import org.knowm.xchange.dto.trade.LimitOrder;
import org.knowm.xchange.instrument.Instrument;
import org.knowm.xchange.service.marketdata.MarketDataService;
import org.knowm.xchange.exceptions.ExchangeSecurityException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class KalshiMarketDataService implements MarketDataService {

    private final KalshiExchange exchange;
    private final OkHttpClient client = new OkHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    public KalshiMarketDataService(Exchange exchange) {
        this.exchange = (KalshiExchange) exchange;
    }

    @Override
    public OrderBook getOrderBook(CurrencyPair currencyPair, Object... args) throws IOException {
        return getOrderBook((Instrument) currencyPair, args);
    }

    @Override
    public OrderBook getOrderBook(Instrument instrument, Object... args) throws IOException {
        String ticker = null;
        if (args != null && args.length > 0 && args[0] instanceof String) {
            ticker = (String) args[0];
        } else if (instrument != null && instrument.getBase() != null && instrument.getCounter() != null) {
            ticker = instrument.getBase().getCurrencyCode() + "-" + instrument.getCounter().getCurrencyCode();
        } else {
             throw new IllegalArgumentException("Market ticker is required as the first argument or derived from Instrument.");
        }

        String path = "/markets/" + ticker + "/orderbook";
        Request.Builder requestBuilder = new Request.Builder()
                .url(exchange.getExchangeSpecification().getSslUri() + path)
                .get();

        String apiKey = exchange.getExchangeSpecification().getApiKey();
        KalshiDigest signatureCreator = exchange.getSignatureCreator();

        if (apiKey != null && signatureCreator != null) {
            String timestamp = KalshiDigest.getCalibratedTimestamp(signatureCreator);
            String pathForSignature = "/trade-api/v2" + path;
            String signature = signatureCreator.sign(timestamp, "GET", pathForSignature);

            requestBuilder.addHeader("KALSHI-ACCESS-KEY", apiKey);
            requestBuilder.addHeader("KALSHI-ACCESS-SIGNATURE", signature);
            requestBuilder.addHeader("KALSHI-ACCESS-TIMESTAMP", timestamp);
        } else {
            throw new ExchangeSecurityException("Kalshi API requires authentication (apiKey and secretKey)");
        }

        Request request = requestBuilder.build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("Unexpected code " + response);

            JsonNode rootNode = mapper.readTree(response.body().string());
            return parseOrderBook(rootNode, instrument, new Date());
        }
    }

    /**
     * Parses a GetMarketOrderbook response into an XChange {@link OrderBook}.
     *
     * <p>Current payloads (2026) carry {@code orderbook_fp} with {@code yes_dollars} /
     * {@code no_dollars} levels, each a {@code ["0.0100","63433.00"]} string pair of
     * [dollar price, fixed-point contract count]. Legacy payloads carried {@code orderbook}
     * with {@code yes} / {@code no} levels of {@code [cents, count]} integers; those are
     * still accepted as a fallback.
     *
     * <p>Kalshi books only contain resting BUY orders: YES bids map to bids directly and NO
     * bids are implied YES asks at {@code 1 - noPrice}. Kalshi sorts both sides ascending by
     * their own price (best level LAST), so the resulting lists are explicitly sorted into
     * XChange order (best first: bids descending, asks ascending).
     */
    static OrderBook parseOrderBook(JsonNode rootNode, Instrument instrument, Date timestamp) {
        List<LimitOrder> bids = new ArrayList<>();
        List<LimitOrder> asks = new ArrayList<>();

        JsonNode fpNode = rootNode.get("orderbook_fp");
        if (fpNode != null && !fpNode.isNull()) {
            if (fpNode.has("yes_dollars") && fpNode.get("yes_dollars").isArray()) {
                for (JsonNode level : fpNode.get("yes_dollars")) {
                    BigDecimal price = new BigDecimal(level.get(0).asText());
                    BigDecimal size = new BigDecimal(level.get(1).asText());
                    bids.add(new LimitOrder(Order.OrderType.BID, size, instrument, "", timestamp, price));
                }
            }
            if (fpNode.has("no_dollars") && fpNode.get("no_dollars").isArray()) {
                for (JsonNode level : fpNode.get("no_dollars")) {
                    // A bid for no at price X is an ask for yes at price (1 - X)
                    BigDecimal noPrice = new BigDecimal(level.get(0).asText());
                    BigDecimal price = BigDecimal.ONE.subtract(noPrice);
                    BigDecimal size = new BigDecimal(level.get(1).asText());
                    asks.add(new LimitOrder(Order.OrderType.ASK, size, instrument, "", timestamp, price));
                }
            }
        } else {
            // Legacy fallback: deprecated integer-cent shape {"orderbook":{"yes":[[1,100],...],"no":[...]}}
            JsonNode legacyNode = rootNode.get("orderbook");
            if (legacyNode != null && !legacyNode.isNull()) {
                if (legacyNode.has("yes") && legacyNode.get("yes").isArray()) {
                    for (JsonNode level : legacyNode.get("yes")) {
                        BigDecimal price = new BigDecimal(level.get(0).asLong()).movePointLeft(2);
                        BigDecimal size = new BigDecimal(level.get(1).asText());
                        bids.add(new LimitOrder(Order.OrderType.BID, size, instrument, "", timestamp, price));
                    }
                }
                if (legacyNode.has("no") && legacyNode.get("no").isArray()) {
                    for (JsonNode level : legacyNode.get("no")) {
                        BigDecimal noPrice = new BigDecimal(level.get(0).asLong()).movePointLeft(2);
                        BigDecimal price = BigDecimal.ONE.subtract(noPrice);
                        BigDecimal size = new BigDecimal(level.get(1).asText());
                        asks.add(new LimitOrder(Order.OrderType.ASK, size, instrument, "", timestamp, price));
                    }
                }
            }
        }

        // sort=true: consumers (e.g. Lich REST seeding/watchdog) read get(0) as the best level.
        return new OrderBook(timestamp, asks, bids, true);
    }

    @Override
    public Ticker getTicker(CurrencyPair currencyPair, Object... args) throws IOException {
        throw new UnsupportedOperationException();
    }

    @Override
    public Trades getTrades(CurrencyPair currencyPair, Object... args) throws IOException {
        throw new UnsupportedOperationException();
    }
}
