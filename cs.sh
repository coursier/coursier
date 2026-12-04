#!/usr/bin/env bash

# cs launcher script
# This script lives at https://github.com/coursier/coursier/blob/main/cs.sh
# (Raw version for curl: https://github.com/coursier/coursier/raw/main/cs.sh)
#
# A copy of it is kept at https://github.com/coursier/ci-scripts/blob/master/cs.sh

# Originally adapted from https://github.com/VirtusLab/scala-cli/blob/b754d2afdda114e97febfb0090773cc582bafd19/scala-cli.sh

set -eu

CS_VERSION="2.1.27"

GH_ORG="coursier"
GH_NAME="coursier"

if [ "$CS_VERSION" == "nightly" ]; then
  # nightly launchers live in a release of their own, whose tag has no "v" prefix
  TAG="nightly"
else
  TAG="v$CS_VERSION"
fi

IS_WINDOWS=false
if [ "$(expr substr $(uname -s) 1 5 2>/dev/null)" == "MINGW" ]; then
  IS_WINDOWS=true
fi

# Base cache directory of coursier, holding the cache itself (v1) and the archive cache (arc)
if [ "$(expr substr $(uname -s) 1 5 2>/dev/null)" == "Linux" ]; then
  arch="$(uname -m)"
  if [ "$arch" == "aarch64" ] || [ "$arch" == "x86_64" ]; then
    CS_URL="https://github.com/$GH_ORG/$GH_NAME/releases/download/$TAG/cs-$arch-pc-linux.gz"
    # Like coursier, only use XDG_CACHE_HOME if it's an absolute path, as the XDG spec says
    case "${XDG_CACHE_HOME:-}" in
      /*) COURSIER_CACHE_HOME="$XDG_CACHE_HOME/coursier" ;;
      *) COURSIER_CACHE_HOME="$HOME/.cache/coursier" ;;
    esac
  else
    echo "No native coursier launcher available for architecture $arch on Linux" 1>&2
    exit 1
  fi
elif [ "$(uname)" == "Darwin" ]; then
  arch="$(uname -m)"
  COURSIER_CACHE_HOME="$HOME/Library/Caches/Coursier"
  if [ "$arch" == "x86_64" ]; then
    CS_URL="https://github.com/$GH_ORG/$GH_NAME/releases/download/$TAG/cs-x86_64-apple-darwin.gz"
  elif [[ "$arch" == "arm64" ]]; then
    CS_URL="https://github.com/$GH_ORG/$GH_NAME/releases/download/$TAG/cs-aarch64-apple-darwin.gz"
  else
    echo "No native coursier launcher available for architecture $arch on macOS" 1>&2
    exit 1
  fi
elif [ "$IS_WINDOWS" == true ]; then
  CS_URL="https://github.com/$GH_ORG/$GH_NAME/releases/download/$TAG/cs-x86_64-pc-win32.zip"
  COURSIER_CACHE_HOME="$LOCALAPPDATA/Coursier/cache"
else
   echo "This standalone cs launcher supports only Linux and macOS." 1>&2
   exit 1
fi

# Like coursier, honor COURSIER_CACHE and COURSIER_ARCHIVE_CACHE. When a cache server is used,
# CACHE_BASE needs to be the directory the server downloads things to.
CACHE_BASE="${COURSIER_CACHE:-$COURSIER_CACHE_HOME/v1}"
ARCHIVE_CACHE_BASE="${COURSIER_ARCHIVE_CACHE:-$COURSIER_CACHE_HOME/arc}"

URL_PATH="$(echo "$CS_URL" | sed 's@://@/@')"
CACHE_DEST="$CACHE_BASE/$URL_PATH"

# The launcher is extracted in the archive cache, at the same place as coursier's own
# ArchiveCache would extract it, rather than alongside the archive: the cache only holds
# downloaded files, and might not even be writable (when a cache server writes in it).
EXTRACT_DEST="$ARCHIVE_CACHE_BASE/$URL_PATH"
if [ "$IS_WINDOWS" == true ]; then
  CS_BIN_PATH="$EXTRACT_DEST/$(basename "${CS_URL%.zip}").exe"
else
  CS_BIN_PATH="$EXTRACT_DEST/$(basename "${CS_URL%.gz}")"
fi

# Gets the cs launcher archive via the coursier cache server COURSIER_CACHE_SERVER points at,
# like coursier itself does when it's set. The server downloads it in its own cache, that we
# share with it, and tells us where it put it there.
get_via_cache_server() {
  local server="${COURSIER_CACHE_SERVER%/}"
  local auth=""
  # Credentials in the server URL take precedence, and curl handles them itself
  if ! echo "$server" | grep -qE '^[A-Za-z][A-Za-z0-9+.-]*://[^/@]*@'; then
    if [ -n "${COURSIER_CACHE_SERVER_USER:-}" ] && [ -n "${COURSIER_CACHE_SERVER_PASSWORD:-}" ]; then
      auth="$COURSIER_CACHE_SERVER_USER:$COURSIER_CACHE_SERVER_PASSWORD"
    else
      auth="${COURSIER_CACHE_SERVER_USER:-}${COURSIER_CACHE_SERVER_PASSWORD:-}"
    fi
  fi
  local request="{\"artifact\":{\"url\":\"$CS_URL\"},\"archiveIntegrityCheck\":true}"
  local output
  echo "Downloading $CS_URL via the coursier cache server" 1>&2
  # The Authorization header is passed via stdin (-H @-), to keep the credentials out of the
  # command line. Unlike direct downloads, HTTP errors aren't all retried (an authentication or
  # forbidden URL error won't go away), only those curl deems transient.
  output="$(
    if [ -n "$auth" ]; then
      printf 'Authorization: Basic %s\n' "$(printf '%s' "$auth" | base64 | tr -d '\r\n')"
    fi | curl -sS --retry 5 --retry-delay 2 --retry-connrefused \
      -H @- -H 'Content-Type: application/json' --data "$request" \
      -w '\n%{http_code}' "$server/get"
  )" || {
    echo "Error: could not reach the coursier cache server to download $CS_URL" 1>&2
    exit 1
  }
  local status="${output##*$'\n'}"
  local body="${output%$'\n'*}"
  if [ "$status" != "200" ]; then
    echo "Error: the coursier cache server returned HTTP $status for $CS_URL: $body" 1>&2
    exit 1
  fi
  # Response like {"path":"https/github.com/…"}, or {"error":{"type":"…","message":"…",…}}
  local path
  path="$(echo "$body" | sed -n 's/^.*"path":"\([^"]*\)".*$/\1/p')"
  if [ -z "$path" ]; then
    local message
    message="$(echo "$body" | sed -nE 's/^\{"error":\{"type":"([^"]*)","message":"(([^"\\]|\\.)*)".*$/\1: \2/p')"
    echo "Error: the coursier cache server could not download $CS_URL: ${message:-$body}" 1>&2
    exit 1
  fi
  CACHE_DEST="$CACHE_BASE/$path"
  if [ ! -f "$CACHE_DEST" ]; then
    echo "Error: the coursier cache server downloaded $CS_URL to $path in its cache, but" \
      "$CACHE_DEST doesn't exist (COURSIER_CACHE should point at the cache directory of the" \
      "server)" 1>&2
    exit 1
  fi
}

download() {
  mkdir -p "$(dirname "$CACHE_DEST")"
  # Use a temporary file of our own, so that concurrent cs.sh runs don't write to (or move) the
  # same file
  TMP_DEST="$(mktemp "$CACHE_DEST.tmp-setup.XXXXXX")"
  echo "Downloading $CS_URL" 1>&2
  curl --retry 5 --retry-delay 2 --retry-all-errors -fLo "$TMP_DEST" "$CS_URL" || {
    status=$?
    rm -f "$TMP_DEST"
    exit "$status"
  }
  mv "$TMP_DEST" "$CACHE_DEST"
}

extract_launcher() {
  if [ "$IS_WINDOWS" == true ]; then
    # PowerShell is always available on Windows, unlike unzip, that MinGit doesn't ship.
    # The archive only contains cs-x86_64-pc-win32.exe, whose name matches CS_BIN_PATH.
    # This calls .NET rather than Expand-Archive: when run from PowerShell 7, Windows PowerShell
    # inherits its PSModulePath, and loads the Archive module of PowerShell 7, which relies on .NET
    # methods that Windows PowerShell lacks (and still exits with code 0 when they fail).
    CS_ARCHIVE="$CACHE_DEST" CS_ARCHIVE_DEST="$EXTRACT_DIR" \
      powershell -NoProfile -NonInteractive -Command \
      '$ErrorActionPreference = [System.Management.Automation.ActionPreference]::Stop; Add-Type -AssemblyName System.IO.Compression.FileSystem; [System.IO.Compression.ZipFile]::ExtractToDirectory($env:CS_ARCHIVE, $env:CS_ARCHIVE_DEST)'
  else
    gunzip -c "$CACHE_DEST" > "$EXTRACTED_BIN"
  fi
}

if [ ! -f "$CS_BIN_PATH" ]; then
  if [ -n "${COURSIER_CACHE_SERVER:-}" ]; then
    get_via_cache_server
  elif [ ! -f "$CACHE_DEST" ]; then
    download
  fi

  # Extract in a temporary directory, so that CS_BIN_PATH never points at a partially extracted
  # launcher, and check that the launcher is actually there afterwards, rather than trusting
  # the exit code of the extraction command only
  mkdir -p "$(dirname "$EXTRACT_DEST")"
  EXTRACT_DIR="$(mktemp -d "$EXTRACT_DEST.tmp-extract-XXXXXX")"
  EXTRACTED_BIN="$EXTRACT_DIR/$(basename "$CS_BIN_PATH")"
  if ! extract_launcher || [ ! -s "$EXTRACTED_BIN" ]; then
    rm -rf "$EXTRACT_DIR"
    if [ -n "${COURSIER_CACHE_SERVER:-}" ]; then
      # The server checked the archive integrity, and the archive is its own to remove anyway
      echo "Error: could not extract the cs launcher from $CACHE_DEST" 1>&2
    else
      # The archive might be corrupted, remove it so that the next run downloads it again
      rm -f "$CACHE_DEST"
      echo "Error: could not extract the cs launcher from $CS_URL" 1>&2
    fi
    exit 1
  fi
  if [ "$IS_WINDOWS" != true ]; then
    chmod +x "$EXTRACTED_BIN"
  fi
  # Moving a file is atomic, and concurrent runs move the same launcher here. On Windows, this
  # fails if a concurrent cs.sh run already put the launcher there and is running it, which is fine
  mkdir -p "$EXTRACT_DEST"
  if ! mv -f "$EXTRACTED_BIN" "$CS_BIN_PATH" && [ ! -f "$CS_BIN_PATH" ]; then
    rm -rf "$EXTRACT_DIR"
    exit 1
  fi
  rm -rf "$EXTRACT_DIR"
  # Like coursier's ArchiveCache, give the extraction directory the last modified time of the
  # archive, so that ArchiveCache deems this extraction up-to-date
  touch -r "$CACHE_DEST" "$EXTRACT_DEST" || true
fi

exec "$CS_BIN_PATH" "$@"
