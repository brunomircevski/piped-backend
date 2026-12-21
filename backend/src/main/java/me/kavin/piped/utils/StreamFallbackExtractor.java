package me.kavin.piped.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import me.kavin.piped.consts.Constants;
import me.kavin.piped.utils.obj.*;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;
import org.jetbrains.annotations.Nullable;
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException;
import org.schabi.newpipe.extractor.services.youtube.PoTokenResult;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import rocks.kavin.reqwest4j.ReqwestUtils;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static me.kavin.piped.consts.Constants.mapper;
import static me.kavin.piped.utils.URLUtils.*;

/**
 * Fallback stream & metadata extractor when NewPipeExtractor's single-client
 * VisionOS request hits YouTube bot checks (LOGIN_REQUIRED), StreamExtractException,
 * or upcoming premieres.
 *
 * <p>Strategy:
 * 1. Try alternative InnerTube player clients (ANDROID_VR, TVHTML5_SIMPLY,
 *    TVHTML5 Samsung, IOS_PRODUCER) with PO tokens (when BG_HELPER_URL is set)
 *    and cached signatureTimestamp to recover full playable video/audio/HLS streams.
 * 2. Fetch /youtubei/v1/next (which is not gated by player bot checks) in parallel
 *    for full watch metadata, chapters, and related videos.
 * 3. If all player clients still refuse streams (e.g. temporary IP flag or upcoming
 *    premiere) and STREAM_METADATA_FALLBACK is enabled, return a complete Streams
 *    object with full metadata and empty stream lists when the video exists.
 */
public class StreamFallbackExtractor {

    private static final String PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    private static final String NEXT_URL = "https://www.youtube.com/youtubei/v1/next?prettyPrint=false";
    private static final long STS_TTL_MS = TimeUnit.HOURS.toMillis(6);

    private static final Pattern JS_URL_PATTERN = Pattern.compile("\"jsUrl\":\"([^\"]+)\"");
    private static final Pattern STS_PATTERN = Pattern.compile("signatureTimestamp:(\\d+)");
    private static final Pattern NUMBER_SUFFIX_PATTERN = Pattern.compile("([\\d.,]+)\\s*([KMBkmb])?");

    private static final List<DateTimeFormatter> DATE_FORMATTERS = List.of(
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US),
            DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US),
            DateTimeFormatter.ISO_LOCAL_DATE
    );

    private static volatile int cachedSts = -1;
    private static volatile long cachedStsAt = 0;

    private record ClientProfile(
            String name,
            String clientName,
            String clientVersion,
            String clientIdHeader,
            String userAgent,
            @Nullable String deviceMake,
            @Nullable String deviceModel,
            @Nullable String osName,
            @Nullable String osVersion,
            @Nullable Integer androidSdkVersion,
            boolean needsSts
    ) {}

    private static final List<ClientProfile> FALLBACK_CLIENTS = List.of(
            new ClientProfile(
                    "ANDROID_VR", "ANDROID_VR", "1.65.10", "28",
                    "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                    "Oculus", "Quest 3", "Android", "12L", 32, false
            ),
            new ClientProfile(
                    "TV_SIMPLY", "TVHTML5_SIMPLY", "1.0", "75",
                    "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
                    null, null, null, null, null, true
            ),
            new ClientProfile(
                    "TV_SAMSUNG", "TVHTML5", "5.20260707", "7",
                    "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
                    "Samsung", "UKS9800", "Tizen", "2.4.0", null, true
            ),
            new ClientProfile(
                    "IOS_PRODUCER", "IOS_PRODUCER", "0.147.945", "92",
                    "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                    "Apple", "iPhone16,2", "iPhone", "18.3.2.22D82", null, false
            )
    );

    public static boolean shouldFallback(@Nullable Throwable t) {
        if (t == null) return false;
        if (t instanceof StreamInfo.StreamExtractException) return true;
        String msg = t.getMessage();
        if (msg == null) return false;
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("sign in to confirm")
                || lower.contains("login_required")
                || lower.contains("temporarily blocked")
                || lower.contains("could not get any stream")
                || lower.contains("premieres in")
                || lower.contains("live_stream_offline")
                || lower.contains("live event will begin")) {
            return true;
        }
        return t instanceof ContentNotAvailableException && lower.contains("not a bot");
    }

    public static @Nullable Streams extract(String videoId) {
        Future<JsonNode> nextFuture = Multithreading.supplyAsync(() -> fetchNext(videoId));

        String visitorData = null;
        String poToken = null;
        BgPoTokenProvider potProvider = BgPoTokenProvider.getInstance();
        if (potProvider != null) {
            try {
                PoTokenResult pot = potProvider.getPoTokenPooled();
                if (pot != null) {
                    visitorData = pot.visitorData;
                    poToken = pot.playerRequestPoToken;
                }
            } catch (Exception ignored) {
            }
        }

        int sts = getSignatureTimestamp();

        JsonNode streamPlayerResponse = null;
        JsonNode bestVideoDetails = null;
        JsonNode bestPlayability = null;
        JsonNode bestCaptions = null;

        for (ClientProfile profile : FALLBACK_CLIENTS) {
            JsonNode resp = fetchPlayer(videoId, profile, visitorData, poToken, sts);
            if (resp == null) continue;

            JsonNode vd = resp.path("videoDetails");
            if (bestVideoDetails == null && vd.isObject() && !vd.path("title").asText("").isEmpty()) {
                bestVideoDetails = vd;
            }
            if (bestCaptions == null && resp.has("captions")) {
                bestCaptions = resp.path("captions");
            }

            JsonNode ps = resp.path("playabilityStatus");
            if (bestPlayability == null && ps.isObject()) {
                bestPlayability = ps;
            }

            String status = ps.path("status").asText("");
            if ("OK".equals(status)) {
                JsonNode sd = resp.path("streamingData");
                if (hasUsableStreams(sd)) {
                    streamPlayerResponse = resp;
                    bestVideoDetails = vd.isObject() ? vd : bestVideoDetails;
                    if (resp.has("captions")) bestCaptions = resp.path("captions");
                    break;
                }
            } else if ("ERROR".equals(status)) {
                String reason = ps.path("reason").asText("").toLowerCase(Locale.ROOT);
                if (reason.contains("unavailable") || reason.contains("private") || reason.contains("removed")) {
                    return null;
                }
            }
        }

        JsonNode nextJson = null;
        try {
            nextJson = nextFuture.get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }

        boolean hasStreams = streamPlayerResponse != null;
        if (!hasStreams && !Constants.STREAM_METADATA_FALLBACK) {
            return null;
        }

        // Parse /next metadata
        NextMetadata nextMeta = parseNextMetadata(nextJson);

        String title = firstNonBlank(
                bestVideoDetails != null ? bestVideoDetails.path("title").asText(null) : null,
                nextMeta.title
        );
        String channelId = firstNonBlank(
                bestVideoDetails != null ? bestVideoDetails.path("channelId").asText(null) : null,
                nextMeta.channelId
        );
        String uploader = firstNonBlank(
                bestVideoDetails != null ? bestVideoDetails.path("author").asText(null) : null,
                nextMeta.uploader
        );

        // If neither player nor /next confirmed the video exists, do not fabricate a 200
        if (StringUtils.isBlank(title) || StringUtils.isBlank(uploader)) {
            return null;
        }

        String rawDescription = firstNonBlank(
                nextMeta.description,
                bestVideoDetails != null ? bestVideoDetails.path("shortDescription").asText(null) : null,
                ""
        );
        String htmlDescription = formatDescriptionHtml(rawDescription);

        long duration = bestVideoDetails != null ? parseLong(bestVideoDetails.path("lengthSeconds").asText(""), -1) : -1;
        long views = bestVideoDetails != null
                ? parseLong(bestVideoDetails.path("viewCount").asText(""), nextMeta.views)
                : nextMeta.views;
        boolean livestream = bestVideoDetails != null && bestVideoDetails.path("isLive").asBoolean(false);

        String rawThumb = extractLastThumbnailUrl(bestVideoDetails != null ? bestVideoDetails.path("thumbnail").path("thumbnails") : null);
        if (StringUtils.isBlank(rawThumb)) {
            rawThumb = "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg";
        }

        List<String> tags = new ObjectArrayList<>();
        if (bestVideoDetails != null && bestVideoDetails.path("keywords").isArray()) {
            for (JsonNode kw : bestVideoDetails.path("keywords")) {
                tags.add(kw.asText());
            }
        }

        List<PipedStream> videoStreams = new ObjectArrayList<>();
        List<PipedStream> audioStreams = new ObjectArrayList<>();
        String hlsUrl = null;
        String dashUrl = null;

        if (streamPlayerResponse != null) {
            JsonNode sd = streamPlayerResponse.path("streamingData");
            Map<String, String> streamParams = poToken != null ? Map.of("pot", poToken) : Map.of();

            if (!livestream) {
                parseFormatList(sd.path("adaptiveFormats"), true, streamParams, videoStreams, audioStreams);
                parseFormatList(sd.path("formats"), false, Map.of(), videoStreams, audioStreams);
            }

            String rawHls = sd.path("hlsManifestUrl").asText(null);
            if (!StringUtils.isBlank(rawHls)) {
                hlsUrl = rewriteVideoURL(rawHls, Map.of());
            }
            String rawDash = sd.path("dashManifestUrl").asText(null);
            if (!StringUtils.isBlank(rawDash)) {
                dashUrl = rewriteVideoURL(rawDash, Map.of());
            }
        }

        List<Subtitle> subtitles = parseSubtitles(bestCaptions);

        String uploaderUrl = ChannelHelpers.isValidId(channelId) ? "/channel/" + channelId : nextMeta.uploaderUrl;

        return new Streams(
                title,
                htmlDescription,
                nextMeta.uploadDateText,
                nextMeta.uploadedEpochMs,
                uploader,
                uploaderUrl,
                rewriteURL(nextMeta.uploaderAvatar),
                rewriteURL(rawThumb),
                duration,
                views,
                nextMeta.likes,
                -1,
                nextMeta.subscriberCount,
                nextMeta.uploaderVerified,
                audioStreams,
                videoStreams,
                nextMeta.relatedStreams,
                subtitles,
                livestream,
                hlsUrl,
                dashUrl,
                null,
                "",
                "YouTube licence",
                "public",
                tags,
                List.of(),
                nextMeta.chapters,
                List.of()
        );
    }

    /**
     * Lightweight videoDetails lookup via TV_SIMPLY (which returns lengthSeconds and
     * viewCount even when anonymous /player stream access is bot-gated).
     */
    public static @Nullable JsonNode fetchVideoDetailsLightweight(String videoId) {
        ClientProfile tvSimply = FALLBACK_CLIENTS.get(1);
        JsonNode resp = fetchPlayer(videoId, tvSimply, null, null, -1);
        if (resp == null) return null;
        JsonNode vd = resp.path("videoDetails");
        return vd.isObject() && !vd.path("title").asText("").isEmpty() ? vd : null;
    }

    private static boolean hasUsableStreams(JsonNode sd) {
        if (!sd.isObject()) return false;
        if (!sd.path("hlsManifestUrl").asText("").isEmpty()) return true;
        for (String key : List.of("adaptiveFormats", "formats")) {
            JsonNode arr = sd.path(key);
            if (arr.isArray()) {
                for (JsonNode fmt : arr) {
                    if (!fmt.path("url").asText("").isEmpty()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void parseFormatList(
            JsonNode arr,
            boolean adaptive,
            Map<String, String> extraParams,
            List<PipedStream> videoStreams,
            List<PipedStream> audioStreams
    ) {
        if (!arr.isArray()) return;

        for (JsonNode fmt : arr) {
            String url = fmt.path("url").asText(null);
            if (StringUtils.isBlank(url)) continue;

            int itag = fmt.path("itag").asInt(-1);
            String fullMime = fmt.path("mimeType").asText("");
            if (fullMime.isEmpty()) continue;

            String baseMime = StringUtils.substringBefore(fullMime, ";").trim();
            String codec = "";
            int q1 = fullMime.indexOf("codecs=\"");
            if (q1 >= 0) {
                int q2 = fullMime.indexOf('"', q1 + 8);
                if (q2 > q1 + 8) codec = fullMime.substring(q1 + 8, q2);
            }

            int bitrate = fmt.path("bitrate").asInt(0);
            int avgBitrate = fmt.path("averageBitrate").asInt(bitrate);
            long contentLength = parseLong(fmt.path("contentLength").asText(""), -1);
            int initStart = parseInt(fmt.path("initRange").path("start").asText(""), -1);
            int initEnd = parseInt(fmt.path("initRange").path("end").asText(""), -1);
            int indexStart = parseInt(fmt.path("indexRange").path("start").asText(""), -1);
            int indexEnd = parseInt(fmt.path("indexRange").path("end").asText(""), -1);

            if (baseMime.startsWith("video/")) {
                String formatName = baseMime.contains("webm") ? "WEBM" : "MPEG_4";
                int width = fmt.path("width").asInt(0);
                int height = fmt.path("height").asInt(0);
                int fps = fmt.path("fps").asInt(0);
                String quality = fmt.path("qualityLabel").asText(height > 0 ? height + "p" : "");
                videoStreams.add(new PipedStream(
                        itag,
                        rewriteVideoURL(url, extraParams),
                        formatName,
                        quality,
                        baseMime,
                        adaptive,
                        bitrate,
                        initStart,
                        initEnd,
                        indexStart,
                        indexEnd,
                        codec,
                        width,
                        height,
                        fps,
                        contentLength
                ));
            } else if (baseMime.startsWith("audio/")) {
                String formatName = baseMime.contains("webm") ? "WEBMA_OPUS" : "M4A";
                int kbps = Math.max(1, Math.round(avgBitrate / 1000f));
                JsonNode audioTrack = fmt.path("audioTrack");
                String trackId = audioTrack.path("id").asText(null);
                String trackName = audioTrack.path("displayName").asText(null);
                String trackType = null;
                String trackLocale = null;
                if (audioTrack.isObject()) {
                    if (audioTrack.path("audioIsDefault").asBoolean(false)) {
                        trackType = "ORIGINAL";
                    } else if (trackId != null && trackId.contains(".4")) {
                        trackType = "ORIGINAL";
                    } else if (trackId != null && trackId.contains(".3")) {
                        trackType = "DUBBED";
                    } else if (trackName != null && trackName.toLowerCase(Locale.ROOT).contains("original")) {
                        trackType = "ORIGINAL";
                    } else if (trackName != null && trackName.toLowerCase(Locale.ROOT).contains("descriptive")) {
                        trackType = "DESCRIPTIVE";
                    } else if (trackId != null) {
                        trackType = "DUBBED";
                    }
                    if (trackId != null && trackId.contains(".")) {
                        trackLocale = StringUtils.substringBefore(trackId, ".");
                    }
                }

                audioStreams.add(new PipedStream(
                        itag,
                        rewriteVideoURL(url, extraParams),
                        formatName,
                        kbps + " kbps",
                        baseMime,
                        false,
                        bitrate,
                        initStart,
                        initEnd,
                        indexStart,
                        indexEnd,
                        contentLength,
                        codec,
                        trackId,
                        trackName,
                        trackType,
                        trackLocale
                ));
            }
        }
    }

    private static List<Subtitle> parseSubtitles(@Nullable JsonNode captions) {
        List<Subtitle> list = new ObjectArrayList<>();
        if (captions == null) return list;
        JsonNode tracks = captions.path("playerCaptionsTracklistRenderer").path("captionTracks");
        if (!tracks.isArray()) return list;
        for (JsonNode track : tracks) {
            String baseUrl = track.path("baseUrl").asText(null);
            if (StringUtils.isBlank(baseUrl)) continue;
            String ttmlUrl = baseUrl.contains("fmt=") ? baseUrl : baseUrl + "&fmt=ttml";
            String name = extractText(track.path("name"));
            String code = track.path("languageCode").asText("");
            boolean autoGen = "asr".equals(track.path("kind").asText(""));
            list.add(new Subtitle(rewriteURL(ttmlUrl), "application/ttml+xml", name, code, autoGen));
        }
        return list;
    }

    private static @Nullable JsonNode fetchPlayer(
            String videoId,
            ClientProfile profile,
            @Nullable String visitorData,
            @Nullable String poToken,
            int sts
    ) {
        try {
            ObjectNode root = mapper.createObjectNode();
            ObjectNode context = root.putObject("context");
            ObjectNode client = context.putObject("client");
            client.put("clientName", profile.clientName());
            client.put("clientVersion", profile.clientVersion());
            client.put("hl", "en");
            client.put("gl", "US");
            if (profile.deviceMake() != null) client.put("deviceMake", profile.deviceMake());
            if (profile.deviceModel() != null) client.put("deviceModel", profile.deviceModel());
            if (profile.osName() != null) client.put("osName", profile.osName());
            if (profile.osVersion() != null) client.put("osVersion", profile.osVersion());
            if (profile.androidSdkVersion() != null) client.put("androidSdkVersion", profile.androidSdkVersion());
            if (!StringUtils.isBlank(visitorData)) client.put("visitorData", visitorData);

            root.put("videoId", videoId);
            root.put("contentCheckOk", true);
            root.put("racyCheckOk", true);

            if (profile.needsSts() && sts > 0) {
                root.putObject("playbackContext")
                        .putObject("contentPlaybackContext")
                        .put("signatureTimestamp", sts);
            }
            if (!StringUtils.isBlank(poToken)) {
                root.putObject("serviceIntegrityDimensions").put("poToken", poToken);
            }

            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Type", "application/json");
            headers.put("User-Agent", profile.userAgent());
            headers.put("X-YouTube-Client-Name", profile.clientIdHeader());
            headers.put("X-YouTube-Client-Version", profile.clientVersion());
            if (!StringUtils.isBlank(visitorData)) {
                headers.put("X-Goog-Visitor-Id", visitorData);
            }

            var resp = ReqwestUtils.fetch(PLAYER_URL, "POST", mapper.writeValueAsBytes(root), headers)
                    .get(10, TimeUnit.SECONDS);
            if (resp.status() == 200) {
                return mapper.readTree(resp.body());
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static @Nullable JsonNode fetchNext(String videoId) {
        try {
            ObjectNode root = mapper.createObjectNode();
            ObjectNode client = root.putObject("context").putObject("client");
            client.put("clientName", "WEB");
            client.put("clientVersion", "2.20261201.01.00");
            client.put("hl", "en");
            client.put("gl", "US");
            root.put("videoId", videoId);

            Map<String, String> headers = Map.of(
                    "Content-Type", "application/json",
                    "User-Agent", Constants.USER_AGENT,
                    "X-YouTube-Client-Name", "1",
                    "X-YouTube-Client-Version", "2.20261201.01.00"
            );

            var resp = ReqwestUtils.fetch(NEXT_URL, "POST", mapper.writeValueAsBytes(root), headers)
                    .get(10, TimeUnit.SECONDS);
            if (resp.status() == 200) {
                return mapper.readTree(resp.body());
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static int getSignatureTimestamp() {
        long now = System.currentTimeMillis();
        if (cachedSts > 0 && now - cachedStsAt < STS_TTL_MS) {
            return cachedSts;
        }
        try {
            String html = RequestUtils.sendGet("https://www.youtube.com/").get(10, TimeUnit.SECONDS);
            Matcher jsMatcher = JS_URL_PATTERN.matcher(html);
            if (jsMatcher.find()) {
                String jsUrl = "https://www.youtube.com" + jsMatcher.group(1);
                String js = RequestUtils.sendGet(jsUrl).get(15, TimeUnit.SECONDS);
                Matcher stsMatcher = STS_PATTERN.matcher(js);
                if (stsMatcher.find()) {
                    cachedSts = Integer.parseInt(stsMatcher.group(1));
                    cachedStsAt = now;
                    return cachedSts;
                }
            }
        } catch (Exception ignored) {
        }
        return cachedSts;
    }

    private static class NextMetadata {
        String title;
        String description;
        String uploadDateText;
        long uploadedEpochMs = -1;
        String uploader;
        String channelId;
        String uploaderUrl;
        String uploaderAvatar;
        long subscriberCount = -1;
        boolean uploaderVerified;
        long views = -1;
        long likes = -1;
        List<ChapterSegment> chapters = new ObjectArrayList<>();
        List<ContentItem> relatedStreams = new ObjectArrayList<>();
    }

    private static NextMetadata parseNextMetadata(@Nullable JsonNode nextJson) {
        NextMetadata meta = new NextMetadata();
        if (nextJson == null) return meta;

        JsonNode twoCol = nextJson.path("contents").path("twoColumnWatchNextResults");
        JsonNode primaryContents = twoCol.path("results").path("results").path("contents");

        if (primaryContents.isArray()) {
            for (JsonNode block : primaryContents) {
                if (block.has("videoPrimaryInfoRenderer")) {
                    JsonNode vpi = block.path("videoPrimaryInfoRenderer");
                    meta.title = extractText(vpi.path("title"));
                    meta.uploadDateText = extractText(vpi.path("dateText"));
                    meta.uploadedEpochMs = parseUploadDate(meta.uploadDateText);

                    String viewsStr = extractText(vpi.path("viewCount").path("videoViewCountRenderer").path("viewCount"));
                    meta.views = parseExactCount(viewsStr);

                    meta.likes = extractLikes(vpi.path("videoActions").path("menuRenderer").path("topLevelButtons"));
                } else if (block.has("videoSecondaryInfoRenderer")) {
                    JsonNode vsi = block.path("videoSecondaryInfoRenderer");
                    JsonNode owner = vsi.path("owner").path("videoOwnerRenderer");
                    meta.uploader = extractText(owner.path("title"));
                    meta.channelId = owner.path("navigationEndpoint").path("browseEndpoint").path("browseId").asText(null);
                    if (ChannelHelpers.isValidId(meta.channelId)) {
                        meta.uploaderUrl = "/channel/" + meta.channelId;
                    }
                    meta.uploaderAvatar = extractLastThumbnailUrl(owner.path("thumbnail").path("thumbnails"));
                    meta.subscriberCount = parseCompactNumber(extractText(owner.path("subscriberCountText")));
                    meta.uploaderVerified = hasVerifiedBadge(owner.path("badges"));

                    String attrDesc = vsi.path("attributedDescription").path("content").asText(null);
                    if (!StringUtils.isBlank(attrDesc)) {
                        meta.description = attrDesc;
                    } else {
                        meta.description = extractText(vsi.path("description"));
                    }
                }
            }
        }

        // Chapters from engagementPanels
        JsonNode panels = nextJson.path("engagementPanels");
        if (panels.isArray()) {
            for (JsonNode panel : panels) {
                JsonNode markers = panel.path("engagementPanelSectionListRenderer")
                        .path("content")
                        .path("macroMarkersListRenderer")
                        .path("contents");
                if (markers.isArray() && !markers.isEmpty()) {
                    for (JsonNode marker : markers) {
                        JsonNode item = marker.path("macroMarkersListItemRenderer");
                        if (!item.isObject()) continue;
                        String chTitle = extractText(item.path("title"));
                        String timeStr = extractText(item.path("timeDescription"));
                        int startSec = (int) parseDurationSeconds(timeStr);
                        String img = extractLastThumbnailUrl(item.path("thumbnail").path("thumbnails"));
                        if (!StringUtils.isBlank(chTitle) && startSec >= 0) {
                            meta.chapters.add(new ChapterSegment(chTitle, rewriteURL(img), startSec));
                        }
                    }
                    if (!meta.chapters.isEmpty()) break;
                }
            }
        }

        // Related streams
        JsonNode secondaryResults = twoCol.path("secondaryResults").path("secondaryResults").path("results");
        if (secondaryResults.isArray()) {
            for (JsonNode item : secondaryResults) {
                if (item.has("lockupViewModel")) {
                    StreamItem si = parseLockupRelated(item.path("lockupViewModel"));
                    if (si != null) meta.relatedStreams.add(si);
                } else if (item.has("compactVideoRenderer")) {
                    StreamItem si = parseCompactRelated(item.path("compactVideoRenderer"));
                    if (si != null) meta.relatedStreams.add(si);
                }
            }
        }

        return meta;
    }

    private static @Nullable StreamItem parseLockupRelated(JsonNode lockup) {
        String contentType = lockup.path("contentType").asText("");
        if (!contentType.isEmpty() && !contentType.contains("VIDEO")) return null;

        String vid = lockup.path("contentId").asText(null);
        if (StringUtils.isBlank(vid) || vid.length() != 11) return null;

        JsonNode metadata = lockup.path("metadata").path("lockupMetadataViewModel");
        String title = metadata.path("title").path("content").asText(null);
        if (StringUtils.isBlank(title)) return null;

        String uploaderName = "";
        String uploadedDate = null;
        long views = -1;

        JsonNode rows = metadata.path("metadata").path("contentMetadataViewModel").path("metadataRows");
        if (rows.isArray()) {
            for (int i = 0; i < rows.size(); i++) {
                JsonNode parts = rows.get(i).path("metadataParts");
                if (!parts.isArray()) continue;
                for (JsonNode part : parts) {
                    String text = part.path("text").path("content").asText("");
                    if (text.isEmpty()) continue;
                    if (i == 0 && uploaderName.isEmpty()) {
                        uploaderName = text;
                    } else if (text.toLowerCase(Locale.ROOT).contains("view")) {
                        views = parseCompactNumber(text);
                    } else if (text.toLowerCase(Locale.ROOT).contains("ago") || text.toLowerCase(Locale.ROOT).contains("streamed")) {
                        uploadedDate = text;
                    }
                }
            }
        }

        String avatar = null;
        String channelUrl = null;
        JsonNode image = metadata.path("image").path("decoratedAvatarViewModel");
        if (image.isObject()) {
            avatar = extractLastSourceUrl(image.path("avatar").path("avatarViewModel").path("image").path("sources"));
            String chId = image.path("rendererContext").path("commandContext").path("onTap")
                    .path("innertubeCommand").path("browseEndpoint").path("browseId").asText(null);
            if (ChannelHelpers.isValidId(chId)) {
                channelUrl = "/channel/" + chId;
            }
        }

        String thumb = null;
        long duration = -1;
        JsonNode thumbModel = lockup.path("contentImage").path("thumbnailViewModel");
        if (thumbModel.isObject()) {
            thumb = extractLastSourceUrl(thumbModel.path("image").path("sources"));
            JsonNode overlays = thumbModel.path("overlays");
            if (overlays.isArray()) {
                for (JsonNode ov : overlays) {
                    JsonNode badges = ov.path("thumbnailOverlayBadgeViewModel").path("thumbnailBadges");
                    if (badges.isArray()) {
                        for (JsonNode b : badges) {
                            String durText = b.path("thumbnailBadgeViewModel").path("text").asText("");
                            long parsed = parseDurationSeconds(durText);
                            if (parsed >= 0) {
                                duration = parsed;
                                break;
                            }
                        }
                    }
                }
            }
        }
        if (StringUtils.isBlank(thumb)) {
            thumb = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
        }

        return new StreamItem(
                "/watch?v=" + vid,
                title,
                rewriteURL(thumb),
                uploaderName,
                channelUrl,
                rewriteURL(avatar),
                uploadedDate,
                null,
                duration,
                views,
                -1,
                false,
                false
        );
    }

    private static @Nullable StreamItem parseCompactRelated(JsonNode cvr) {
        String vid = cvr.path("videoId").asText(null);
        String title = extractText(cvr.path("title"));
        if (StringUtils.isBlank(vid) || StringUtils.isBlank(title)) return null;

        String thumb = extractLastThumbnailUrl(cvr.path("thumbnail").path("thumbnails"));
        String uploader = extractText(cvr.path("longBylineText"));
        String chId = cvr.path("longBylineText").path("runs").path(0)
                .path("navigationEndpoint").path("browseEndpoint").path("browseId").asText(null);
        String uploaderUrl = ChannelHelpers.isValidId(chId) ? "/channel/" + chId : null;
        String avatar = extractLastThumbnailUrl(cvr.path("channelThumbnail").path("thumbnails"));
        String uploadedDate = extractText(cvr.path("publishedTimeText"));
        long duration = parseDurationSeconds(extractText(cvr.path("lengthText")));
        long views = parseCompactNumber(extractText(cvr.path("viewCountText")));
        boolean verified = hasVerifiedBadge(cvr.path("ownerBadges"));

        return new StreamItem(
                "/watch?v=" + vid,
                title,
                rewriteURL(thumb),
                uploader,
                uploaderUrl,
                rewriteURL(avatar),
                uploadedDate,
                null,
                duration,
                views,
                -1,
                verified,
                false
        );
    }

    private static long extractLikes(JsonNode buttons) {
        if (!buttons.isArray()) return -1;
        for (JsonNode btn : buttons) {
            JsonNode likeVm = btn.path("segmentedLikeDislikeButtonViewModel")
                    .path("likeButtonViewModel")
                    .path("likeButtonViewModel")
                    .path("toggleButtonViewModel")
                    .path("toggleButtonViewModel")
                    .path("defaultButtonViewModel")
                    .path("buttonViewModel");
            if (likeVm.isObject()) {
                String a11y = likeVm.path("accessibilityText").asText("");
                long exact = parseExactCount(a11y);
                if (exact >= 0) return exact;
                long compact = parseCompactNumber(likeVm.path("title").asText(""));
                if (compact >= 0) return compact;
            }
        }
        return -1;
    }

    private static boolean hasVerifiedBadge(JsonNode badges) {
        if (!badges.isArray()) return false;
        for (JsonNode badge : badges) {
            String style = badge.path("metadataBadgeRenderer").path("style").asText("");
            if (style.contains("VERIFIED")) return true;
        }
        return false;
    }

    private static String extractText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return "";
        if (node.isTextual()) return node.asText();
        if (node.has("simpleText")) return node.path("simpleText").asText("");
        if (node.has("content")) return node.path("content").asText("");
        JsonNode runs = node.path("runs");
        if (runs.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode r : runs) {
                sb.append(r.path("text").asText(""));
            }
            return sb.toString();
        }
        return "";
    }

    private static @Nullable String extractLastThumbnailUrl(@Nullable JsonNode thumbnails) {
        if (thumbnails == null || !thumbnails.isArray() || thumbnails.isEmpty()) return null;
        String url = thumbnails.get(thumbnails.size() - 1).path("url").asText(null);
        if (url != null && url.startsWith("//")) return "https:" + url;
        return url;
    }

    private static @Nullable String extractLastSourceUrl(@Nullable JsonNode sources) {
        if (sources == null || !sources.isArray() || sources.isEmpty()) return null;
        String url = sources.get(sources.size() - 1).path("url").asText(null);
        if (url != null && url.startsWith("//")) return "https:" + url;
        return url;
    }

    private static String formatDescriptionHtml(String text) {
        if (StringUtils.isEmpty(text)) return "";
        return StringEscapeUtils.escapeHtml4(text).replace("\n", "<br>");
    }

    private static long parseUploadDate(@Nullable String text) {
        if (StringUtils.isBlank(text)) return -1;
        String cleaned = text.replaceFirst("(?i)^(Premiered|Streamed live on|Started streaming on)\\s+", "").trim();
        for (DateTimeFormatter fmt : DATE_FORMATTERS) {
            try {
                LocalDate date = LocalDate.parse(cleaned, fmt);
                return date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
            } catch (DateTimeParseException ignored) {
            }
        }
        return -1;
    }

    private static long parseExactCount(@Nullable String text) {
        if (StringUtils.isBlank(text)) return -1;
        String digits = text.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return -1;
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long parseCompactNumber(@Nullable String text) {
        if (StringUtils.isBlank(text)) return -1;
        Matcher m = NUMBER_SUFFIX_PATTERN.matcher(text);
        if (!m.find()) return -1;
        try {
            double val = Double.parseDouble(m.group(1).replace(",", ""));
            String suffix = m.group(2);
            if (suffix != null) {
                switch (suffix.toUpperCase(Locale.ROOT)) {
                    case "K" -> val *= 1_000;
                    case "M" -> val *= 1_000_000;
                    case "B" -> val *= 1_000_000_000;
                }
            }
            return Math.round(val);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long parseDurationSeconds(@Nullable String text) {
        if (StringUtils.isBlank(text) || !text.contains(":")) return -1;
        String[] parts = text.trim().split(":");
        if (parts.length < 2 || parts.length > 3) return -1;
        try {
            long total = 0;
            for (String p : parts) {
                total = total * 60 + Long.parseLong(p.trim());
            }
            return total;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long parseLong(@Nullable String s, long def) {
        if (StringUtils.isBlank(s)) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int parseInt(@Nullable String s, int def) {
        if (StringUtils.isBlank(s)) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static @Nullable String firstNonBlank(String... values) {
        for (String v : values) {
            if (!StringUtils.isBlank(v)) return v;
        }
        return null;
    }
}
