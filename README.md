# DepotCore

Android/Kotlin game-depot SDKs and a multi-source companion plugin APK for [Amphora](https://github.com/amphora-build/amphora) (Plugin Protocol v1.0).

> Unofficial community project, not affiliated with Valve Corporation or any storefront. Legitimate owned / free-to-play licenses only — zero DRM bypass, zero credential proxying.

## Modules

| Module | Coordinates / Package | Role |
|---|---|---|
| `:steam-sdk` | `io.github.depotcore:steam-sdk:0.1.0` (`io.github.depotcore.steam`) | Zero-UI, storage-agnostic Steam CM / PICS / CDN / Depot downloader SDK built on JavaSteam 1.8.0 (MIT). |
| `:app` | `io.github.depotcore.amphora` | Multi-source Amphora Plugin Protocol v1.0 companion APK (`CATALOG \| INSTALL \| SEARCH \| FEEDS`, zero storage permissions). Exposes `io.github.depotcore.steam` today; structured to host additional sources (`gog`, `epic`) in the same APK. |

## `:steam-sdk` Highlights

- **Pure Kotlin public API**: encapsulates `in.dragonbra.javasteam.*` internals (`SteamGuardAuthenticator`, `DepotChunkSpec`, `SteamException`, `DepotFileSink`).
- **Auth & Session (`SteamSessionManager`)**: QR & Password + Steam Guard, `AndroidKeystoreCredentialVault` (AES-256-GCM), safe BouncyCastle JCA append (`SteamCryptoInit`), high-concurrency OkHttpClient (`maxRequests=64`, `maxRequestsPerHost=16`, 15s read timeout).
- **Catalog & PICS (`SteamCatalogRepository`, `SteamAppInfoParser`, `SteamPicsCache`)**:
  - Persistent on-disk PICS VDF cache keyed by `changeNumber`.
  - Mutually exclusive `osarch` 64-bit / 32-bit depot filtering (falls back to 32-bit for 32-bit-only titles).
  - Strict DLC entitlement filtering (`dlcappid` + `extended.listofdlc`), `depotfromapp`, `sharedinstall` skipping, localized hashed artwork.
- **High-Throughput Resilient Downloader (`SteamDepotDownloader`, `JavaSteamDepotSource`)**:
  - Pluggable `DepotFileSink` (includes `LocalDirectoryFileSink` for direct directory installs and supports out-of-process `FileBroker` / SAF sinks).
  - Case-insensitive multi-depot file merging & canonical directory casing + explicit empty manifest directory creation.
  - Graceful skip of unentitled optional DLC depots (`ACCESS_DENIED`).
  - Lazy `CDNAuthToken` (requested on HTTP 401/403 only), warm top-4 CDN server pool, Valve SteamPipe origin cold-chunk HTTP 503 hydration retry window (up to 95s without quarantining healthy edge servers), JavaSteam 1.8.0 chunk buffer workaround.
  - Single-open `FileChannel` per staged `.part` file, 8-way parallel small-file pipeline, async full-file SHA-1 verification + rename, mid-file chunk checkpoints, delta updates.

## Consuming `:steam-sdk`

`:steam-sdk` configures `maven-publish` (`release` variant + sources JAR) with bundled `consumer-rules.pro` and `jitpack.yml`:

- **JitPack**:
  ```kotlin
  // settings.gradle.kts
  dependencyResolutionManagement {
      repositories {
          maven("https://jitpack.io")
      }
  }

  // build.gradle.kts
  dependencies {
      implementation("com.github.depotcore:depotcore:v0.1.0")
  }
  ```
- **Git submodule / Gradle Composite Build**:
  ```kotlin
  includeBuild("external/depotcore")
  // dependency: implementation("io.github.depotcore:steam-sdk:0.1.0")
  ```
- **Local Maven**: `./gradlew :steam-sdk:publishToMavenLocal`

## Building

```bash
# Standalone SDK verification (zero external local Maven dependencies)
./gradlew spotlessCheck :steam-sdk:testDebugUnitTest :steam-sdk:lint :steam-sdk:assembleRelease

# Full build including the Amphora companion APK (requires amphora-plugin-api:0.2.0 in mavenLocal)
./gradlew spotlessCheck testDebugUnitTest lint :app:assembleRelease
```

Release signing for `:app` accepts `DEPOTCORE_KEYSTORE_PATH`, `DEPOTCORE_KEYSTORE_PASSWORD`, `DEPOTCORE_KEY_ALIAS`, and `DEPOTCORE_KEY_PASSWORD` environment variables (falling back to debug signing locally).

## License

[MIT](LICENSE)
