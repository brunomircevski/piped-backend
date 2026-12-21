#!/usr/bin/env bash
# Merge the latest upstream TeamPiped/Piped-Backend master into backend/ (git subtree).
# Conflicts, if any, show up as normal merge conflicts in backend/.
set -euo pipefail

cd "$(dirname "$0")/.."
UPSTREAM_REPO="${UPSTREAM_REPO:-https://github.com/TeamPiped/Piped-Backend.git}"
BRANCH="${UPSTREAM_BRANCH:-master}"

git subtree pull --prefix=backend "$UPSTREAM_REPO" "$BRANCH" --squash \
    -m "Merge upstream Piped-Backend $BRANCH into backend/"
