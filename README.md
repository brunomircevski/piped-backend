# Piped Backend

A maintained fork of [TeamPiped/Piped-Backend](https://github.com/TeamPiped/Piped-Backend)
keeping YouTube extraction, feeds, playlists, comments, and trending working
with full API compatibility for Piped frontends and third-party clients like
[LibreTube](https://github.com/libre-tube/LibreTube).

## What this fork fixes

- **Up-to-date NewPipeExtractor:** switches from the unmaintained March 2026
  `FireMasterK/NewPipeExtractor` fork to official
  [`TeamNewPipe/NewPipeExtractor`](https://github.com/TeamNewPipe/NewPipeExtractor)
  (`v0.27.2`), restoring 4K DASH/HLS stream extraction, YouTube playlist items,
  commenter avatars, channel Podcasts tabs, and Shorts view counts.
- **Multi-client stream fallback & PO token support:** when NewPipeExtractor's
  primary VisionOS client hits YouTube's bot check (`LOGIN_REQUIRED`) or fails
  to extract streams, `StreamFallbackExtractor` cascades across `ANDROID_VR`,
  `TVHTML5_SIMPLY`, `TVHTML5` (Samsung), and `IOS_PRODUCER` using `BG_HELPER_URL`
  PO tokens (supporting both `bgutil-ytdlp-pot-provider` `/get_pot` and legacy
  `bg-helper-server` `/generate`, with a 4-hour token TTL).
- **Graceful full-metadata fallback:** if all player clients are blocked or a
  video is an upcoming premiere, `/streams/:videoId` falls back to
  `/youtubei/v1/next` + `videoDetails` so clients still receive title,
  description, uploader, chapters, likes/dislikes, and related videos instead of
  HTTP 500 (genuine unavailable/private videos still return an error).
- **RSS-based `FEED_REFRESH` (`FEED_REFRESH_RSS=true`):** polls YouTube's public
  Atom feeds (`feeds/videos.xml`) instead of scraping InnerTube `/browse` on
  every cycle, cutting YouTube API traffic by ~800× so self-hosted IPs stop
  getting bot-flagged while catching videos, Shorts, and livestreams with exact
  publish timestamps. Also includes per-channel timeouts (60s), consecutive-failure
  backoff, and Shorts/Livestreams tab support for InnerTube mode.
- **Working `/trending`:** YouTube retired the classic Trending tab in July 2025,
  leaving upstream Piped showing only ~11 random livestreams. Queries the active
  regional trending kiosks (`trending_gaming`, `trending_music`,
  `trending_movies_and_shows`, `trending_podcasts_episodes`, `live`) in parallel
  and interleaves them into a single deduplicated feed.
- **Stability & privacy:** optional `DISABLE_MATRIX` toggle (with non-fatal
  Matrix init), direct Return YouTube Dislike fallback if `RYD_PROXY_URL` fails,
  safer URL/thumbnail/collection null handling, and up-to-date Java dependencies.

## Usage

Drop-in replacement for `1337kavin/piped:latest`:

```yaml
services:
  piped:
    image: ghcr.io/brunomircevski/piped-backend:latest
    restart: unless-stopped
    volumes:
      - ./config/config.properties:/app/config.properties:ro
    depends_on:
      - postgres
      - bgutil-provider

  bgutil-provider:
    image: brainicism/bgutil-ytdlp-pot-provider:latest
    restart: unless-stopped
```

Recommended additions in `config.properties` for a private instance:

```properties
BG_HELPER_URL: http://bgutil-provider:4416
DISABLE_PUBSUB: true
DISABLE_MATRIX: true
FEED_REFRESH: true
FEED_REFRESH_RSS: true
FEED_REFRESH_MINUTES: 30
```

## Build & maintenance

See [MAINTAINING.md](MAINTAINING.md).
