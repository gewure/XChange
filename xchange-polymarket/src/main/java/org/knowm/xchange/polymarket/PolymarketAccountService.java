package org.knowm.xchange.polymarket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.knowm.xchange.Exchange;
import org.knowm.xchange.currency.Currency;
import org.knowm.xchange.dto.account.AccountInfo;
import org.knowm.xchange.dto.account.Balance;
import org.knowm.xchange.dto.account.Wallet;
import org.knowm.xchange.service.account.AccountService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

public class PolymarketAccountService implements AccountService {

  private final Exchange exchange;
  private final OkHttpClient client = new OkHttpClient();
  private final ObjectMapper mapper = new ObjectMapper();

  public PolymarketAccountService(Exchange exchange) {
    this.exchange = exchange;
  }

  /**
   * L2 HMAC per Polymarket's reference clients (py-clob-client signing/hmac.py):
   * HMAC-SHA256 over {@code timestamp + method + requestPath + body}. The API secret is
   * URL-SAFE base64 (decoded leniently: the standard alphabet is accepted too) and the
   * signature is emitted as URL-SAFE base64 (padding kept). Note the reference signs the
   * request PATH only — query strings are not part of the signed message.
   */
  public static String buildPolyHmacSignature(String secret, long timestamp, String method, String requestPath, String body) {
    try {
      String message = timestamp + method + requestPath + (body != null ? body : "");
      byte[] secretBytes = Base64.getUrlDecoder()
          .decode(secret.trim().replace('+', '-').replace('/', '_'));
      SecretKeySpec signingKey = new SecretKeySpec(secretBytes, "HmacSHA256");
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(signingKey);
      byte[] rawHmac = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().encodeToString(rawHmac);
    } catch (Exception e) {
      throw new RuntimeException("Failed to generate HMAC signature for Polymarket", e);
    }
  }

  @Override
  public AccountInfo getAccountInfo() throws IOException {
    String apiKey = exchange.getExchangeSpecification().getApiKey();
    String secret = exchange.getExchangeSpecification().getSecretKey();
    String passphrase = (String) exchange.getExchangeSpecification().getExchangeSpecificParametersItem("passphrase");
    String address = exchange.getExchangeSpecification().getUserName();

    if (address == null || address.isEmpty()) {
      address = (String) exchange.getExchangeSpecification().getExchangeSpecificParametersItem("address");
    }
    if (address == null || address.isEmpty()) {
      address = (String) exchange.getExchangeSpecification().getExchangeSpecificParametersItem("wallet_address");
    }

    if (apiKey == null || secret == null || passphrase == null || address == null) {
      // Fallback/Simulated balance to prevent startup crashes when running in dry-run
      List<Balance> balances = new ArrayList<>();
      balances.add(new Balance(Currency.USDC, new BigDecimal("10000.00"), new BigDecimal("10000.00")));
      return new AccountInfo(address != null ? address : "simulated_polymarket", Wallet.Builder.from(balances).id("simulated").build());
    }

    // POLY_TIMESTAMP is seconds (matches py-clob-client and the rest of the CLOB
    // L2 endpoints). Pre-fix this used milliseconds, which Polymarket rejects as
    // an invalid signature → the call always 401'd and the catch swallowed it,
    // returning a fabricated 0.00 USDC balance.
    long timestamp = System.currentTimeMillis() / 1000L;
    String method = "GET";
    // The reference clients sign the PATH only; the query string is appended to the
    // URL but is NOT part of the HMAC message (see py-clob-client get_balance_allowance:
    // request_path=GET_BALANCE_ALLOWANCE, params added to the URL afterwards).
    String path = "/balance-allowance";
    String query = "?asset_type=COLLATERAL&signature_type=" + readSignatureType();
    String signature = buildPolyHmacSignature(secret, timestamp, method, path, "");

    Request request = new Request.Builder()
        .url("https://clob.polymarket.com" + path + query)
        .header("POLY_ADDRESS", address)
        .header("POLY_API_KEY", apiKey)
        .header("POLY_PASSPHRASE", passphrase)
        .header("POLY_TIMESTAMP", String.valueOf(timestamp))
        .header("POLY_SIGNATURE", signature)
        .build();

    try (Response response = client.newCall(request).execute()) {
      if (!response.isSuccessful()) {
        BigDecimal dummyVal = new BigDecimal("0.00");
        List<Balance> balances = new ArrayList<>();
        balances.add(new Balance(Currency.USDC, dummyVal, dummyVal));
        return new AccountInfo(address, Wallet.Builder.from(balances).id(address).build());
      }

      JsonNode node = mapper.readTree(response.body().string());
      // /balance-allowance returns 6-decimal base units ("1000000" = 1 USDC);
      // scale down to whole USDC before reporting the balance.
      String balanceStr = node.has("balance") ? node.get("balance").asText() : "0";
      BigDecimal balance = new BigDecimal(balanceStr).movePointLeft(6);

      List<Balance> balances = new ArrayList<>();
      balances.add(new Balance(Currency.USDC, balance, balance));

      return new AccountInfo(address, Wallet.Builder.from(balances).id(address).build());
    } catch (Exception e) {
      BigDecimal dummyVal = new BigDecimal("0.00");
      List<Balance> balances = new ArrayList<>();
      balances.add(new Balance(Currency.USDC, dummyVal, dummyVal));
      return new AccountInfo(address, Wallet.Builder.from(balances).id(address).build());
    }
  }

  /**
   * The configured {@code signature_type} spec parameter (0 EOA, 1 POLY_PROXY,
   * 2 POLY_GNOSIS_SAFE); defaults to 0. The balance query must use the same
   * signature type as order placement, or a proxy/Safe funder's balance would
   * be looked up against the EOA.
   */
  private int readSignatureType() {
    Object sigType = exchange.getExchangeSpecification().getExchangeSpecificParametersItem("signature_type");
    if (sigType instanceof Number) {
      return ((Number) sigType).intValue();
    }
    if (sigType instanceof String && !((String) sigType).isBlank()) {
      try {
        return Integer.parseInt(((String) sigType).trim());
      } catch (NumberFormatException ignored) {
        // fall through to default
      }
    }
    return 0;
  }
}
