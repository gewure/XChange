package org.knowm.xchange.kalshi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import info.bitrich.xchangestream.core.StreamingMarketDataService;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Observable;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.Order;
import org.knowm.xchange.dto.marketdata.OrderBook;
import org.knowm.xchange.dto.marketdata.Ticker;
import org.knowm.xchange.dto.marketdata.Trade;
import org.knowm.xchange.dto.trade.LimitOrder;
import org.knowm.xchange.instrument.Instrument;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.TreeMap;

public class KalshiStreamingMarketDataService implements StreamingMarketDataService {

    private final KalshiStreamingExchange exchange;
    private final KalshiStreamingService service;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, KalshiOrderBook> orderBooks = new ConcurrentHashMap<>();

    public KalshiStreamingMarketDataService(KalshiStreamingExchange exchange) {
        this.exchange = exchange;

        String url = exchange.getExchangeSpecification().getExchangeSpecificParametersItem("streaming_uri").toString();
        String apiKey = exchange.getExchangeSpecification().getApiKey();
        KalshiDigest signatureCreator = exchange.getSignatureCreator();

        this.service = new KalshiStreamingService(url, apiKey, signatureCreator);
    }

    public Completable connect() {
        return service.connect();
    }

    public Completable disconnect() {
        return service.disconnect();
    }

    public boolean isAlive() {
        return service.isSocketOpen();
    }

    @Override
    public Observable<OrderBook> getOrderBook(CurrencyPair currencyPair, Object... args) {
        return getOrderBook((Instrument) currencyPair, args);
    }

    @Override
    public Observable<OrderBook> getOrderBook(Instrument instrument, Object... args) {
        String ticker = null;
        if (args != null && args.length > 0 && args[0] instanceof String) {
            ticker = (String) args[0];
        } else if (instrument != null && instrument.getBase() != null && instrument.getCounter() != null) {
            ticker = instrument.getBase().getCurrencyCode() + "-" + instrument.getCounter().getCurrencyCode();
        } else {
             throw new IllegalArgumentException("Market ticker is required as the first argument or derived from Instrument.");
        }

        final String finalTicker = ticker;

        String channelName = "orderbook_delta-" + finalTicker;
        return service.subscribeChannel(channelName, finalTicker)
                .map(node -> {
                    String type = node.get("type").asText();
                    JsonNode msg = node.get("msg");

                    KalshiOrderBook localBook = orderBooks.computeIfAbsent(finalTicker, k -> new KalshiOrderBook(instrument));

                    if ("orderbook_snapshot".equals(type)) {
                        localBook.applySnapshot(msg);
                    } else if ("orderbook_delta".equals(type)) {
                        localBook.applyDelta(msg);
                    }

                    return localBook.toOrderBook();
                });
    }

    @Override
    public Observable<Ticker> getTicker(CurrencyPair currencyPair, Object... args) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Observable<Trade> getTrades(CurrencyPair currencyPair, Object... args) {
        throw new UnsupportedOperationException();
    }

    /**
     * Local book rebuilt from {@code orderbook_snapshot} / {@code orderbook_delta} WS messages.
     * Current (2026) message fields are {@code yes_dollars_fp}/{@code no_dollars_fp} snapshot
     * levels of [dollar-price string, fp-count string] pairs and {@code price_dollars} /
     * {@code delta_fp} delta fields; the deprecated integer-cent fields ({@code yes}/{@code no},
     * {@code price}/{@code delta}) are still accepted as a fallback. Package-private for tests.
     */
    static class KalshiOrderBook {
        private final Instrument instrument;
        // Bids: Yes side. Higher price is better. (Reverse order: highest first)
        private final TreeMap<BigDecimal, BigDecimal> bids = new TreeMap<>(java.util.Collections.reverseOrder());
        // Asks: No side. Lower price is better. (Natural order: lowest first)
        private final TreeMap<BigDecimal, BigDecimal> asks = new TreeMap<>();
        private Date lastUpdate = new Date();

        public KalshiOrderBook(Instrument instrument) {
            this.instrument = instrument;
        }

        public synchronized void applySnapshot(JsonNode msg) {
            bids.clear();
            asks.clear();

            if (msg.has("yes_dollars_fp")) {
                for (JsonNode level : msg.get("yes_dollars_fp")) {
                    BigDecimal price = new BigDecimal(level.get(0).asText());
                    BigDecimal size = new BigDecimal(level.get(1).asText());
                    if (size.compareTo(BigDecimal.ZERO) > 0) {
                        bids.put(price, size);
                    }
                }
            }
            if (msg.has("no_dollars_fp")) {
                for (JsonNode level : msg.get("no_dollars_fp")) {
                    BigDecimal noPrice = new BigDecimal(level.get(0).asText());
                    BigDecimal askPrice = BigDecimal.ONE.subtract(noPrice);
                    BigDecimal size = new BigDecimal(level.get(1).asText());
                    if (size.compareTo(BigDecimal.ZERO) > 0) {
                        asks.put(askPrice, size);
                    }
                }
            }
            // Legacy fallback: deprecated integer-cent snapshot fields "yes"/"no".
            if (!msg.has("yes_dollars_fp") && msg.has("yes")) {
                for (JsonNode level : msg.get("yes")) {
                    BigDecimal price = new BigDecimal(level.get(0).asLong()).movePointLeft(2);
                    BigDecimal size = new BigDecimal(level.get(1).asText());
                    if (size.compareTo(BigDecimal.ZERO) > 0) {
                        bids.put(price, size);
                    }
                }
            }
            if (!msg.has("no_dollars_fp") && msg.has("no")) {
                for (JsonNode level : msg.get("no")) {
                    BigDecimal noPrice = new BigDecimal(level.get(0).asLong()).movePointLeft(2);
                    BigDecimal askPrice = BigDecimal.ONE.subtract(noPrice);
                    BigDecimal size = new BigDecimal(level.get(1).asText());
                    if (size.compareTo(BigDecimal.ZERO) > 0) {
                        asks.put(askPrice, size);
                    }
                }
            }
            lastUpdate = new Date();
        }

        public synchronized void applyDelta(JsonNode msg) {
            // Current fields: price_dollars (dollar string) + delta_fp (fp string);
            // legacy fallback: price (integer cents) + delta (integer count).
            BigDecimal price = msg.hasNonNull("price_dollars")
                    ? new BigDecimal(msg.get("price_dollars").asText())
                    : new BigDecimal(msg.get("price").asLong()).movePointLeft(2);
            BigDecimal deltaSize = msg.hasNonNull("delta_fp")
                    ? new BigDecimal(msg.get("delta_fp").asText())
                    : new BigDecimal(msg.get("delta").asText());
            String side = msg.get("side").asText();

            if ("yes".equals(side)) {
                BigDecimal currentSize = bids.getOrDefault(price, BigDecimal.ZERO);
                BigDecimal newSize = currentSize.add(deltaSize);
                if (newSize.compareTo(BigDecimal.ZERO) <= 0) {
                    bids.remove(price);
                } else {
                    bids.put(price, newSize);
                }
            } else if ("no".equals(side)) {
                BigDecimal askPrice = BigDecimal.ONE.subtract(price);
                BigDecimal currentSize = asks.getOrDefault(askPrice, BigDecimal.ZERO);
                BigDecimal newSize = currentSize.add(deltaSize);
                if (newSize.compareTo(BigDecimal.ZERO) <= 0) {
                    asks.remove(askPrice);
                } else {
                    asks.put(askPrice, newSize);
                }
            }

            if (msg.has("ts_ms")) {
                lastUpdate = new Date(msg.get("ts_ms").asLong());
            } else {
                lastUpdate = new Date();
            }
        }

        public synchronized OrderBook toOrderBook() {
            // YES bids on Kalshi are direct: you place a YES BUY order
            List<LimitOrder> bidOrders = new ArrayList<>(bids.size());
            for (Map.Entry<BigDecimal, BigDecimal> entry : bids.entrySet()) {
                LimitOrder o = new LimitOrder.Builder(Order.OrderType.BID, instrument)
                        .originalAmount(entry.getValue())
                        .timestamp(lastUpdate)
                        .limitPrice(entry.getKey())
                        .userReference("direct")
                        .build();
                bidOrders.add(o);
            }

            // Kalshi asks are implied from NO bids: to get YES at this price you buy NO
            List<LimitOrder> askOrders = new ArrayList<>(asks.size());
            for (Map.Entry<BigDecimal, BigDecimal> entry : asks.entrySet()) {
                LimitOrder o = new LimitOrder.Builder(Order.OrderType.ASK, instrument)
                        .originalAmount(entry.getValue())
                        .timestamp(lastUpdate)
                        .limitPrice(entry.getKey())
                        .userReference("implied")
                        .build();
                askOrders.add(o);
            }

            return new OrderBook(lastUpdate, askOrders, bidOrders);
        }
    }
}
