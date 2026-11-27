# AHAM — अहम्

A quiet, ad-free way to browse and watch public video, built by Dharmendra.

AHAM is a small client, not a media host. It reads public listings through
[NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor) and plays
video through the platform/browser's own player. Nothing is downloaded,
mirrored, re-hosted or re-encoded.

## What it does

- Browses the default kiosk of a chosen service and searches its catalogue.
- Plays through the official embed / native player, so creators' own
  monetisation and restrictions are respected.
- Black-and-white interface with a light theme, opening title, and a Library
  that keeps your session history.

## What it deliberately does not do

- No bulk indexing or mirroring of other platforms' catalogues.
- No ad stripping, no re-hosting, no bypassing of embed or owner restrictions.
- No account scraping.

If a video is blocked for third-party playback by its owner, AHAM says so
instead of working around it.

## Run it

```bash
./gradlew runWeb
# then open http://127.0.0.1:8765
```

Requirements: JDK 21. The Gradle wrapper handles everything else.

## Stack

Kotlin 2.4.21 · Compose Desktop 1.12.1 (native app) · JDK `HttpServer` (web
mode) · NewPipeExtractor v0.27.1 · OkHttp 5.5.1.

`src/main/kotlin/aham/Main.kt` is the desktop app; `Server.kt` + `web/` are the
browser version.

## Deploying

The web mode needs a JVM, so a static host (GitHub Pages) is not enough. A
`Dockerfile` is included for hosts that run containers; point it at
`gradlew runWeb` and expose port 8765.

## Licence

GPL-3.0-or-later. This project links NewPipeExtractor, which is GPL-3.0; the
full licence text is in `LICENSE`. Upstream attribution: NewPipe e.V. and the
NewPipeExtractor contributors.

Built by Dharmendra.
