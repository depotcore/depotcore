# DepotCore

Modular Android/Kotlin game-depot SDKs and a reference multi-source companion plugin APK for [Amphora](https://github.com/amphora-build/amphora) (Plugin Protocol v1.1).

> Unofficial community project, not affiliated with Valve Corporation or any storefront. Legitimate owned / free-to-play licenses only — zero DRM bypass, zero credential proxying.

## Architecture

Dependencies strictly flow in one direction:

```text
:depotcore-core                  (zero JavaSteam, zero Amphora, zero account layer)
     ▲          ▲                 ▲
     │          │                 │
:depotcore-steam  :depotcore-amphora  :depotcore-launch-offline (optional, mavenLocal only)
     ▲          ▲                 ▲
     └──────────┼─────────┬───────┘
                :app      (reference Steam companion APK)
```

| Module | Maven Coordinates | Package | Role |
|---|---|---|---|
| `:depotcore-core` | `io.github.depotcore:depotcore-core:0.3.0-alpha.1` | `io.github.depotcore.core` | Zero-account, zero-JavaSteam, zero-Ktor depot engine: convergent downloader (`SteamDepotDownloader`), pure Kotlin chunk codec (AES-256-ECB/CBC, Valve Adler-32, VZip LZMA, VZstd 16 KB aligned, ZIP, SHA-1), `DepotFileSink` / `LocalDirectoryFileSink`, `ChunkCheckpointStore`, byte-level `SteamManifestCache`, and `SteamLaunchResolver` / `ExePicker`. |
| `:depotcore-steam` | `io.github.depotcore:depotcore-steam:0.3.0-alpha.1` | `io.github.depotcore.steam` | Optional Steam account layer built on JavaSteam 1.8.0 (MIT): CM session & QR/password auth (`SteamSessionManager`), `AndroidKeystoreCredentialVault`, PICS catalog & disk VDF cache (`SteamCatalogRepository`, `SteamAppInfoParser`, `SteamPicsCache`), `SteamStoreHttpClient`, and `JavaSteamDepotSource`. |
| `:depotcore-amphora` | `io.github.depotcore:depotcore-amphora:0.3.0-alpha.1` | `io.github.depotcore.amphora` | Reusable Amphora Plugin Protocol v1.1 bridge built only on `:depotcore-core` + `amphora-plugin-api` (zero JavaSteam / account / `commons-compress` dependencies): `AmphoraBrokerSink`, `AmphoraInstallCoordinator`, `SteamInstallStore`, `SteamPluginMappers` / `CatalogSlicer`, and `SteamTransferJobService`. |
| `:depotcore-launch-offline` | `io.github.depotcore:depotcore-launch-offline:0.3.0-alpha.1` *(local / private only, not Maven Central)* | `io.github.depotcore.launch.offline` | Optional account-free `prepareLaunch` helper for offline ColdClientLoader provisioning (`OfflineRuntimeManifest` from `assets/depotcore-offline-runtimes.json` with multi-mirror fallback + pinned SHA-256, `ColdClientProvisioner`, `ColdClientLaunchPreparer`). |
| `:app` | *(not published)* | `io.github.depotcore.amphora` | Reference Amphora Plugin Protocol v1.1 companion APK (`CATALOG \| INSTALL \| SEARCH \| FEEDS \| LAUNCH_PREPARE`, zero storage permissions, bidirectional caller host-authorization gate). |

## Highlights

- **Clean Core Isolation (`:depotcore-core`)**:
  - Runtime dependencies are strictly `org.tukaani:xz` + `com.github.luben:zstd-jni@aar` — no `javasteam`, no `io.ktor`, no `protobuf`, no `AndroidKeyStore`, no UI, no Amphora plugin API.
  - Enforced in CI by [`tools/check-architecture.sh`](tools/check-architecture.sh).
  - Case-insensitive multi-depot file merging & canonical directory casing, explicit empty manifest directory creation, single-open `FileChannel` per `.part` file, a global transfer pipeline that keeps chunk downloads saturated across file boundaries with a parallel small-file lane, async full-file SHA-1 verification + rename (reported as `VERIFYING`), mid-file chunk checkpoints, and delta updates.
- **Steam Account Layer (`:depotcore-steam`)**:
  - `api(project(":depotcore-core"))` exposes core models and downloader types seamlessly.
  - Persistent PICS VDF cache keyed by `changeNumber`, mutually exclusive `osarch` 64-bit / 32-bit depot filtering, strict DLC entitlement filtering (`dlcappid` + `extended.listofdlc`), `depotfromapp`, `sharedinstall` skipping, localized hashed artwork.
  - Lazy `CDNAuthToken` (requested on HTTP 401/403 only), warm top-4 CDN server pool, Valve SteamPipe origin cold-chunk HTTP 503 hydration retry window (up to 95s without quarantining healthy edge servers).
- **Companion Plugin Security & Launch Runtime (`:app`)**:
  - **Bidirectional Host Authorization (`HostApprovals`)**: Because `SteamPluginService` is exported for third-party hosts, every Binder method except `onHandshake` enforces caller-UID authorization via persisted `(packageName, certSha256)` user approvals verified with `PackageManager.hasSigningCertificate(..., SHA256)` (auto-trusting co-signed builds via `SIGNATURE_MATCH` and requiring all packages in a shared UID to be approved). Unapproved callers receive `STATE_NEEDS_SETUP` with `accountName = null` and an explicit approval prompt in `SteamSetupActivity`.
  - **Selectable Steam Launch Modes**: Supports Online Headless Steam (`dockhost-x86_64.exe` + official `steamclient(64).dll`), Offline Lightweight (`ColdClientLoader`), and Direct Launch via Plugin Protocol v1.1 `LAUNCH_PREPARE`.

## Consuming from Maven Central

```kotlin
dependencies {
    // Core depot engine only (for anonymous / alternate depot sources)
    implementation("io.github.depotcore:depotcore-core:0.2.0")

    // Or full Steam account + CM + PICS + CDN layer (transitively includes depotcore-core)
    implementation("io.github.depotcore:depotcore-steam:0.2.0")
}
```

## Building & Verifying

```bash
# Architecture boundary guard + standalone library gate
bash tools/check-architecture.sh
./gradlew spotlessCheck \
  :depotcore-core:testDebugUnitTest \
  :depotcore-steam:testDebugUnitTest \
  :depotcore-amphora:testDebugUnitTest \
  :depotcore-launch-offline:testDebugUnitTest \
  :depotcore-core:lint \
  :depotcore-steam:lint \
  :depotcore-amphora:lint \
  :depotcore-launch-offline:lint \
  :depotcore-core:assembleRelease \
  :depotcore-steam:assembleRelease \
  :depotcore-amphora:assembleRelease \
  :depotcore-launch-offline:assembleRelease

# Local Maven publish (generates release AAR + sources + POM; :depotcore-launch-offline is mavenLocal/private only)
./gradlew :depotcore-core:publishToMavenLocal \
  :depotcore-steam:publishToMavenLocal \
  :depotcore-amphora:publishToMavenLocal \
  :depotcore-launch-offline:publishToMavenLocal

# Full build including the reference Amphora companion APK
./gradlew spotlessCheck testDebugUnitTest lint :app:assembleRelease
```

Release signing for `:app` accepts `DEPOTCORE_KEYSTORE_PATH`, `DEPOTCORE_KEYSTORE_PASSWORD`, `DEPOTCORE_KEY_ALIAS`, and `DEPOTCORE_KEY_PASSWORD` environment variables (falling back to debug signing locally).

## License

[MIT](LICENSE)
