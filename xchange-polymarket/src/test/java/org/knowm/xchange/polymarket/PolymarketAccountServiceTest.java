package org.knowm.xchange.polymarket;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.knowm.xchange.Exchange;
import org.knowm.xchange.ExchangeSpecification;
import org.knowm.xchange.dto.account.AccountInfo;
import org.knowm.xchange.currency.Currency;
import okhttp3.*;
import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

public class PolymarketAccountServiceTest {

  private Exchange exchange;
  private PolymarketAccountService accountService;
  private OkHttpClient mockClient;
  private Call mockCall;
  private Response mockResponse;
  private ResponseBody mockResponseBody;
  private Request dummyRequest;

  @BeforeEach
  void setUp() throws Exception {
    exchange = mock(Exchange.class);
    mockClient = mock(OkHttpClient.class);
    mockCall = mock(Call.class);

    ExchangeSpecification spec = new ExchangeSpecification(PolymarketExchange.class);
    spec.setApiKey("test-api-key");
    spec.setSecretKey(Base64.getEncoder().encodeToString("test-secret".getBytes()));
    spec.setExchangeSpecificParametersItem("passphrase", "test-passphrase");
    spec.setUserName("0x1234567890123456789012345678901234567890");
    spec.setSslUri("https://clob.polymarket.com");

    when(exchange.getExchangeSpecification()).thenReturn(spec);

    accountService = new PolymarketAccountService(exchange);

    Field clientField = PolymarketAccountService.class.getDeclaredField("client");
    clientField.setAccessible(true);
    clientField.set(accountService, mockClient);

    dummyRequest = new Request.Builder().url("https://clob.polymarket.com").build();
  }

  /** URL-safe base64 of the dummy test secret {@code 0123456789abcdef0123456789abcdef}. */
  private static final String TEST_SECRET = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

  /**
   * Fixtures computed with Polymarket's reference algorithm (py-clob-client
   * signing/hmac.py): HMAC-SHA256 over {@code timestamp + method + path + body},
   * URL-safe base64 secret in, URL-safe base64 signature out (padding kept).
   */
  @Test
  void testBuildPolyHmacSignature_matchesReferenceFixtures() {
    assertThat(PolymarketAccountService.buildPolyHmacSignature(
            TEST_SECRET, 1700000000L, "POST", "/order", "{\"order\":{\"salt\":\"1\"}}"))
        .isEqualTo("HipY1bluppmqI64sI7-o8jcZWOOSNdP_Y2QPyF7zHyw=");
    assertThat(PolymarketAccountService.buildPolyHmacSignature(
            TEST_SECRET, 1700000000L, "GET", "/balance-allowance", ""))
        .isEqualTo("BbGyzydvdWIGOSpUQI5jugTLPRiYooXrnU9iKOQlgeU=");
    assertThat(PolymarketAccountService.buildPolyHmacSignature(
            TEST_SECRET, 1700000000L, "GET", "/data/order/0xabc", ""))
        .isEqualTo("om9eWoI9P-esKHROnTZP87YM-1KImlmQ4Yns5zL0nn4=");
  }

  @Test
  void testBuildPolyHmacSignature_emitsUrlSafeAlphabet() {
    // Sweep inputs so the raw HMAC bytes hit values that standard base64 would
    // encode as '+' or '/'; the emitted signature must never contain either.
    for (int i = 0; i < 50; i++) {
      String sig = PolymarketAccountService.buildPolyHmacSignature(
          TEST_SECRET, 1700000000L + i, "GET", "/x" + i, "");
      assertThat(sig).matches("^[A-Za-z0-9_=-]+$");
    }
  }

  @Test
  void testBuildPolyHmacSignature_acceptsStandardBase64SecretLeniently() {
    // Same key bytes offered in both alphabets must produce the same signature.
    byte[] keyBytes = new byte[]{(byte) 0xfb, (byte) 0xef, (byte) 0xff, 0x01, 0x02, 0x03,
        (byte) 0xfa, (byte) 0xce, (byte) 0xb0, 0x0c, (byte) 0xff, (byte) 0xee};
    String standard = Base64.getEncoder().encodeToString(keyBytes);
    String urlSafe = Base64.getUrlEncoder().encodeToString(keyBytes);
    assertThat(standard).isNotEqualTo(urlSafe); // ensure the vectors actually differ
    assertThat(PolymarketAccountService.buildPolyHmacSignature(standard, 1L, "GET", "/x", ""))
        .isEqualTo(PolymarketAccountService.buildPolyHmacSignature(urlSafe, 1L, "GET", "/x", ""));
  }

  @Test
  void testGetAccountInfo_missingCredentials_returnsFallback() throws Exception {
    // Arrange
    ExchangeSpecification spec = new ExchangeSpecification(PolymarketExchange.class); // empty credentials
    when(exchange.getExchangeSpecification()).thenReturn(spec);

    // Act
    AccountInfo info = accountService.getAccountInfo();

    // Assert
    assertThat(info.getUsername()).isEqualTo("simulated_polymarket");
    assertThat(info.getWallet().getBalance(Currency.USDC).getAvailable()).isEqualByComparingTo("10000.00");
  }

  @Test
  void testGetAccountInfo_success_scalesSixDecimalBaseUnitsToUsdc() throws Exception {
    // Arrange: /balance-allowance returns 6-decimal base units (1_234_560_000 = 1234.56 USDC).
    mockResponseBody = ResponseBody.create(
        "{\"balance\":\"1234560000\"}",
        MediaType.get("application/json")
    );
    mockResponse = new Response.Builder()
        .request(dummyRequest)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(mockResponseBody)
        .build();

    when(mockClient.newCall(any(Request.class))).thenReturn(mockCall);
    when(mockCall.execute()).thenReturn(mockResponse);

    // Act
    AccountInfo info = accountService.getAccountInfo();

    // Assert
    assertThat(info.getUsername()).isEqualTo("0x1234567890123456789012345678901234567890");
    assertThat(info.getWallet().getBalance(Currency.USDC).getAvailable()).isEqualByComparingTo("1234.56");

    // The URL carries the query, but the HMAC signs the PATH only (reference behavior).
    org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
    verify(mockClient).newCall(cap.capture());
    Request req = cap.getValue();
    assertThat(req.url().toString())
        .isEqualTo("https://clob.polymarket.com/balance-allowance?asset_type=COLLATERAL&signature_type=0");
    String secret = exchange.getExchangeSpecification().getSecretKey();
    String expected = PolymarketAccountService.buildPolyHmacSignature(
        secret, Long.parseLong(req.header("POLY_TIMESTAMP")), "GET", "/balance-allowance", "");
    assertThat(req.header("POLY_SIGNATURE")).isEqualTo(expected);
  }

  @Test
  void testGetAccountInfo_usesConfiguredSignatureTypeInQuery() throws Exception {
    exchange.getExchangeSpecification().setExchangeSpecificParametersItem("signature_type", "1");
    mockResponseBody = ResponseBody.create("{\"balance\":\"0\"}", MediaType.get("application/json"));
    mockResponse = new Response.Builder()
        .request(dummyRequest)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(mockResponseBody)
        .build();
    when(mockClient.newCall(any(Request.class))).thenReturn(mockCall);
    when(mockCall.execute()).thenReturn(mockResponse);

    accountService.getAccountInfo();

    org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
    verify(mockClient).newCall(cap.capture());
    assertThat(cap.getValue().url().toString()).endsWith("signature_type=1");
  }

  @Test
  void testGetAccountInfo_httpError_returnsZeroBalance() throws Exception {
    // Arrange
    mockResponseBody = ResponseBody.create(
        "Error message from server",
        MediaType.get("text/plain")
    );
    mockResponse = new Response.Builder()
        .request(dummyRequest)
        .protocol(Protocol.HTTP_1_1)
        .code(500)
        .message("Internal Server Error")
        .body(mockResponseBody)
        .build();

    when(mockClient.newCall(any(Request.class))).thenReturn(mockCall);
    when(mockCall.execute()).thenReturn(mockResponse);

    // Act
    AccountInfo info = accountService.getAccountInfo();

    // Assert
    assertThat(info.getWallet().getBalance(Currency.USDC).getAvailable()).isEqualByComparingTo("0.00");
  }

  @Test
  void testGetAccountInfo_exception_returnsZeroBalance() throws Exception {
    // Arrange
    when(mockClient.newCall(any(Request.class))).thenReturn(mockCall);
    when(mockCall.execute()).thenThrow(new IOException("Connection timed out"));

    // Act
    AccountInfo info = accountService.getAccountInfo();

    // Assert
    assertThat(info.getWallet().getBalance(Currency.USDC).getAvailable()).isEqualByComparingTo("0.00");
  }
}
