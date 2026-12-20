"""Replay upstream changes into the English variants using the previous HSA tree as base."""
from pathlib import Path
import subprocess
import tempfile

FEATURES = "app/src/main/java/moe/antimony/hoshi/features/"
TEST = FEATURES.replace("/main/", "/test/")
WEB = "app/src/main/assets/hoshi-web/"
STATS = "moe.antimony.hoshi.features.statistics"
EN_STATS = "moe.antimony.hoshi.features.english.statistics"


def git(*args):
    return subprocess.check_output(["git", *args])


def destinations(path):
    for root in (FEATURES, TEST):
        if path.startswith(root + "statistics/") and path.endswith(".kt"):
            return [root + "english/" + path[len(root):]]
    if path.startswith(WEB) and path[len(WEB):] in (
        "shared/selection.js", "shared/selection-en.js", "popup/popup.css", "popup/popup.js",
    ):
        return ["app/src/main/assets/english/" + path[len(WEB):]]
    if path in ("app/src/test/js/selection.test.mjs", "app/src/test/js/popup.test.mjs"):
        return [str(Path(path).with_name("english-" + Path(path).name))]
    if path.startswith(FEATURES):
        feature = path[len(FEATURES):]
        if feature in ("anki/AnkiHandlebarEditor.kt", "anki/AnkiOperationErrorDialog.kt", "anki/AnkiFieldTemplates.kt", "anki/AnkiHandlebars.kt", "anki/AnkiModels.kt",
                       "dictionary/LookupPopupHtml.kt", "sasayaki/SasayakiMatcher.kt",
                       "sasayaki/SasayakiParser.kt", "sasayaki/SasayakiCueAudioRangeResolver.kt",
                       "sasayaki/SasayakiSubtitleMatchSection.kt"):
            folder, name = feature.split("/")
            prefix = "Profile" if name == "AnkiOperationErrorDialog.kt" else "English"
            return [FEATURES + "english/" + folder + "/" + prefix + name.replace("LookupPopupHtml", "PopupHtml")]
    return []


def read_version(ref, path):
    if not git("ls-tree", ref, "--", path):
        return None
    content = git("show", ref + ":" + path)
    if "/statistics/" in path:
        content = content.replace(STATS.encode(), EN_STATS.encode())
    return content


def merge_extensions(target):
    pin = Path("tools/hsa-base.txt")
    base = pin.read_text(encoding="ascii").strip()
    if target == base:
        return
    git("merge-base", "--is-ancestor", base, target)
    changes = git("diff", "--no-renames", "--name-only", "-z", base, target, "--", "app/src")
    for path in changes.decode().split("\0"):
        for destination in destinations(path):
            out = Path(destination)
            before = read_version(base, path)
            after = read_version(target, path)
            if after is None or out.is_symlink() or (before is None) == out.exists():
                raise RuntimeError("Review renamed, removed or overlapping extension: " + path)
            if before is None:
                out.parent.mkdir(parents=True, exist_ok=True)
                result = after
            else:
                with tempfile.TemporaryDirectory() as folder:
                    old = Path(folder, "base")
                    new = Path(folder, "upstream")
                    old.write_bytes(before)
                    new.write_bytes(after)
                    # -p never writes conflict markers into a candidate.
                    merged = subprocess.run(["git", "merge-file", "-p", str(out), str(old), str(new)],
                                            stdout=subprocess.PIPE)
                    if merged.returncode:
                        raise RuntimeError("Review English extension against " + path)
                    result = merged.stdout
            out.write_bytes(result)
            git("add", "--", destination)
            print("Applied HSA change to", destination)
    pin.write_bytes((target + "\n").encode("ascii"))
    git("add", "--", str(pin))
