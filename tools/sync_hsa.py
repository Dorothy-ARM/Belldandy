"""Plan a Belldandy update from the official HSA stable release only."""
import json
import os
import re
import subprocess
from pathlib import Path

from merge_english import merge_extensions

FORK = "Dorothy-ARM/Belldandy"
UPSTREAM = "HuangAntimony/Hoshi-Reader-Android"
CERT = "5815386cb0ba329b1c87ab16ac318e4bc652d49945571f6fb024a6610910fc36"
VERSION = r"(\d+)\.(\d+)\.(\d+)"


def latest(repo):
    result = subprocess.check_output(["gh", "api", f"repos/{repo}/releases/latest"])
    return json.loads(result)


def plan(source, current):
    for release in (source, current):
        if release["draft"] or release["prerelease"]:
            raise ValueError("Expected a published stable release")
    upstream = re.fullmatch("v" + VERSION, source["tag_name"])
    fork = re.fullmatch("en-v" + VERSION + r"(?:-([1-9]\d*))?", current["tag_name"])
    if not upstream or not fork:
        raise ValueError("Unexpected release tag")
    legacy = fork[4] is not None
    target = tuple(map(int, upstream.groups()))
    if legacy and target <= tuple(map(int, fork.groups()[:3])):
        return None
    previous = re.search(r"\bbuild (\d+)\)", current["body"])
    if not previous or CERT not in current["body"]:
        raise ValueError("Cannot verify previous build number and signing identity")
    code = int(previous[1]) + 1
    if legacy:
        major, minor, patch = target
        code = max(code, major * 10000 + minor * 100 + patch)
        release = "en-" + source["tag_name"] + "-1"
        name = source["tag_name"][1:] + "-en.1"
    else:
        # Belldandy versions advance independently of HSA starting with en-v1.0.0.
        name = f"{fork[1]}.{fork[2]}.{int(fork[3]) + 1}"
        release = "en-v" + name
    if not 1 <= code <= 2100000000:
        raise ValueError("Invalid Android versionCode")
    return {
        "tag": source["tag_name"],
        "release": release,
        "name": name,
        "code": str(code),
        "previous": current["tag_name"],
    }


def git(*args, **kwargs):
    return subprocess.run(["git", *args], check=True, text=True, **kwargs)


def sha(ref):
    return git("rev-parse", "--verify", ref + "^{commit}", stdout=subprocess.PIPE).stdout.strip()


def merge(tag, target):
    """Run in a disposable CI checkout. Only fork-owned automation may be retained automatically."""
    head = sha("HEAD")
    if subprocess.run(["git", "merge-base", "--is-ancestor", target, head]).returncode == 0:
        return head
    git("merge-base", head, target)
    try:
        git("merge", "--no-commit", "--no-ff", target)
    except subprocess.CalledProcessError as error:
        if error.returncode != 1:
            raise
    if sha("MERGE_HEAD") != target:
        raise RuntimeError("Unexpected merge target")
    # The fork owns its publishing and CI permissions. Never take upstream workflow edits.
    git("restore", "--source=HEAD", "--staged", "--worktree", "--", ".github/workflows", "tools/sync_hsa.py",
        "tools/merge_english.py", "tools/hsa-base.txt", "tools/verify_hsa.py")
    conflicts = git("diff", "--name-only", "--diff-filter=U", stdout=subprocess.PIPE).stdout
    if conflicts:
        raise RuntimeError("Resolve conflicts manually before updating main:\n" + conflicts)
    merge_extensions(target)
    git("diff", "--cached", "--check")
    git("commit", "-m", f"merge: track upstream HSA {tag}")
    return sha("HEAD")


def prepare():
    if os.environ["GITHUB_REPOSITORY"] != FORK or os.environ["GITHUB_REF"] != "refs/heads/main":
        raise RuntimeError("Only the fork's main branch can request updates")
    update = plan(latest(UPSTREAM), latest(FORK))
    if not update:
        print("Belldandy already includes the latest HSA stable version.")
        return
    if sha("HEAD") != os.environ["GITHUB_SHA"]:
        raise RuntimeError("Checkout moved")
    git("fetch", "--no-tags", f"https://github.com/{UPSTREAM}.git", "refs/tags/" + update["tag"])
    target = sha("FETCH_HEAD")
    # A Belldandy version no longer tells us which HSA commits are included.
    if subprocess.run(["git", "merge-base", "--is-ancestor", target, "HEAD"]).returncode == 0:
        print("Belldandy already includes the latest HSA stable version.")
        return
    git("fetch", "--no-tags", "origin", "refs/tags/" + update["previous"])
    git("merge-base", "--is-ancestor", sha("FETCH_HEAD"), "HEAD")
    candidate = merge(update["tag"], target)
    branch = "codex/sync-hsa-" + update["tag"] + "-" + os.environ["GITHUB_RUN_ID"] + "-" + os.environ["GITHUB_RUN_ATTEMPT"]
    git("push", "origin", f"{candidate}:refs/heads/{branch}")
    with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
        for key, value in dict(update, branch=branch, candidate=candidate, upstream=target).items():
            print(f"{key}={value}", file=output)


if __name__ == "__main__":
    prepare()
