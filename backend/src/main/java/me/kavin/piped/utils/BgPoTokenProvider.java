package me.kavin.piped.utils;

import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.Nullable;
import org.schabi.newpipe.extractor.services.youtube.PoTokenProvider;
import org.schabi.newpipe.extractor.services.youtube.PoTokenResult;
import rocks.kavin.reqwest4j.ReqwestUtils;

import java.util.Map;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static me.kavin.piped.consts.Constants.mapper;

public class BgPoTokenProvider implements PoTokenProvider {

    private static final long TOKEN_TTL_MS = TimeUnit.HOURS.toMillis(4);
    private static volatile BgPoTokenProvider INSTANCE;

    private record CachedPoToken(PoTokenResult result, long createdAtMs) {
        boolean isExpired() {
            return System.currentTimeMillis() - createdAtMs >= TOKEN_TTL_MS;
        }
    }

    private final String bgHelperUrl;
    private volatile Boolean useBgutilApi = null;

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
    private final Queue<CachedPoToken> validPoTokens = new ConcurrentLinkedQueue<>();

    public BgPoTokenProvider(String bgHelperUrl) {
        this.bgHelperUrl = bgHelperUrl.endsWith("/")
                ? bgHelperUrl.substring(0, bgHelperUrl.length() - 1)
                : bgHelperUrl;
        INSTANCE = this;
    }

    public static @Nullable BgPoTokenProvider getInstance() {
        return INSTANCE;
    }

    public String getWebVisitorData() throws Exception {
        var html = RequestUtils.sendGet("https://www.youtube.com").get(10, TimeUnit.SECONDS);
        var matcher = Pattern.compile("visitorData\":\"([\\w%-]+)\"").matcher(html);

        if (matcher.find()) {
            return matcher.group(1);
        }

        throw new RuntimeException("Failed to get visitor data");
    }

    public @Nullable String fetchPoToken(String contentBinding) {
        Boolean bgutil = this.useBgutilApi;
        if (bgutil == null || bgutil) {
            String token = requestBgutilPot(contentBinding);
            if (token != null) {
                this.useBgutilApi = true;
                return token;
            }
            if (Boolean.TRUE.equals(bgutil)) {
                return null;
            }
        }

        String token = requestLegacyBgHelper(contentBinding);
        if (token != null) {
            this.useBgutilApi = false;
            return token;
        }
        return null;
    }

    private @Nullable String requestBgutilPot(String contentBinding) {
        try {
            byte[] body = mapper.writeValueAsBytes(mapper.createObjectNode()
                    .put("content_binding", contentBinding));
            var resp = ReqwestUtils.fetch(bgHelperUrl + "/get_pot", "POST", body, Map.of(
                    "Content-Type", "application/json"
            )).get(15, TimeUnit.SECONDS);
            if (resp.status() == 200) {
                JsonNode node = mapper.readTree(resp.body()).get("poToken");
                if (node != null && !node.asText().isEmpty()) {
                    return node.asText();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private @Nullable String requestLegacyBgHelper(String visitorData) {
        try {
            byte[] body = mapper.writeValueAsBytes(mapper.createObjectNode()
                    .put("visitorData", visitorData));
            var resp = ReqwestUtils.fetch(bgHelperUrl + "/generate", "POST", body, Map.of(
                    "Content-Type", "application/json"
            )).get(15, TimeUnit.SECONDS);
            if (resp.status() == 200) {
                JsonNode node = mapper.readTree(resp.body()).get("poToken");
                if (node != null && !node.asText().isEmpty()) {
                    return node.asText();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public @Nullable PoTokenResult getPoTokenPooled() throws Exception {
        CachedPoToken cached;
        while ((cached = validPoTokens.poll()) != null) {
            if (!cached.isExpired()) {
                break;
            }
        }

        if (cached == null) {
            PoTokenResult created = createWebClientPoToken();
            if (created == null) {
                return null;
            }
            cached = new CachedPoToken(created, System.currentTimeMillis());
        }

        int delay = 10_000 + ThreadLocalRandom.current().nextInt(5000);
        CachedPoToken finalCached = cached;
        scheduler.schedule(() -> {
            if (!finalCached.isExpired()) {
                validPoTokens.offer(finalCached);
            }
        }, delay, TimeUnit.MILLISECONDS);

        return cached.result();
    }

    private PoTokenResult createWebClientPoToken() throws Exception {
        String visitorData = getWebVisitorData();
        String poToken = fetchPoToken(visitorData);
        if (poToken != null) {
            return new PoTokenResult(visitorData, poToken, poToken);
        }
        return null;
    }

    @Override
    public @Nullable PoTokenResult getWebClientPoToken(String videoId) {
        try {
            return getPoTokenPooled();
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }
}
