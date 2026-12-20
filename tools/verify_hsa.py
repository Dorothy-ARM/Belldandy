"""Gate the Japanese implementation against the exact upstream commit, also after a merge."""
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
JAVA = "app/src/main/java/moe/antimony/hoshi/"
FEATURES = JAVA + "features/"
# Only integration points can differ. New upstream files are protected by default.
ADAPTERS = {JAVA + path + ".kt" for path in (
    "BuildCommit", "HoshiApplication", "MainActivity", "navigation/AppShell",
)} | {FEATURES + path + ".kt" for path in (
    "anki/AnkiHandlebarEditor", "anki/AnkiOperationErrorDialog", "anki/AnkiRepository",
    "anki/AnkiSettingsRepository", "anki/AnkiView", "anki/AnkiViewModel",
    "dictionary/DictionarySearchIframe", "dictionary/DictionarySearchView",
    "dictionary/DictionarySearchViewModel", "dictionary/DictionarySettings", "dictionary/LookupPopupStack",
    "dictionary/ProcessTextLookupActivity", "dictionary/ProfilePopup",
    "reader/ReaderBehaviorView", "reader/ReaderChapterWebView", "reader/ReaderLookupPopupBridge",
    "reader/ReaderPageCounter", "reader/ReaderWebView", "sasayaki/SasayakiPlaybackController",
    "sasayaki/SasayakiPlayer", "sasayaki/SasayakiSheet", "sasayaki/SasayakiSheetState",
    "update/AboutView", "update/DownloadedUpdatePrompt", "update/GitHubPreviewRepository",
    "update/GitHubReleaseUpdateRepository", "update/UpdateApkCleanup", "update/UpdateCheckService",
    "update/UpdateDownloadManager", "update/UpdateScheduler",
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
            upstream = git("show", ref + ":" + path)
            entries = dict(re.findall(r'<string name="([^"]+)"[^>]*>(.*?)</string>', source(path), re.S))
            if all(entries.get(k) == v for k, v in re.findall(r'<string name="([^"]+)"[^>]*>(.*?)</string>', upstream, re.S)):
                continue
        errors.append(path)
    if errors:
        raise ValueError("Unexpected HSA differences:\n" + "\n".join(errors))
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
