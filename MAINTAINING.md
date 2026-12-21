# Maintaining the Piped Backend fork

## Layout

```
piped-backend/
├── backend/                  # upstream TeamPiped/Piped-Backend (git subtree) + our changes
├── Dockerfile                # builds backend/ into a drop-in replacement image
├── scripts/update-upstream.sh
└── .github/workflows/docker.yml
```

`backend/` is a squashed `git subtree` of `TeamPiped/Piped-Backend`. Our fixes
are ordinary commits on top, so edit files in `backend/` directly.

## What the fork changes

- `backend/build.gradle` — uses official `com.github.TeamNewPipe:NewPipeExtractor`
  and `com.github.TeamNewPipe:nanojson`, plus up-to-date dependencies.
- `backend/src/main/java/me/kavin/piped/utils/StreamFallbackExtractor.java` —
  multi-client fallback cascade (`ANDROID_VR`, `TVHTML5_SIMPLY`, `TVHTML5`,
  `IOS_PRODUCER`) with PO tokens + `/youtubei/v1/next` metadata fallback.
- `backend/src/main/java/me/kavin/piped/utils/BgPoTokenProvider.java` — NPE
  v0.27+ `PoTokenProvider` supporting both `bgutil-ytdlp-pot-provider`
  (`/get_pot`) and legacy `bg-helper-server` (`/generate`), with 4h token TTL.
- `backend/src/main/java/me/kavin/piped/server/handlers/TrendingHandlers.java` —
  interleaves active regional trending kiosks (`trending_gaming`,
  `trending_music`, `trending_movies_and_shows`, `trending_podcasts_episodes`,
  `live`) instead of returning only `live`.
- `backend/src/main/java/me/kavin/piped/utils/ChannelHelpers.java` &
  `backend/src/main/java/me/kavin/piped/Main.java` — RSS-based `FEED_REFRESH`
  (`FEED_REFRESH_RSS=true`), 60s per-channel timeout, 5-failure backoff,
  Shorts/Livestreams tab support, and `DISABLE_MATRIX`.
- `backend/src/main/java/me/kavin/piped/server/handlers/StreamHandlers.java`,
  `CollectionUtils.java`, `PlaylistHandlers.java`, `VideoHelpers.java`,
  `DatabaseHelper.java`, `URLUtils.java`, `RydHelper.java`, `ExceptionHandler.java`,
  `MatrixHelper.java`, `DownloaderImpl.java`, `Constants.java` — NPE v0.27 API
  adaptation (`Description::content`), null safety, RYD direct fallback, and
  error reporting fixes.

## Build and test locally

```bash
docker build --network=host -t piped-backend:dev .
```

Run a quick standalone test container using an in-memory HSQLDB database (no
Postgres required):

```bash
/home/hp/dev/auto-maintain/piped-backend/bin/smoke-test local
```

## Pull upstream changes

```bash
./scripts/update-upstream.sh
```

## Automatic weekly maintenance

A T3 Code scheduled task (`Piped Backend Weekly Maintenance`) runs every Friday
at 09:30 on the homelab server. It reads
`/home/hp/dev/auto-maintain/piped-backend/prompt.md`, resets
`/home/hp/dev/auto-maintain/piped-backend/repo` to `origin/main` via
`bin/prep-repo`, checks for newer `TeamNewPipe/NewPipeExtractor` releases (and
matching `nanojson` from NPE's `gradle/libs.versions.toml`), updates safe Gradle
dependencies and GitHub Actions, builds and smoke-tests the image against real
YouTube videos/playlists/comments/channels/trending/search via `bin/smoke-test`,
commits and pushes to `main`, waits for CI, deploys `ghcr.io/brunomircevski/piped-backend:latest`
to `/opt/docker/piped` via `bin/deploy` (with automatic rollback on failure),
runs `bin/cleanup`, and notifies on Telegram via `agent2telegram notify`.

## Build and publish

Every push to `main` (except docs-only changes) runs
[`.github/workflows/docker.yml`](.github/workflows/docker.yml), publishing
`ghcr.io/brunomircevski/piped-backend:latest`.
