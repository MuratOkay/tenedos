#!/usr/bin/env bash
# Verifies that every Java source lives in tr.bitforge.tenedos and matches its folder,
# and that no legacy lsrp naming survived the rename.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

fail=0

while IFS= read -r file; do
  package=$(sed -n 's/^package \([^;]*\);/\1/p' "$file" | head -1)
  expected=$(dirname "$file" | sed 's|.*/src/[^/]*/java/||; s|/|.|g')
  if [[ "$package" != "$expected" ]]; then
    echo "package/folder mismatch: $file declares '$package', expected '$expected'"
    fail=1
  fi
  if [[ "$package" != tr.bitforge.tenedos* ]]; then
    echo "package outside tr.bitforge.tenedos: $file declares '$package'"
    fail=1
  fi
done < <(find tenedos-core tenedos-server tenedos-demo -name '*.java' -not -path '*/target/*' | sort)

for stale in proxy-core proxy-server proxy-demo io; do
  if [[ -e "$stale" ]]; then
    echo "stale directory present: $stale"
    fail=1
  fi
done

if grep -ril 'lsrp' --exclude-dir=target --exclude-dir=.git --exclude='check-packages.sh' . >/dev/null 2>&1; then
  echo "legacy 'lsrp' reference found:"
  grep -ril 'lsrp' --exclude-dir=target --exclude-dir=.git --exclude='check-packages.sh' . | head
  fail=1
fi

if [[ "$fail" -eq 0 ]]; then
  echo "package check OK: all sources use tr.bitforge.tenedos and match their folders"
fi
exit "$fail"
