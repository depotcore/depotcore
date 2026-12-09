#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "Checking :depotcore-core source isolation..."
if grep -rnE \
  'SteamSessionManager|SteamCatalogRepository|SteamPicsCache|SteamCredentialStore|SteamStoreHttpClient|SteamGuardAuthenticator|in\.dragonbra|io\.ktor|AndroidKeyStore|com\.google\.protobuf|build\.amphora' \
  depotcore-core/src; then
  echo "ERROR: Forbidden Steam-account, Ktor, JavaSteam, or Amphora reference found in depotcore-core/src!" >&2
  exit 1
fi

echo "Checking :depotcore-core releaseRuntimeClasspath..."
DEP_TREE="$(./gradlew -q :depotcore-core:dependencies --configuration releaseRuntimeClasspath --console=plain)"
if printf '%s\n' "$DEP_TREE" | grep -iE 'javasteam|ktor|protobuf|bouncycastle|okhttp|amphora|depotcore-steam|depotcore-amphora|depotcore-launch-offline|commons-compress'; then
  echo "ERROR: Forbidden transitive dependency leaked into :depotcore-core releaseRuntimeClasspath!" >&2
  exit 1
fi

echo "Checking :depotcore-amphora source isolation..."
if grep -rnE \
  'SteamSessionManager|SteamCatalogRepository|SteamPicsCache|SteamCredentialStore|SteamStoreHttpClient|SteamGuardAuthenticator|SteamPluginService|HostApprovals|SteamLaunchPreparer|SteamRuntimeProvisioner|SteamSetupActivity|ColdClient|gbe_fork|in\.dragonbra|io\.ktor|AndroidKeyStore|com\.google\.protobuf|depotcore\.steam|depotcore\.launch\.offline' \
  depotcore-amphora/src; then
  echo "ERROR: Forbidden Steam-account, JavaSteam, offline-loader, or app-service reference found in depotcore-amphora/src!" >&2
  exit 1
fi

echo "Checking :depotcore-amphora releaseRuntimeClasspath..."
AMPHORA_DEP_TREE="$(./gradlew -q :depotcore-amphora:dependencies --configuration releaseRuntimeClasspath --console=plain)"
if printf '%s\n' "$AMPHORA_DEP_TREE" | grep -iE 'javasteam|ktor|protobuf|bouncycastle|okhttp|depotcore-steam|depotcore-launch-offline|commons-compress'; then
  echo "ERROR: Forbidden transitive dependency leaked into :depotcore-amphora releaseRuntimeClasspath!" >&2
  exit 1
fi

echo "Checking :depotcore-launch-offline source isolation..."
if grep -rnE \
  'SteamSessionManager|SteamCatalogRepository|SteamPicsCache|SteamCredentialStore|CredentialVault|SteamStoreHttpClient|SteamGuardAuthenticator|SteamPluginService|HostApprovals|SteamSetupActivity|dockhost|in\.dragonbra|io\.ktor|AndroidKeyStore|com\.google\.protobuf|depotcore\.steam' \
  depotcore-launch-offline/src; then
  echo "ERROR: Forbidden Steam-account, JavaSteam, or dockhost reference found in depotcore-launch-offline/src!" >&2
  exit 1
fi

echo "Checking :depotcore-launch-offline releaseRuntimeClasspath..."
OFFLINE_DEP_TREE="$(./gradlew -q :depotcore-launch-offline:dependencies --configuration releaseRuntimeClasspath --console=plain)"
if printf '%s\n' "$OFFLINE_DEP_TREE" | grep -iE 'javasteam|ktor|protobuf|bouncycastle|okhttp|depotcore-steam'; then
  echo "ERROR: Forbidden transitive dependency leaked into :depotcore-launch-offline releaseRuntimeClasspath!" >&2
  exit 1
fi

echo "Architecture guard passed!"
