#!/usr/bin/env bash
#
# Deliberate refresh of the MTGJSON dataset the Mage.Verify card-data audit runs against.
#
# CI never follows upstream's daily dataset: the audit reads the fixed files listed in
# Mage.Verify/mtgjson-pin.txt from a staged directory (system property
# xmage.mtgjson.dir). This script downloads the newest copies of those files and prints
# the new pin lines plus the staging steps. It changes nothing by itself: it edits no
# file in this repository and copies nothing to the audit host.
#
# Usage: scripts/refresh-mtgjson-pin.sh
set -euo pipefail

BASE_URL='https://mtgjson.com/api/v5'
PIN_FILE='Mage.Verify/mtgjson-pin.txt'
# The audit reads the pinned files from a staged directory (the xmage.mtgjson.dir
# system property), wherever the audit host keeps it.
STAGE_DIR="${STAGE_DIR:-}"

# The datasets the audit reads: MtgJsonService.loadAllSets() and loadAllCards().
FILES=(
  AllPrintings.json.zip
  AtomicCards.json.zip
)

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

work_dir="${TMPDIR:-/tmp}/mtgjson-refresh"
rm -rf "$work_dir"
mkdir -p "$work_dir"

echo "Downloading the newest MTGJSON dataset into $work_dir"
for name in "${FILES[@]}"; do
  echo "  $BASE_URL/$name"
  curl --fail --location --retry 3 --silent --show-error -o "$work_dir/$name" "$BASE_URL/$name"
done

echo
echo "New contents for $PIN_FILE (file name, two spaces, SHA-256):"
for name in "${FILES[@]}"; do
  printf '%s  %s\n' "$name" "$(sha256sum "$work_dir/$name" | awk '{print $1}')"
done

echo
echo "Next steps (one deliberate commit, then stage the same bytes):"
echo "  1. Replace $PIN_FILE with the lines above and commit them."
echo "  2. Copy the files into the staging directory the audit reads (mode 644):"
for name in "${FILES[@]}"; do
  echo "       cp $work_dir/$name \"\$STAGE_DIR/$name\""
done
echo "  3. Verify each staged file against the pin (sha256sum) before merging."
