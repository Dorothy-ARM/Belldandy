#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
submodule_dir="${repo_root}/third_party/hoshidicts-kotlin-bridge/app/src/main/cpp/hoshidicts"
# Regenerate inside hoshidicts with git -c diff.suppressBlankEmpty=true diff HEAD
# so context-only blank lines do not add trailing spaces to the tracked patch.
patch_file="${repo_root}/patches/hoshidicts-english.patch"

if [[ ! -f "$patch_file" ]]; then
  echo "Missing patch file: $patch_file" >&2
  exit 1
fi

if [[ ! -d "$submodule_dir/.git" && ! -f "$submodule_dir/.git" ]]; then
  echo "hoshidicts submodule is not initialized at: $submodule_dir" >&2
  exit 1
fi

# Keep the original redirect traversal unchanged for Japanese. Generate the
# English implementation from this exact submodule revision before dispatch.
dispatch="$repo_root/patches/lookup-dispatch.patch"
overlay="$repo_root/patches/english-lookup.patch"
cd "$submodule_dir"
if git apply --reverse --check "$dispatch" 2>/dev/null; then
  git apply --reverse --check "$patch_file"
  test -f src/language/en/lookup.cpp
  exit 0
fi

git apply --check --whitespace=error "$dispatch"
git apply --check --whitespace=error "$patch_file"
test ! -e src/language/en/lookup.cpp
git diff --exit-code HEAD -- src/lookup.cpp
cp src/lookup.cpp src/language/en/lookup.cpp
git apply --whitespace=error "$overlay"
python3 - <<'PY'
from pathlib import Path

path = Path("src/language/en/lookup.cpp")
source = path.read_text(encoding="utf8")
assert source.count("Lookup::lookup(") == source.count("void Lookup::filter_by_pos(") == 1
source = source.split("void Lookup::filter_by_pos(")[0].rstrip() + "\n"
path.write_text(source.replace("Lookup::lookup(", "Lookup::lookup_english("), encoding="utf8")
PY
git apply --whitespace=error "$patch_file" "$dispatch"
echo "English lookup installed behind language dispatch."
