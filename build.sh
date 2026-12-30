#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export GH_USERNAME="${GH_USERNAME:-$(gh api user -q .login)}"
export GH_ACCESS_TOKEN="${GH_ACCESS_TOKEN:-$(gh auth token)}"
exec ./gradlew "$@"
