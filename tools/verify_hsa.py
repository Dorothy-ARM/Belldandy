"""Gate the Japanese implementation against the exact upstream commit, also after a merge."""
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
JAVA = "app/src/main/java/moe/antimony/hoshi/"
FEATURES = JAVA + "features/"
# Only integration points can differ. New upstream files are protected by default.
ADAPTERS = {JAVA + path + ".kt" for path in (
    "BuildCommit", "HoshiApplication", "MainActivity", "navigation/AppShell",
)} | {FEATURES + path + ".kt" for path in (
    "anki/AnkiRepository",
    "anki/AnkiSettingsRepository", "anki/AnkiView", "anki/AnkiViewModel",
    "dictionary/DictionarySearchIframe", "dictionary/DictionarySearchView",
    "dictionary/DictionarySearchViewModel", "dictionary/DictionarySettings", "dictionary/LookupPopupStack",
    "dictionary/ProcessTextLookupActivity", "dictionary/ProfilePopup",
    "reader/ReaderBehaviorView", "reader/ReaderChapterWebView", "reader/ReaderLookupPopupBridge",
    "reader/ReaderPageCounter", "reader/ReaderWebView", "sasayaki/SasayakiPlaybackController",
    "sasayaki/SasayakiPlayer", "sasayaki/SasayakiSheet", "sasayaki/SasayakiSheetState",
    "tts/TtsBookRepository", "tts/TtsPlaybackController", "tts/TtsViewModel",
    "update/AboutView", "update/UpdateDownloadManager", "update/UpdateScheduler",
)}
# Shared storage must keep the same DataStore instance and archive the language
# needed to classify deleted English books. Do not allow other changes here.
STORAGE = {
    FEATURES + "statistics/StatisticsSettings.kt": [
        ("private val Context.statisticsSettingsDataStore", "internal val Context.statisticsSettingsDataStore"),
    ],
    JAVA + "epub/BookRepository.kt": [
        ("old.epubRemoved != updated.epubRemoved\n",
         "old.epubRemoved != updated.epubRemoved ||\n            old.profileId != updated.profileId || old.bookLanguage != updated.bookLanguage\n"),
    ],
    JAVA + "epub/BookStatisticsStore.kt": [
        ("bookRoot.resolve(\"bookinfo.json\").readText()).characterCount }.getOrNull(),\n        )",
         "bookRoot.resolve(\"bookinfo.json\").readText()).characterCount }.getOrNull(),\n"
         "            bookLanguage = metadata.bookLanguage ?: previous.bookLanguage,\n"
         "            profileId = metadata.profileId ?: previous.profileId,\n        )"),
        ("seriesVolumeOverride = metadata.seriesVolumeOverride ?: previous.seriesVolumeOverride,\n        )",
         "seriesVolumeOverride = metadata.seriesVolumeOverride ?: previous.seriesVolumeOverride,\n"
         "            bookLanguage = metadata.bookLanguage ?: previous.bookLanguage,\n        )"),
    ],
}


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT).decode("utf8")


def source(path):
    return (ROOT / path).read_text(encoding="utf8")


def verify_resources_xml(upstream_xml: str, current_xml: str) -> None:
    """Ensure every upstream <string> and <plurals> resource (attributes, quantities, text) is untouched."""
    def parse_resources(xml_text: str) -> dict[tuple[str, str], str]:
        root = ET.fromstring(xml_text)
        items: dict[tuple[str, str], str] = {}
        for child in root:
            if child.tag not in ("string", "plurals"):
                continue
            name = child.attrib.get("name")
            if not name:
                continue
            items[(child.tag, name)] = ET.tostring(child, encoding="unicode").strip()
        return items

    upstream_items = parse_resources(upstream_xml)
    current_items = parse_resources(current_xml)
    missing_or_changed = [
        f"<{tag} name=\"{name}\">"
        for (tag, name), canonical in upstream_items.items()
        if current_items.get((tag, name)) != canonical
    ]
    if missing_or_changed:
        raise ValueError("Modified or removed upstream string/plurals resources:\n" + "\n".join(missing_or_changed))


def extract_patch_paths(patch_text: str) -> set[str]:
    """Collect every path referenced by a unified/git patch (adds, edits, deletes, renames, copies)."""
    paths: set[str] = set()
    for match in re.finditer(r"^diff --git a/(.+?) b/(.+)$", patch_text, re.M):
        paths.add(match.group(1))
        paths.add(match.group(2))
    for match in re.finditer(r"^(?:--- a/|\+\+\+ b/|rename from |rename to |copy from |copy to )(.+)$", patch_text, re.M):
        candidate = match.group(1).strip()
        if candidate != "/dev/null":
            paths.add(candidate)
    return paths


def verify_hoshidicts_patches(root: Path = ROOT) -> None:
    """Verify all native C++ patches only add English lookup/dispatch and never alter non-English sources."""
    english_only_patches = [
        ("patches/hoshidicts-english.patch", lambda p: p.startswith("src/language/en/")),
        ("patches/english-lookup.patch", lambda p: p == "src/language/en/lookup.cpp"),
    ]
    for rel_path, predicate in english_only_patches:
        patch_text = (root / rel_path).read_text(encoding="utf8")
        touched = extract_patch_paths(patch_text)
        if not touched:
            raise ValueError(f"{rel_path} has no patched files")
        non_en = sorted(p for p in touched if not predicate(p))
        if non_en:
            raise ValueError(f"{rel_path} touches non-English files:\n" + "\n".join(non_en))

    dispatch_patch = (root / "patches/lookup-dispatch.patch").read_text(encoding="utf8")
    dispatch_files = extract_patch_paths(dispatch_patch)
    if not dispatch_files:
        raise ValueError("patches/lookup-dispatch.patch has no patched files")
    allowed_dispatch = {"CMakeLists.txt", "include/hoshidicts/lookup.hpp", "src/lookup.cpp"}
    unexpected_dispatch = dispatch_files - allowed_dispatch
    if unexpected_dispatch:
        raise ValueError("patches/lookup-dispatch.patch touches unexpected files:\n" + "\n".join(sorted(unexpected_dispatch)))
    deleted_lines = [
        line for line in dispatch_patch.splitlines()
        if line.startswith("-") and not line.startswith("--- ")
    ]
    if deleted_lines:
        raise ValueError("patches/lookup-dispatch.patch must be purely additive and never delete existing lines")
    if '+  if (language_.id() == "en") {\n+    return lookup_english(' not in dispatch_patch:
        raise ValueError("patches/lookup-dispatch.patch must guard English lookup behind language_.id() == \"en\"")


def verify():
    ref = source("tools/hsa-base.txt").strip()
    if not re.fullmatch(r"[0-9a-f]{40}", ref):
        raise ValueError("Invalid upstream commit")
    git("merge-base", "--is-ancestor", ref, "HEAD")
    changed = git("diff", "--no-renames", "--ignore-submodules=dirty", "--name-only", ref, "--",
                  "app/src/main", "app/src/test/js/selection.test.mjs", "app/src/test/js/popup.test.mjs",
                  "third_party/hoshidicts-kotlin-bridge").splitlines()
    errors = []
    for path in changed:
        if path in ADAPTERS or path.startswith((FEATURES + "english/", "app/src/main/assets/english/")):
            continue
        if path in STORAGE:
            expected = git("show", ref + ":" + path)
            for old, new in STORAGE[path]:
                if expected.count(old) != 1:
                    raise ValueError("Review changed storage contract: " + path)
                expected = expected.replace(old, new)
            if source(path) == expected:
                continue
        if path in ("app/src/main/res/values/strings.xml", "app/src/main/res/values-zh-rCN/strings.xml"):
            verify_resources_xml(git("show", ref + ":" + path), source(path))
            continue
        errors.append(path)
    if errors:
        raise ValueError("Unexpected HSA differences:\n" + "\n".join(errors))
    verify_hoshidicts_patches(ROOT)
    # These unmodified HSA blocks are inside the shared queue and view model.
    for owner, start, end in [
        ("AnkiRepository", "        val payload = runCatching { AnkiMiningPayload.fromJson", "\n        added\n    }"),
        ("AnkiRepository", "            val selectedDeck = decks.firstOrNull", "\n            current.copy("),
        ("AnkiViewModel", "    val popupSettings: AnkiPopupSettings", "\n}"),
    ]:
        path = FEATURES + "anki/" + owner + ".kt"
        original = git("show", ref + ":" + path)
        begin = original.index(start)
        block = original[begin:original.index(end, begin) + len(end)]
        if source(path).count(block) != 1:
            raise ValueError("Changed original Anki path in " + owner)
    print("Verified HSA originals and shared storage contracts against", ref)


if __name__ == "__main__":
    verify()
