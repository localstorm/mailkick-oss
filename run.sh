#!/bin/sh
set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

echo "==> Building MailKick..."
"$SCRIPT_DIR/build.sh"

echo "==> Stopping existing MailKick container (if any)..."
docker stop mailkick 2>/dev/null || true
docker rm mailkick 2>/dev/null || true

echo "==> Starting MailKick..."
docker run -d --restart unless-stopped --name mailkick -p 16080:8080 mailkick:latest
