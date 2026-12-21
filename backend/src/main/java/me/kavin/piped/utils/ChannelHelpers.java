package me.kavin.piped.utils;

import com.rometools.modules.mediarss.MediaEntryModuleImpl;
import com.rometools.modules.mediarss.types.MediaContent;
import com.rometools.modules.mediarss.types.Metadata;
import com.rometools.modules.mediarss.types.PlayerReference;
import com.rometools.modules.mediarss.types.Thumbnail;
import com.rometools.rome.feed.synd.*;
import me.kavin.piped.consts.Constants;
import me.kavin.piped.utils.obj.MatrixHelper;
import me.kavin.piped.utils.obj.db.Channel;
import me.kavin.piped.utils.obj.db.Video;
import me.kavin.piped.utils.obj.federation.FederatedChannelInfo;
import me.kavin.piped.utils.obj.federation.FederatedVideoInfo;
import okhttp3.Request;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.DurationFormatUtils;
import org.apache.commons.text.StringEscapeUtils;
import org.hibernate.StatelessSession;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.schabi.newpipe.extractor.channel.ChannelInfo;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.exceptions.ParsingException;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static me.kavin.piped.consts.Constants.YOUTUBE_SERVICE;
import static me.kavin.piped.utils.CollectionUtils.collectPreloadedTabs;
import static me.kavin.piped.utils.URLUtils.rewriteURL;

public class ChannelHelpers {

    public static boolean isValidId(String id) {
        return !StringUtils.isBlank(id) && id.matches("UC[a-zA-Z\\d_-]{22}");
    }

    public static void updateChannel(StatelessSession s, Channel channel, String name, String avatarUrl, boolean uploaderVerified) {

        boolean changed = false;

        if (name != null && !name.equals(channel.getUploader())) {
            channel.setUploader(name);
            changed = true;
        }

        if (avatarUrl != null && !avatarUrl.equals(channel.getUploaderAvatar())) {

            URL url;
            try {
                url = new URL(avatarUrl);
                final var host = url.getHost();
                if (!host.endsWith(".ggpht.com") && !host.endsWith(".googleusercontent.com"))
                    return;
            } catch (MalformedURLException e) {
                throw new RuntimeException(e);
            }

            try (var resp = Constants.h2client.newCall(new Request.Builder().url(url).head().build()).execute()) {

                if (resp.isSuccessful())
                    channel.setUploaderAvatar(avatarUrl);

                changed = true;
            } catch (IOException e) {
                return;
            }
        }

        if (uploaderVerified != channel.isVerified()) {
            channel.setVerified(uploaderVerified);
            changed = true;
        }

        if (changed) {
            var tr = s.beginTransaction();
            s.update(channel);
            tr.commit();
        }
    }

    public static void updateChannelVideos(ChannelInfo info, ChannelTabInfo tabInfo) {

        var channel = DatabaseHelper.getChannelFromId(info.getId());

        try (StatelessSession s = DatabaseSessionFactory.createStatelessSession()) {

            if (channel != null) {

                updateChannel(s, channel, StringUtils.abbreviate(info.getName(), 100), info.getAvatars().isEmpty() ? null : info.getAvatars().getLast().getUrl(), info.isVerified());

                Set<String> ids = tabInfo.getRelatedItems()
                        .stream()
                        .filter(StreamInfoItem.class::isInstance)
                        .map(StreamInfoItem.class::cast)
                        .filter(item -> {
                            long time = item.getUploadDate() != null
                                    ? item.getUploadDate().offsetDateTime().toInstant().toEpochMilli()
                                    : System.currentTimeMillis();
                            return System.currentTimeMillis() - time < TimeUnit.DAYS.toMillis(Constants.FEED_RETENTION);
                        })
                        .map(item -> {
                            try {
                                return YOUTUBE_SERVICE.getStreamLHFactory().getId(item.getUrl());
                            } catch (ParsingException e) {
                                throw new RuntimeException(e);
                            }
                        })
                        .collect(Collectors.toUnmodifiableSet());

                List<Video> videos = DatabaseHelper.getVideosFromIds(s, ids);

                tabInfo.getRelatedItems()
                        .stream()
                        .filter(StreamInfoItem.class::isInstance)
                        .map(StreamInfoItem.class::cast).forEach(item -> {
                            var uploadDate = item.getUploadDate();
                            long timeForRetention = uploadDate != null
                                    ? uploadDate.offsetDateTime().toInstant().toEpochMilli()
                                    : System.currentTimeMillis();
                            if (System.currentTimeMillis() - timeForRetention < TimeUnit.DAYS.toMillis(Constants.FEED_RETENTION))
                                try {
                                    String id = YOUTUBE_SERVICE.getStreamLHFactory().getId(item.getUrl());
                                    var video = videos.stream()
                                            .filter(v -> v.getId().equals(id))
                                            .findFirst();
                                    if (video.isPresent()) {
                                        VideoHelpers.updateVideo(id, item);
                                    } else if (uploadDate != null || !VideoHelpers.isKnownOldVideo(id)) {
                                        VideoHelpers.handleNewVideo("https://youtube.com/watch?v=" + id,
                                                uploadDate != null ? timeForRetention : -1L, channel);
                                    }
                                } catch (Exception e) {
                                    ExceptionHandler.handle(e);
                                }
                        });
            }
        }
    }

    private static ChannelTabInfo tabInfo(ChannelInfo info, String tabId) throws ExtractionException, IOException {
        var preloadedTab = collectPreloadedTabs(info.getTabs())
                .stream()
                .filter(tab -> tab.getContentFilters().contains(tabId))
                .findFirst();
        if (preloadedTab.isPresent()) {
            return ChannelTabInfo.getInfo(YOUTUBE_SERVICE, preloadedTab.get());
        }
        var tabHandler = info.getTabs()
                .stream()
                .filter(tab -> tab.getContentFilters().contains(tabId))
                .findFirst();
        return tabHandler.isPresent() ? ChannelTabInfo.getInfo(YOUTUBE_SERVICE, tabHandler.get()) : null;
    }

    public static ChannelTabInfo videosTabInfo(ChannelInfo info) throws ExtractionException, IOException {
        return tabInfo(info, ChannelTabs.VIDEOS);
    }

    public static ChannelTabInfo shortsTabInfo(ChannelInfo info) throws ExtractionException, IOException {
        return tabInfo(info, ChannelTabs.SHORTS);
    }

    public static ChannelTabInfo livestreamsTabInfo(ChannelInfo info) throws ExtractionException, IOException {
        return tabInfo(info, ChannelTabs.LIVESTREAMS);
    }

    public static void refreshChannelTab(ChannelInfo info, ChannelTabInfo tabInfo) {
        if (tabInfo == null) return;
        if (!Constants.DISABLE_MATRIX)
            Multithreading.runAsync(() -> federateChannelVideos(tabInfo));
        updateChannelVideos(info, tabInfo);
    }

    /**
     * Lightweight feed refresh via YouTube's public Atom RSS feed.
     * Avoids hammering InnerTube /browse on every cycle (which triggers IP bot checks)
     * while picking up videos, Shorts, and livestreams with exact publish timestamps.
     */
    public static void refreshChannelViaRss(String channelId) throws Exception {
        var channel = DatabaseHelper.getChannelFromId(channelId);
        if (channel == null) return;

        String xml = RequestUtils.sendGet("https://www.youtube.com/feeds/videos.xml?channel_id=" + channelId)
                .get(15, TimeUnit.SECONDS);
        Document doc = Jsoup.parse(xml, "", Parser.xmlParser());

        String feedTitle = doc.select("feed > title").text();
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(Constants.FEED_RETENTION);

        record RssItem(String id, String title, long publishedMs, String thumbnail, long views) {}
        List<RssItem> recent = new ArrayList<>();

        for (Element entry : doc.select("entry")) {
            String videoId = entry.select("yt|videoId").text();
            if (StringUtils.isBlank(videoId)) continue;

            String publishedStr = entry.select("published").text();
            long publishedMs;
            try {
                publishedMs = OffsetDateTime.parse(publishedStr).toInstant().toEpochMilli();
            } catch (Exception e) {
                continue;
            }
            if (publishedMs < cutoff) continue;

            String title = entry.select("title").text();
            String thumb = entry.select("media|thumbnail").attr("url");
            if (StringUtils.isBlank(thumb)) {
                thumb = "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg";
            }
            long views = -1;
            String viewsAttr = entry.select("media|statistics").attr("views");
            if (!StringUtils.isBlank(viewsAttr)) {
                try {
                    views = Long.parseLong(viewsAttr);
                } catch (NumberFormatException ignored) {
                }
            }
            recent.add(new RssItem(videoId, title, publishedMs, thumb, views));
        }

        try (StatelessSession s = DatabaseSessionFactory.createStatelessSession()) {
            if (!StringUtils.isBlank(feedTitle)) {
                updateChannel(s, channel, StringUtils.abbreviate(feedTitle, 100), null, channel.isVerified());
            }

            if (recent.isEmpty()) return;

            Set<String> ids = recent.stream().map(RssItem::id).collect(Collectors.toUnmodifiableSet());
            Map<String, Video> existingById = new HashMap<>();
            for (Video v : DatabaseHelper.getVideosFromIds(s, ids)) {
                existingById.put(v.getId(), v);
            }

            for (RssItem item : recent) {
                Video existing = existingById.get(item.id());
                if (existing != null) {
                    long dur = existing.getDuration();
                    if (dur <= 0) {
                        var vd = StreamFallbackExtractor.fetchVideoDetailsLightweight(item.id());
                        if (vd != null) {
                            try {
                                dur = Long.parseLong(vd.path("lengthSeconds").asText("0"));
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                    VideoHelpers.updateVideo(item.id(), item.views(), dur, item.title());
                } else {
                    long duration = 0;
                    boolean isShort = false;
                    var vd = StreamFallbackExtractor.fetchVideoDetailsLightweight(item.id());
                    if (vd != null) {
                        try {
                            duration = Long.parseLong(vd.path("lengthSeconds").asText("0"));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    try {
                        isShort = VideoHelpers.isShort(item.id());
                    } catch (Exception ignored) {
                    }
                    Video video = new Video(
                            item.id(),
                            item.title(),
                            Math.max(0, item.views()),
                            duration,
                            item.publishedMs(),
                            item.thumbnail(),
                            isShort,
                            channel
                    );
                    VideoHelpers.insertVideo(video);
                }
            }
        }
    }

    public static void federateChannelVideos(ChannelTabInfo tabInfo) {
        tabInfo.getRelatedItems()
                .stream().filter(StreamInfoItem.class::isInstance)
                .map(StreamInfoItem.class::cast)
                .forEach(infoItem -> {
                    if (
                            infoItem.getUploadDate() != null &&
                                    System.currentTimeMillis() - infoItem.getUploadDate().offsetDateTime().toInstant().toEpochMilli()
                                            < TimeUnit.DAYS.toMillis(Constants.FEED_RETENTION)
                    )
                        try {
                            MatrixHelper.sendEvent("video.piped.stream.info", new FederatedVideoInfo(
                                    StringUtils.substring(infoItem.getUrl(), -11), StringUtils.substring(infoItem.getUploaderUrl(), -24),
                                    infoItem.getName(),
                                    infoItem.getDuration(), infoItem.getViewCount())
                            );
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                });
    }

    public static void federateChannelInfo(ChannelInfo info) {
        try {
            MatrixHelper.sendEvent("video.piped.channel.info", new FederatedChannelInfo(
                    info.getId(), StringUtils.abbreviate(info.getName(), 100), info.getAvatars().isEmpty() ? null : info.getAvatars().getLast().getUrl(), info.isVerified())
            );
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static SyndEntry createEntry(Video video, Channel channel) {
        SyndEntry entry = new SyndEntryImpl();
        SyndPerson person = new SyndPersonImpl();
        SyndContent content = new SyndContentImpl();
        SyndContent thumbnail = new SyndContentImpl();

        person.setName(channel.getUploader());
        person.setUri(Constants.FRONTEND_URL + "/channel/" + channel.getUploaderId());
        entry.setAuthors(Collections.singletonList(person));
        entry.setLink(Constants.FRONTEND_URL + "/watch?v=" + video.getId());
        entry.setUri(Constants.FRONTEND_URL + "/watch?v=" + video.getId());

        entry.setTitle(video.getTitle());
        entry.setPublishedDate(new Date(video.getUploaded()));

        String contentText = String.format("Title: %s\nViews: %d\nId: %s\nDuration: %s\nIs YT Shorts: %b", video.getTitle(), video.getViews(), video.getId(), DurationFormatUtils.formatDuration(video.getDuration() * 1000, "[HH]':'mm':'ss"), video.isShort());
        content.setValue(contentText);

        String thumbnailContent =
                String.format("<div xmlns=\"http://www.w3.org/1999/xhtml\"><a href=\"%s\"><img src=\"%s\"/></a></div>",
                        Constants.FRONTEND_URL + "/watch?v=" + video.getId(),
                        StringEscapeUtils.escapeXml11(rewriteURL(video.getThumbnail()))
                );
        thumbnail.setType("xhtml");
        thumbnail.setValue(thumbnailContent);

        entry.setContents(List.of(thumbnail, content));

        // the Media RSS content for embedding videos starts here
        // see https://www.rssboard.org/media-rss#media-content

        String playerUrl = Constants.FRONTEND_URL + "/embed/" + video.getId();
        MediaContent media = new MediaContent(new PlayerReference(URI.create(playerUrl)));
        media.setDuration(video.getDuration());

        Metadata metadata = new Metadata();
        metadata.setTitle(video.getTitle());
        Thumbnail metadataThumbnail = new Thumbnail(URI.create(video.getThumbnail()));
        metadata.setThumbnail(new Thumbnail[]{ metadataThumbnail });
        media.setMetadata(metadata);

        MediaEntryModuleImpl mediaModule = new MediaEntryModuleImpl();
        mediaModule.setMediaContents(new MediaContent[]{ media });
        entry.getModules().add(mediaModule);

        return entry;
    }

    public static void addChannelInformation(SyndFeed feed, Channel channel) {
        feed.setTitle("Piped - " + channel.getUploader());
        SyndImage channelIcon = new SyndImageImpl();
        channelIcon.setLink(Constants.FRONTEND_URL + "/channel/" + channel.getUploaderId());
        channelIcon.setTitle(channel.getUploader());
        channelIcon.setUrl(rewriteURL(channel.getUploaderAvatar()));
        feed.setIcon(channelIcon);
        feed.setImage(channelIcon);
    }
}
