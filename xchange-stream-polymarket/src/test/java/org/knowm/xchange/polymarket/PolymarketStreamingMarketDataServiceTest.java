package org.knowm.xchange.polymarket;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.dto.marketdata.OrderBook;
import org.knowm.xchange.instrument.Instrument;
import org.knowm.xchange.polymarket.PolymarketStreamingMarketDataService.LocalOrderBook;

/**
 * Contract tests for the market-channel message handling against the CURRENT WS payloads:
 * array-of-book initial snapshots (EVERY element applied), {@code book} snapshots with
 * bids/asks (and legacy buys/sells), and BOTH {@code price_change} shapes — the batched
 * {@code price_changes[]} (asset_id per entry) and the per-asset {@code changes[]}
 * (top-level asset_id).
 */
public class PolymarketStreamingMarketDataServiceTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Instrument INSTRUMENT = new CurrencyPair("BTC-15M-UP", "USD");
  private static final String YES = "111";
  private static final String NO = "222";

  private static JsonNode json(String s) throws Exception {
    return MAPPER.readTree(s);
  }

  @Test
  public void initialArraySnapshotAppliesAllElements() throws Exception {
    Map<String, LocalOrderBook> books = new HashMap<>();
    // Live shape: the first message after subscribing is an array with one book per asset id.
    PolymarketStreamingMarketDataService.applyMessage(books, json(
        """
        [
         {"event_type":"book","asset_id":"111","market":"0x01","timestamp":"1798586422608",
          "bids":[{"price":"0.40","size":"10"}],"asks":[{"price":"0.45","size":"20"}]},
         {"event_type":"book","asset_id":"222","market":"0x01","timestamp":"1798586422608",
          "bids":[{"price":"0.54","size":"30"}],"asks":[{"price":"0.61","size":"40"}]}
        ]
        """), YES, NO);

    assertThat(books).containsKeys(YES, NO);

    OrderBook combined = books.get(YES).toCombinedOrderBook(INSTRUMENT, books.get(NO));
    // Direct YES bid 0.40 vs implied YES bid from NO ask: 1 - 0.61 = 0.39 -> best bid 0.40.
    assertThat(combined.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.40"));
    // Direct YES ask 0.45 vs implied YES ask from NO bid: 1 - 0.54 = 0.46 -> best ask 0.45.
    assertThat(combined.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.45"));
    // Both books contributed: 2 bids and 2 asks in the combined book.
    assertThat(combined.getBids()).hasSize(2);
    assertThat(combined.getAsks()).hasSize(2);
  }

  @Test
  public void batchedPriceChangesShapeIsApplied() throws Exception {
    Map<String, LocalOrderBook> books = new HashMap<>();
    PolymarketStreamingMarketDataService.applyMessage(books, json(
        """
        {"event_type":"book","asset_id":"111","timestamp":"1798586422608",
         "bids":[{"price":"0.40","size":"10"}],"asks":[{"price":"0.45","size":"20"}]}
        """), YES, NO);

    PolymarketStreamingMarketDataService.applyMessage(books, json(
        """
        {"event_type":"price_change","market":"0x01","timestamp":"1798586423000",
         "price_changes":[
           {"asset_id":"111","price":"0.41","size":"5","side":"BUY","best_bid":"0.41","best_ask":"0.45"},
           {"asset_id":"111","price":"0.45","size":"0","side":"SELL","best_bid":"0.41","best_ask":"0.46"},
           {"asset_id":"999","price":"0.99","size":"7","side":"BUY","best_bid":"0.99","best_ask":"1"}
         ]}
        """), YES, NO);

    OrderBook book = books.get(YES).toOrderBook(INSTRUMENT);
    assertThat(book.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.41"));
    assertThat(book.getAsks()).isEmpty(); // size 0 removed the 0.45 ask
    assertThat(books).doesNotContainKey("999"); // unrelated asset ignored
  }

  @Test
  public void perAssetChangesShapeIsApplied() throws Exception {
    Map<String, LocalOrderBook> books = new HashMap<>();
    PolymarketStreamingMarketDataService.applyMessage(books, json(
        """
        {"event_type":"book","asset_id":"222","timestamp":"1798586422608",
         "bids":[{"price":"0.54","size":"30"}],"asks":[{"price":"0.61","size":"40"}]}
        """), YES, NO);

    // Per-asset shape: top-level asset_id + "changes" (no per-entry asset_id).
    PolymarketStreamingMarketDataService.applyMessage(books, json(
        """
        {"event_type":"price_change","asset_id":"222","market":"0x01","timestamp":"1798586424000",
         "changes":[
           {"price":"0.55","side":"BUY","size":"12"},
           {"price":"0.61","side":"SELL","size":"0"}
         ],"hash":"abc"}
        """), YES, NO);

    OrderBook book = books.get(NO).toOrderBook(INSTRUMENT);
    assertThat(book.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.55"));
    assertThat(book.getBids()).hasSize(2);
    assertThat(book.getAsks()).isEmpty(); // size 0 removed the 0.61 ask
  }

  @Test
  public void acceptsLegacyBuysSellsSnapshotKeys() throws Exception {
    Map<String, LocalOrderBook> books = new HashMap<>();
    PolymarketStreamingMarketDataService.applyMessage(books, json(
        """
        {"event_type":"book","asset_id":"111","timestamp":"1798586422608",
         "buys":[{"price":"0.40","size":"10"}],"sells":[{"price":"0.45","size":"20"}]}
        """), YES, NO);

    OrderBook book = books.get(YES).toOrderBook(INSTRUMENT);
    assertThat(book.getBids().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.40"));
    assertThat(book.getAsks().get(0).getLimitPrice()).isEqualByComparingTo(new BigDecimal("0.45"));
  }
}
