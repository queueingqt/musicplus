#!/usr/bin/env bash
# Compares the vendored light-sdk version (gradle.properties) with upstream main.
# Run it at the start of a session and before every release. Exit 0 = current, 1 = behind, 2 = could not check.
set -u
cd "$(dirname "$0")/.."
ours=$(sed -n 's/^sdkVersion=//p' gradle.properties)
theirs=$(curl -fsS --max-time 15 https://raw.githubusercontent.com/lightphone/light-sdk/main/gradle.properties | sed -n 's/^sdkVersion=//p') || theirs=""
if [ -z "$theirs" ]; then echo "could not read the upstream version" >&2; exit 2; fi
if [ "$ours" = "$theirs" ]; then echo "light-sdk is current ($ours)"; exit 0; fi
echo "light-sdk is behind: vendored $ours, upstream $theirs"
echo "Sync recipe: see 'Updating the vendored SDK' in SETUP.md"
exit 1
