package me.kavin.piped.server.handlers;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import me.kavin.piped.utils.ExceptionHandler;
import me.kavin.piped.utils.Multithreading;
import me.kavin.piped.utils.obj.ContentItem;
import me.kavin.piped.utils.resp.InvalidRequestResponse;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.kiosk.KioskExtractor;
import org.schabi.newpipe.extractor.kiosk.KioskInfo;
import org.schabi.newpipe.extractor.kiosk.KioskList;
import org.schabi.newpipe.extractor.localization.ContentCountry;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static me.kavin.piped.consts.Constants.YOUTUBE_SERVICE;
import static me.kavin.piped.consts.Constants.mapper;
import static me.kavin.piped.utils.CollectionUtils.collectRelatedItems;

public class TrendingHandlers {

    // YouTube retired the classic "Trending" tab in July 2025, leaving "live" as
    // NewPipeExtractor's default kiosk. Querying the active regional trending kiosks
    // in parallel and interleaving them produces a real Trending feed again.
    private static final List<String> TRENDING_KIOSKS = List.of(
            "trending_gaming",
            "trending_music",
            "trending_movies_and_shows",
            "trending_podcasts_episodes",
            "live"
    );

    public static byte[] trendingResponse(String region)
            throws ExtractionException, IOException {

        if (region == null)
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("region is a required parameter"));

        ContentCountry country = new ContentCountry(region);
        List<Future<List<ContentItem>>> futures = new ObjectArrayList<>();

        for (String kioskId : TRENDING_KIOSKS) {
            futures.add(Multithreading.supplyAsync(() -> {
                try {
                    KioskList kioskList = YOUTUBE_SERVICE.getKioskList();
                    kioskList.forceContentCountry(country);
                    if (!kioskList.getAvailableKiosks().contains(kioskId)) {
                        return List.<ContentItem>of();
                    }
                    KioskExtractor<?> extractor = kioskList.getExtractorById(kioskId, null);
                    extractor.fetchPage();
                    KioskInfo info = KioskInfo.getInfo(extractor);
                    return collectRelatedItems(info.getRelatedItems());
                } catch (Exception ignored) {
                    return List.<ContentItem>of();
                }
            }));
        }

        List<List<ContentItem>> buckets = new ObjectArrayList<>();
        for (var f : futures) {
            try {
                List<ContentItem> items = f.get(15, TimeUnit.SECONDS);
                if (items != null && !items.isEmpty()) {
                    buckets.add(items);
                }
            } catch (Exception ignored) {
            }
        }

        // Interleave items round-robin across kiosks and deduplicate by URL
        List<ContentItem> merged = new ObjectArrayList<>();
        Set<String> seen = new HashSet<>();
        int maxLen = buckets.stream().mapToInt(List::size).max().orElse(0);
        for (int i = 0; i < maxLen && merged.size() < 60; i++) {
            for (List<ContentItem> bucket : buckets) {
                if (i < bucket.size()) {
                    ContentItem item = bucket.get(i);
                    if (item.url != null && seen.add(item.url)) {
                        merged.add(item);
                        if (merged.size() >= 60) break;
                    }
                }
            }
        }

        if (merged.isEmpty()) {
            KioskList kioskList = YOUTUBE_SERVICE.getKioskList();
            kioskList.forceContentCountry(country);
            KioskExtractor<?> extractor = kioskList.getDefaultKioskExtractor();
            extractor.fetchPage();
            KioskInfo info = KioskInfo.getInfo(extractor);
            merged = collectRelatedItems(info.getRelatedItems());
        }

        return mapper.writeValueAsBytes(merged);
    }
}
