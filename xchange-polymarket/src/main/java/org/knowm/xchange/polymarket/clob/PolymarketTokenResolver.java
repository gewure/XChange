package org.knowm.xchange.polymarket.clob;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dynamic Polymarket tokenId resolver for the rolling outcome markets.
 *
 * Polymarket runs "updown" markets like {@code btc-updown-5m-<windowTs>} where
 * each window has a fresh pair of (YES, NO) tokenIds. Looking the IDs up at
 * runtime saves the operator from refreshing {@code POLYMARKET_TOKEN_IDS}
 * before every session.
 *
 * The resolver is cache-aware: a successful lookup for a given (asset, period,
 * window) tuple is reused until the window rolls. Misses (HTTP error, no
 * markets) are not cached so a transient failure doesn't pin a null.
 *
 * Mirrors {@code blackriver.lich.service.LeecherTask#fetchPolymarketTokenId}.
 */
public class PolymarketTokenResolver {

    private static final Logger log = LoggerFactory.getLogger(PolymarketTokenResolver.class);
    private static final String GAMMA_API = "https://gamma-api.polymarket.com/events/slug/";

    /** Pair format: ASSET-PERIOD-DIRECTION/COUNTER, e.g. BTC-5M-UP/USDC, ETH-15M-DOWN/USDC. */
    private static final Pattern PAIR_PATTERN =
            Pattern.compile("^([A-Z0-9]+)-(\\d+)M-(UP|DOWN)(?:/[A-Z0-9]+)?$", Pattern.CASE_INSENSITIVE);

    private final OkHttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public PolymarketTokenResolver() {
        this(new OkHttpClient());
    }

    public PolymarketTokenResolver(OkHttpClient client) {
        this.client = client;
    }

    /**
     * Returns the tokenId for the given pair at the given epoch-seconds, or
     * {@code null} if it cannot be resolved (unknown pair format, HTTP error,
     * no market found).
     */
    public String resolveTokenId(String pair, long nowSec) {
        Parsed parsed = parsePair(pair);
        if (parsed == null) return null;

        long periodSec = parsed.periodMinutes * 60L;
        long windowTs = (nowSec / periodSec) * periodSec;
        String cacheKey = parsed.asset + ":" + parsed.periodMinutes + ":" + windowTs + ":" + parsed.direction;
        String cached = cache.get(cacheKey);
        if (cached != null) return cached;

        String[] tokens = fetchYesNoTokens(parsed.asset, parsed.periodMinutes, windowTs);
        if (tokens == null || tokens.length == 0) return null;

        String yes = tokens[0];
        String no = tokens.length > 1 ? tokens[1] : tokens[0];
        cache.put(parsed.asset + ":" + parsed.periodMinutes + ":" + windowTs + ":UP", yes);
        cache.put(parsed.asset + ":" + parsed.periodMinutes + ":" + windowTs + ":DOWN", no);
        return "UP".equals(parsed.direction) ? yes : no;
    }

    private String[] fetchYesNoTokens(String asset, int periodMinutes, long windowTs) {
        String slug = asset + "-updown-" + periodMinutes + "m-" + windowTs;
        Request request = new Request.Builder().url(GAMMA_API + slug).build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                log.debug("[PolymarketTokenResolver] {} → HTTP {}", slug, response.code());
                return null;
            }
            String body = response.body().string();
            JsonNode root = mapper.readTree(body);
            JsonNode markets = root.path("markets");
            if (!markets.isArray() || markets.size() == 0) return null;
            JsonNode market = markets.get(0);
            JsonNode tokensNode = market.path("clobTokenIds");
            if (tokensNode.isMissingNode()) return null;
            // Polymarket returns clobTokenIds as a JSON-encoded string ("[...]") inside the JSON.
            JsonNode parsed = mapper.readTree(tokensNode.asText());
            if (!parsed.isArray() || parsed.size() == 0) return null;
            String[] out = new String[parsed.size()];
            for (int i = 0; i < parsed.size(); i++) out[i] = parsed.get(i).asText();
            return out;
        } catch (IOException e) {
            log.warn("[PolymarketTokenResolver] failed to fetch {}: {}", slug, e.getMessage());
            return null;
        }
    }

    private static Parsed parsePair(String pair) {
        if (pair == null) return null;
        Matcher m = PAIR_PATTERN.matcher(pair);
        if (!m.matches()) return null;
        Parsed p = new Parsed();
        p.asset = m.group(1).toLowerCase(Locale.ROOT);
        p.periodMinutes = Integer.parseInt(m.group(2));
        p.direction = m.group(3).toUpperCase(Locale.ROOT);
        return p;
    }

    private static final class Parsed {
        String asset;
        int periodMinutes;
        String direction;
    }
}
