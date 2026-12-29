package org.knowm.xchange.kalshi;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.marketdata.OrderBook;
import org.knowm.xchange.instrument.Instrument;

/**
 * Contract tests for the WS orderbook_snapshot/orderbook_delta parsing against the CURRENT
 * trade-api/ws/v2 message shape: snapshot levels {@code yes_dollars_fp}/{@code no_dollars_fp}
 * as [dollar-price string, fp-count string] pairs, delta fields {@code price_dollars} /
 * {@code delta_fp}. Legacy integer-cent fields must still parse as a fallback.
 */
public class KalshiStreamingOrderBookTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Instrument INSTRUMENT = new CurrencyPair("KXBTC15M-26DEC291830-30", "USD");

  private static JsonNode json(String s) throws Exception {
    return MAPPER.readTree(s);
  }

  @Test
  public void appliesCurrentSnapshotShape() throws Exception {
    KalshiStreamingMarketDataService.KalshiOrderBook book =
        new KalshiStreamingMarketDataService.KalshiOrderBook(INSTRUMENT);

    book.applySnapshot(
        json(
            """
            {
             "market_ticker": "KXBTC15M-26DEC291830-30",
             "yes_dollars_fp": [["0.4000", "100.00"], ["0.4100", "50.00"]],
             "no_dollars_fp": [["0.5500", "20.00"], ["0.5600", "10.00"]],
             "ts_ms": 1798586422608
            }
            """));

    OrderBook ob = book.toOrderBook();
    // Best YES bid first (0.41), best implied YES ask first (1 - 0.56 = 0.44).
    assertThat(ob.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.4100"));
    assertThat(ob.getBids().get(0).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("50.00"));
    assertThat(ob.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.44"));
    assertThat(ob.getAsks().get(0).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("10.00"));
  }

  @Test
  public void appliesCurrentDeltaShape() throws Exception {
    KalshiStreamingMarketDataService.KalshiOrderBook book =
        new KalshiStreamingMarketDataService.KalshiOrderBook(INSTRUMENT);
    book.applySnapshot(
        json("{\"yes_dollars_fp\": [[\"0.4000\", \"100.00\"]], \"no_dollars_fp\": []}"));

    // Add a better YES bid at 0.42
    book.applyDelta(
        json(
            """
            {"market_ticker": "KXBTC15M-26DEC291830-30",
             "price_dollars": "0.4200", "delta_fp": "25.00", "side": "yes", "ts_ms": 1798586422700}
            """));
    OrderBook ob = book.toOrderBook();
    assertThat(ob.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.4200"));
    assertThat(ob.getBids().get(0).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("25.00"));

    // Remove it again (negative delta)
    book.applyDelta(
        json(
            """
            {"price_dollars": "0.4200", "delta_fp": "-25.00", "side": "yes"}
            """));
    ob = book.toOrderBook();
    assertThat(ob.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.4000"));
  }

  @Test
  public void noSideDeltaMaintainsImpliedAsk() throws Exception {
    KalshiStreamingMarketDataService.KalshiOrderBook book =
        new KalshiStreamingMarketDataService.KalshiOrderBook(INSTRUMENT);
    book.applyDelta(json("{\"price_dollars\": \"0.9900\", \"delta_fp\": \"4875.00\", \"side\": \"no\"}"));

    OrderBook ob = book.toOrderBook();
    assertThat(ob.getAsks()).hasSize(1);
    assertThat(ob.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.0100"));
    assertThat(ob.getAsks().get(0).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("4875.00"));
  }

  @Test
  public void fallsBackToLegacyCentFields() throws Exception {
    KalshiStreamingMarketDataService.KalshiOrderBook book =
        new KalshiStreamingMarketDataService.KalshiOrderBook(INSTRUMENT);
    book.applySnapshot(json("{\"yes\": [[40, 100]], \"no\": [[56, 10]]}"));
    book.applyDelta(json("{\"price\": 42, \"delta\": 25, \"side\": \"yes\"}"));

    OrderBook ob = book.toOrderBook();
    assertThat(ob.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.42"));
    assertThat(ob.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.44"));
  }
}
