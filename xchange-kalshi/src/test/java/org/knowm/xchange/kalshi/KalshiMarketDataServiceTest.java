package org.knowm.xchange.kalshi;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.Date;
import org.junit.jupiter.api.Test;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.marketdata.OrderBook;
import org.knowm.xchange.instrument.Instrument;

/**
 * Contract tests for {@link KalshiMarketDataService#parseOrderBook} against the LIVE
 * GetMarketOrderbook payload shape (fetched 2026-12-30): {@code orderbook_fp} with
 * {@code yes_dollars}/{@code no_dollars} string levels. Also covers the deprecated
 * integer-cent {@code orderbook} fallback.
 */
public class KalshiMarketDataServiceTest {

  static {
    System.setProperty("kalshi.skip.clock.calibration", "true");
  }

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Instrument INSTRUMENT = new CurrencyPair("KXBTC-26DEC3017-T58249.99", "USD");

  /** Live fixture from GET /trade-api/v2/markets/{ticker}/orderbook (2026-12-30). */
  private static final String LIVE_ORDERBOOK_FP =
      """
      {
       "orderbook_fp": {
        "no_dollars": [
         ["0.0100", "63433.00"],
         ["0.0200", "20000.00"],
         ["0.1000", "3333.00"],
         ["0.1200", "2000.00"],
         ["0.1500", "6933.38"],
         ["0.3000", "1111.00"],
         ["0.3900", "2.00"],
         ["0.4000", "581.00"],
         ["0.5000", "666.00"],
         ["0.5100", "2262.00"],
         ["0.7000", "476.00"],
         ["0.8000", "416.00"],
         ["0.9000", "370.00"],
         ["0.9500", "350.00"],
         ["0.9700", "100.00"],
         ["0.9800", "5340.00"],
         ["0.9900", "4875.00"]
        ],
        "yes_dollars": []
       }
      }
      """;

  @Test
  public void parsesLiveOrderbookFpShape_bestAskFirst() throws Exception {
    JsonNode root = MAPPER.readTree(LIVE_ORDERBOOK_FP);
    OrderBook book = KalshiMarketDataService.parseOrderBook(root, INSTRUMENT, new Date());

    // yes_dollars is empty -> no bids
    assertThat(book.getBids()).isEmpty();

    // 17 NO bids -> 17 implied YES asks at 1 - noPrice
    assertThat(book.getAsks()).hasSize(17);

    // Kalshi sends NO bids ascending (best NO bid 0.9900 LAST); after inversion and sorting,
    // the best (lowest) YES ask must be FIRST: 1 - 0.9900 = 0.0100 with size 4875.00.
    assertThat(book.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.0100"));
    assertThat(book.getAsks().get(0).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("4875.00"));

    // Worst YES ask last: 1 - 0.0100 = 0.9900 with size 63433.00.
    assertThat(book.getAsks().get(16).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.9900"));
    assertThat(book.getAsks().get(16).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("63433.00"));
  }

  @Test
  public void parsesYesDollarsAsBids_bestBidFirst() throws Exception {
    String json =
        """
        {
         "orderbook_fp": {
          "yes_dollars": [["0.4000", "100.00"], ["0.4100", "50.00"]],
          "no_dollars": [["0.5500", "20.00"], ["0.5600", "10.00"]]
         }
        }
        """;
    OrderBook book = KalshiMarketDataService.parseOrderBook(MAPPER.readTree(json), INSTRUMENT, new Date());

    // Bids sorted descending: best YES bid 0.41 first.
    assertThat(book.getBids()).hasSize(2);
    assertThat(book.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.4100"));
    assertThat(book.getBids().get(0).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("50.00"));

    // Asks sorted ascending: best implied YES ask = 1 - 0.56 = 0.44 first.
    assertThat(book.getAsks()).hasSize(2);
    assertThat(book.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.44"));
    assertThat(book.getAsks().get(0).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("10.00"));
  }

  @Test
  public void fallsBackToLegacyIntegerCentShape() throws Exception {
    String json =
        """
        {
         "orderbook": {
          "yes": [[1, 100], [2, 50]],
          "no": [[97, 10]]
         }
        }
        """;
    OrderBook book = KalshiMarketDataService.parseOrderBook(MAPPER.readTree(json), INSTRUMENT, new Date());

    assertThat(book.getBids()).hasSize(2);
    assertThat(book.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.02"));
    assertThat(book.getAsks()).hasSize(1);
    assertThat(book.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.03"));
    assertThat(book.getAsks().get(0).getOriginalAmount()).isEqualByComparingTo(new BigDecimal("10"));
  }

  @Test
  public void emptyPayloadYieldsEmptyBook() throws Exception {
    OrderBook book = KalshiMarketDataService.parseOrderBook(MAPPER.readTree("{}"), INSTRUMENT, new Date());
    assertThat(book.getBids()).isEmpty();
    assertThat(book.getAsks()).isEmpty();
  }
}
