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

if git -C "$submodule_dir" apply --reverse --check "$patch_file" 2>/dev/null; then
  echo "hoshidicts English patch is already applied."
  exit 0
fi

git -C "$submodule_dir" apply --check --whitespace=error "$patch_file"
git -C "$submodule_dir" apply "$patch_file"
echo "Applied hoshidicts English patch successfully."
