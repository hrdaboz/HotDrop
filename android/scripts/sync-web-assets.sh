#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PUBLIC_DIR="$ROOT/../public"
WEB_ASSETS="$ROOT/app/src/main/assets/web"

if [ ! -d "$PUBLIC_DIR" ]; then
    echo "public/ directory not found at $PUBLIC_DIR; keeping existing assets/web/"
    exit 0
fi

mkdir -p "$WEB_ASSETS"
rm -f "$WEB_ASSETS"/*
cp -f "$PUBLIC_DIR"/* "$WEB_ASSETS"/
echo "Synced $(ls -1 "$WEB_ASSETS" | wc -l) web assets from $PUBLIC_DIR to $WEB_ASSETS"
