#!/usr/bin/env bash
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
chmod +x "$ROOT_DIR/.githooks/pre-push" "$ROOT_DIR/scripts/pr_check.sh" "$ROOT_DIR/scripts/ui_emulator_check.sh" "$ROOT_DIR/scripts/mock_abs_server.py"
git -C "$ROOT_DIR" config core.hooksPath .githooks
echo "Configured core.hooksPath=.githooks for $ROOT_DIR"
