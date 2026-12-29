package org.knowm.xchange.polymarket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.marketdata.OrderBook;
import org.knowm.xchange.instrument.Instrument;

/**
 * Contract tests for {@link PolymarketMarketDataService#parseOrderBook} against the LIVE CLOB
 * GET /book payload (fetched 2026-12-30). The venue sorts both sides worst-to-best (bids
 * ascending, asks descending), so the parser must return XChange order: best level first.
 */
public class PolymarketMarketDataServiceTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Instrument INSTRUMENT = new CurrencyPair("BTC-15M-UP", "USD");

  /** Live fixture from GET https://clob.polymarket.com/book?token_id=... (2026-12-30). */
  private static final String LIVE_BOOK =
      """
      {"market":"0x015268b5b3f3a2120170506f01b7101136000000000000000000000000000000",
       "asset_id":"597916988216631923814128975193568050829970829990000209678527896257801748480",
       "timestamp":"1798586422608","hash":"dabeb197726ab9ce12e5fa3dbcc582f5491c229d",
       "bids":[],
       "asks":[{"price":"0.999","size":"164257"},{"price":"0.998","size":"10000"},
        {"price":"0.994","size":"10000"},{"price":"0.99","size":"11584"},
        {"price":"0.988","size":"1000"},{"price":"0.987","size":"55555"},
        {"price":"0.986","size":"1428"},{"price":"0.984","size":"1875"},
        {"price":"0.98","size":"6900"},{"price":"0.979","size":"500"},
        {"price":"0.9","size":"1071"},{"price":"0.8","size":"537"},
        {"price":"0.73","size":"40"},{"price":"0.5","size":"5"},
        {"price":"0.25","size":"100"},{"price":"0.031","size":"176"},
        {"price":"0.01","size":"11525.8"},{"price":"0.005","size":"40"},
        {"price":"0.001","size":"435175.58"}],
       "min_order_size":"5","tick_size":"0.001","neg_risk":false,
       "last_trade_price":"0.999","version":"v2"}
      """;

  @Test
  public void parsesLiveBook_bestAskFirstDespiteVenueDescendingOrder() throws Exception {
    OrderBook book =
        PolymarketMarketDataService.parseOrderBook(MAPPER.readTree(LIVE_BOOK), INSTRUMENT);

    assertThat(book.getBids()).isEmpty();
    assertThat(book.getAsks()).hasSize(19);
    // Venue sends asks descending (0.999 first); XChange order puts the BEST (lowest) ask first.
    assertThat(book.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.001"));
    assertThat(book.getAsks().get(0).getOriginalAmount())
        .isEqualByComparingTo(new BigDecimal("435175.58"));
    assertThat(book.getAsks().get(18).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.999"));
    assertThat(book.getTimeStamp().getTime()).isEqualTo(1798586422608L);
  }

  @Test
  public void sortsBidsBestFirst() throws Exception {
    String json =
        """
        {"timestamp":"1798586422608",
         "bids":[{"price":"0.001","size":"10"},{"price":"0.09","size":"20"},{"price":"0.097","size":"30"}],
         "asks":[{"price":"0.999","size":"40"},{"price":"0.106","size":"50"},{"price":"0.104","size":"60"}]}
        """;
    OrderBook book = PolymarketMarketDataService.parseOrderBook(MAPPER.readTree(json), INSTRUMENT);

    // Venue sends bids ascending (worst first); best bid must come first.
    assertThat(book.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.097"));
    assertThat(book.getBids().get(2).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.001"));
    assertThat(book.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.104"));
  }

  @Test
  public void acceptsLegacyBuysSellsKeys() throws Exception {
    String json =
        """
        {"buys":[{"price":"0.40","size":"10"}],"sells":[{"price":"0.60","size":"20"}]}
        """;
    OrderBook book = PolymarketMarketDataService.parseOrderBook(MAPPER.readTree(json), INSTRUMENT);
    assertThat(book.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.40"));
    assertThat(book.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.60"));
  }
}
