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
DEP_TREE="$(./gradlew :depotcore-core:dependencies --configuration releaseRuntimeClasspath --console=plain)"
if printf '%s\n' "$DEP_TREE" | grep -iE 'javasteam|ktor|protobuf|bouncycastle|okhttp|amphora|depotcore-steam'; then
  echo "ERROR: Forbidden transitive dependency leaked into :depotcore-core releaseRuntimeClasspath!" >&2
  exit 1
fi

echo "Architecture guard passed!"
