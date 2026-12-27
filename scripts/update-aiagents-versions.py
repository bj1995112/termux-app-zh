#!/usr/bin/env python3
"""Regenerate app/src/main/assets/aiagents-versions.json (the bundled
offline version-history snapshot shown when a live fetch fails).

Uses exactly the same sources as AiAgentUtils.fetchVersionHistory:
- pi / dsh / opencode / claude / codex: npm registry "time" map,
  newest first (opencode skips 0.0.0-dev-* builds; codex keeps plain
  stable versions only — @openai/codex also publishes alpha builds
  and per-platform variants like 0.180.0-linux-arm64), npmmirror as
  fallback registry. Codex falls back to the GitHub releases list
  when npm yields nothing: unauthenticated api.github.com is rate
  limited (403) on many networks, which is why npm is primary.
- agy / hermes: GitHub releases list, drafts/prereleases skipped
  (hermes also skips canary tags).

Fail-soft by design, so CI can run it before building without ever
breaking a release: an agent whose fetch fails keeps its previous
bundled entries, and if nothing could be fetched at all the file is
left untouched and the script exits non-zero. The top-level
"generated" date only advances when every agent fetched fresh data;
if any entries were preserved from the previous snapshot, the
previous date is kept so the snapshot never claims to be fresher
than its stalest entries. No version is ever invented — entries
come only from the live sources above or from the previous
snapshot.

Usage: python3 scripts/update-aiagents-versions.py [--check]
  --check  fetch and print what would change, write nothing.
"""

import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TARGET = ROOT / "app" / "src" / "main" / "assets" / "aiagents-versions.json"
MAX_VERSIONS = 3
TIMEOUT = 30
VERSION_RE = re.compile(r"^\d+\.\d+\.\d+([-.+][0-9A-Za-z-.+]+)?$")

# npm filter modes, mirroring AiAgentUtils.NpmVersionFilter:
# "all" keeps prereleases (dsh ships alpha versions as its newest),
# "skip_dev" drops opencode's 0.0.0-dev-* builds, "stable_only"
# drops every version containing '-' (codex alpha/platform variants).
NPM_AGENTS = {
    "pi": ("@earendil-works/pi-coding-agent", "all"),
    "dsh": ("@deepseek-ai/dsh", "all"),
    "opencode": ("@opencode/cli", "skip_dev"),
    "codex": ("@openai%2Fcodex", "stable_only"),
    "claude": ("@anthropic-ai/claude-code", "all"),
}
GITHUB_AGENTS = {
    "agy": ("google-antigravity/antigravity-cli", False, False),
    "hermes": ("NousResearch/hermes-agent", False, True),
}
# Codex's GitHub fallback when npm yields nothing (repo, prefer_name,
# skip_canary), mirroring AiAgentUtils.fetchCodexHistory.
CODEX_GITHUB_FALLBACK = ("openai/codex", True, False)
# Order in the written file (matches the historical snapshot).
AGENT_ORDER = ["pi", "dsh", "opencode", "codex", "claude", "agy", "hermes"]


def fetch_json(url):
    request = urllib.request.Request(url, headers={
        "User-Agent": "termux-app-zh-aiagents/1.0",
        "Accept": "application/json",
    })
    with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
        return json.loads(response.read().decode("utf-8"))


def valid_version(version):
    version = (version or "").strip().lstrip("v")
    return version if VERSION_RE.match(version) else ""


def npm_version_accepted(version, mode):
    if mode == "skip_dev":
        return not version.startswith("0.0.0-dev")
    if mode == "stable_only":
        return "-" not in version
    return True


def npm_history(package, mode):
    last_error = None
    for registry in ("https://registry.npmjs.org/", "https://registry.npmmirror.com/"):
        try:
            data = fetch_json(registry + package)
            times = data.get("time") or {}
            dated = []
            for version, when in times.items():
                if version in ("created", "modified"):
                    continue
                if not npm_version_accepted(version, mode):
                    continue
                if valid_version(version) and when:
                    dated.append((valid_version(version), when))
            dated.sort(key=lambda item: item[1], reverse=True)
            entries = [{"version": v, "date": w[:10]}
                       for v, w in dated[:MAX_VERSIONS]]
            if entries:
                return entries
        except Exception as error:  # noqa: BLE001 - fail-soft per agent
            last_error = error
    raise RuntimeError(f"npm history failed for {package}: {last_error}")


def github_history(repo, prefer_name, skip_canary):
    releases = fetch_json(
        f"https://api.github.com/repos/{repo}/releases?per_page=20")
    dated = []
    for release in releases:
        if release.get("draft") or release.get("prerelease"):
            continue
        tag = (release.get("tag_name") or "").strip()
        if skip_canary and "canary" in tag.lower():
            continue
        version = ""
        if prefer_name:
            version = valid_version(release.get("name") or "")
        if not version:
            version = valid_version(tag.removeprefix("rust-v"))
        if version:
            dated.append((version, release.get("published_at") or ""))
    dated.sort(key=lambda item: item[1], reverse=True)
    entries = [{"version": v, "date": w[:10]} for v, w in dated[:MAX_VERSIONS]]
    if not entries:
        raise RuntimeError(f"no usable releases for {repo}")
    return entries


def main():
    check_only = "--check" in sys.argv[1:]
    previous = {}
    previous_generated = ""
    if TARGET.is_file():
        try:
            snapshot = json.loads(TARGET.read_text(encoding="utf-8"))
            previous = snapshot.get("history", {})
            previous_generated = snapshot.get("generated", "") or ""
        except Exception:  # noqa: BLE001 - a corrupt snapshot is rebuilt
            previous = {}

    history = {}
    fetched = 0
    for agent_id in AGENT_ORDER:
        try:
            if agent_id == "codex":
                package, mode = NPM_AGENTS[agent_id]
                try:
                    entries = npm_history(package, mode)
                except Exception:  # noqa: BLE001 - GitHub fallback
                    entries = github_history(*CODEX_GITHUB_FALLBACK)
            elif agent_id in NPM_AGENTS:
                package, mode = NPM_AGENTS[agent_id]
                entries = npm_history(package, mode)
            else:
                repo, prefer_name, skip_canary = GITHUB_AGENTS[agent_id]
                entries = github_history(repo, prefer_name, skip_canary)
            history[agent_id] = entries
            fetched += 1
            print(f"{agent_id}: {entries[0]['version']} ({entries[0]['date']})")
        except Exception as error:  # noqa: BLE001 - keep previous entries
            print(f"{agent_id}: fetch failed ({error}); keeping bundled entries",
                  file=sys.stderr)
            if previous.get(agent_id):
                history[agent_id] = previous[agent_id]

    if fetched == 0:
        print("nothing fetched; leaving the snapshot untouched", file=sys.stderr)
        return 1
    if check_only:
        print(f"--check: {fetched}/{len(AGENT_ORDER)} agents fetched, nothing written")
        return 0

    # Only claim a fresh snapshot when every agent really refreshed;
    # preserved entries keep the previous generated date.
    if fetched == len(AGENT_ORDER):
        generated = datetime.now(timezone.utc).strftime("%Y-%m-%d")
    else:
        generated = previous_generated
        print(f"only {fetched}/{len(AGENT_ORDER)} agents refreshed; "
              f"keeping generated date {generated or '(none)'}",
              file=sys.stderr)
    snapshot = {
        "generated": generated,
        "history": {agent_id: history[agent_id] for agent_id in AGENT_ORDER
                    if agent_id in history},
    }
    TARGET.write_text(json.dumps(snapshot, indent=2, ensure_ascii=False) + "\n",
                      encoding="utf-8")
    print(f"wrote {TARGET} ({fetched}/{len(AGENT_ORDER)} agents refreshed)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
