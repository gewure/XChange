package org.knowm.xchange.polymarket.clob;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Dynamic Polymarket token-ID resolver.
 *
 * Polymarket's rolling outcome markets (e.g. {@code btc-updown-5m-<ts>})
 * have a fresh tokenId pair per window. This resolver matches the logic
 * used by Lich's {@code fetchPolymarketTokenId} so the operator doesn't
 * have to keep refreshing {@code POLYMARKET_TOKEN_IDS}.
 */
class PolymarketTokenResolverTest {

    private static final String YES_TOKEN =
            "21742635242834006530489945200236402324908953931649808801550993071375924765352";
    private static final String NO_TOKEN =
            "48331204736912236902929872361345029462343459382987509854654898329012345678901";

    private OkHttpClient mockClient;
    private Call mockCall;
    private PolymarketTokenResolver resolver;

    @BeforeEach
    void setUp() {
        mockClient = mock(OkHttpClient.class);
        mockCall = mock(Call.class);
        resolver = new PolymarketTokenResolver(mockClient);
        when(mockClient.newCall(any(Request.class))).thenReturn(mockCall);
    }

    @Test
    void resolve_upPair_returnsYesToken() throws IOException {
        Response ok = jsonResponse(buildEventResponse(YES_TOKEN, NO_TOKEN));
        when(mockCall.execute()).thenReturn(ok);

        String tokenId = resolver.resolveTokenId("BTC-5M-UP/USDC", 1_700_000_000L);
        assertThat(tokenId).isEqualTo(YES_TOKEN);
    }

    @Test
    void resolve_downPair_returnsNoToken() throws IOException {
        Response ok = jsonResponse(buildEventResponse(YES_TOKEN, NO_TOKEN));
        when(mockCall.execute()).thenReturn(ok);

        String tokenId = resolver.resolveTokenId("BTC-5M-DOWN/USDC", 1_700_000_000L);
        assertThat(tokenId).isEqualTo(NO_TOKEN);
    }

    @Test
    void resolve_15mPair_usesFifteenMinuteWindow() throws IOException {
        Response ok = jsonResponse(buildEventResponse(YES_TOKEN, NO_TOKEN));
        when(mockCall.execute()).thenReturn(ok);

        // nowSec = 1_700_000_321 → 15m window = 1_700_000_321 / 900 * 900 = 1_700_000_100
        resolver.resolveTokenId("ETH-15M-UP/USDC", 1_700_000_321L);

        org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient).newCall(cap.capture());
        String url = cap.getValue().url().toString();
        assertThat(url).contains("eth-updown-15m-1700000100");
    }

    @Test
    void resolve_5mPair_usesFiveMinuteWindow() throws IOException {
        Response ok = jsonResponse(buildEventResponse(YES_TOKEN, NO_TOKEN));
        when(mockCall.execute()).thenReturn(ok);

        // 1_700_000_321 / 300 * 300 = 1_700_000_100
        resolver.resolveTokenId("BTC-5M-UP/USDC", 1_700_000_321L);

        org.mockito.ArgumentCaptor<Request> cap = org.mockito.ArgumentCaptor.forClass(Request.class);
        verify(mockClient).newCall(cap.capture());
        String url = cap.getValue().url().toString();
        assertThat(url).contains("btc-updown-5m-1700000100");
    }

    @Test
    void resolve_cachesWithinWindow() throws IOException {
        Response ok = jsonResponse(buildEventResponse(YES_TOKEN, NO_TOKEN));
        when(mockCall.execute()).thenReturn(ok);

        // 5m window = floor(t/300)*300. Both timestamps fall in the same window
        // [1_700_000_100, 1_700_000_400) so the cache should serve the 2nd call.
        long t1 = 1_700_000_150L;
        long t2 = 1_700_000_350L;
        String first  = resolver.resolveTokenId("BTC-5M-UP/USDC", t1);
        String second = resolver.resolveTokenId("BTC-5M-UP/USDC", t2);
        assertThat(first).isEqualTo(YES_TOKEN);
        assertThat(second).isEqualTo(YES_TOKEN);

        verify(mockClient, times(1)).newCall(any(Request.class));
    }

    @Test
    void resolve_refreshesWhenWindowRolls() throws IOException {
        Response first = jsonResponse(buildEventResponse(YES_TOKEN, NO_TOKEN));
        String yesRolled = "11111111111111111111111111111111111111111111111111111111111111111111111";
        String noRolled  = "22222222222222222222222222222222222222222222222222222222222222222222222";
        Response second = jsonResponse(buildEventResponse(yesRolled, noRolled));
        when(mockCall.execute()).thenReturn(first, second);

        long t1 = 1_700_000_150L;   // window 1_700_000_100
        long t2 = 1_700_000_500L;   // window 1_700_000_300 — different window
        String r1 = resolver.resolveTokenId("BTC-5M-UP/USDC", t1);
        String r2 = resolver.resolveTokenId("BTC-5M-UP/USDC", t2);

        assertThat(r1).isEqualTo(YES_TOKEN);
        assertThat(r2).isEqualTo(yesRolled);
        verify(mockClient, times(2)).newCall(any(Request.class));
    }

    @Test
    void resolve_returnsNullOnHttpFailure() throws IOException {
        Response notFound = jsonResponse("not found", 404);
        when(mockCall.execute()).thenReturn(notFound);
        String tokenId = resolver.resolveTokenId("BTC-5M-UP/USDC", 1_700_000_000L);
        assertThat(tokenId).isNull();
    }

    @Test
    void resolve_returnsNullForUnknownPairFormat() throws IOException {
        // No HTTP call should happen for a pair we can't parse.
        String tokenId = resolver.resolveTokenId("RANDOM-PAIR", 1_700_000_000L);
        assertThat(tokenId).isNull();
        verify(mockClient, times(0)).newCall(any(Request.class));
    }

    /** Polymarket gamma-api response: events with a markets[].clobTokenIds string of [YES, NO]. */
    private static String buildEventResponse(String yesToken, String noToken) {
        return "{\"markets\":[{\"clobTokenIds\":\"[\\\"" + yesToken + "\\\",\\\"" + noToken + "\\\"]\"}]}";
    }

    private static Response jsonResponse(String body) {
        return jsonResponse(body, 200);
    }

    private static Response jsonResponse(String body, int code) {
        return new Response.Builder()
                .request(new Request.Builder().url("https://gamma-api.polymarket.com/events/slug/x").build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("ok")
                .body(ResponseBody.create(body, MediaType.get("application/json")))
                .build();
    }
}
