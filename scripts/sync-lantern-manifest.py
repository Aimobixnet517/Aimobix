#!/usr/bin/env python3
"""Syncs engine/lantern-manifest.json with the latest upstream getlantern/lantern metadata."""
from __future__ import annotations

import hashlib
import json
import os
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

MANIFEST_PATH = Path(__file__).resolve().parent.parent / "engine" / "lantern-manifest.json"
UPSTREAM_REPO = "getlantern/lantern"


def gh_json(url: str) -> object:
    headers = {
        "User-Agent": "Aimobix-Engine-Sync/1.0",
        "Accept": "application/vnd.github+json",
    }
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def gh_text_from_contents(path: str) -> str:
    import base64

    data = gh_json(f"https://api.github.com/repos/{UPSTREAM_REPO}/contents/{path}")
    assert isinstance(data, dict)
    return base64.b64decode(data["content"]).decode("utf-8", errors="replace")


def compute_payload_sha256(payload: dict) -> str:
    clone = dict(payload)
    clone["checksumSha256"] = ""
    canonical = json.dumps(clone, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(canonical).hexdigest()


def main() -> int:
    manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
    previous_commit = manifest["engine"].get("upstreamCommit", "")

    commit_info = gh_json(f"https://api.github.com/repos/{UPSTREAM_REPO}/commits/main")
    assert isinstance(commit_info, dict)
    latest_sha = commit_info["sha"]
    latest_date = commit_info["commit"]["committer"]["date"]

    releases = gh_json(f"https://api.github.com/repos/{UPSTREAM_REPO}/releases?per_page=1")
    latest_tag = manifest["engine"].get("upstreamReleaseTag", "")
    latest_rel_date = manifest["engine"].get("upstreamReleaseDate", "")
    if isinstance(releases, list) and releases:
        latest_tag = releases[0].get("tag_name", latest_tag)
        latest_rel_date = releases[0].get("published_at", latest_rel_date)

    go_version = manifest["engine"].get("goVersion", "1.26.12")
    try:
        go_mod = gh_text_from_contents("go.mod")
        match = re.search(r"^go\s+([0-9]+\.[0-9]+(?:\.[0-9]+)?)", go_mod, re.MULTILINE)
        if match:
            go_version = match.group(1)
    except Exception as exc:
        print(f"Warning: could not read upstream go.mod: {exc}", file=sys.stderr)

    changed = latest_sha != previous_commit
    manifest["engine"]["upstreamCommit"] = latest_sha
    manifest["engine"]["upstreamCommitDate"] = latest_date
    manifest["engine"]["upstreamReleaseTag"] = latest_tag
    manifest["engine"]["upstreamReleaseDate"] = latest_rel_date
    manifest["engine"]["goVersion"] = go_version
    manifest["updatedAt"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    manifest["checksumSha256"] = compute_payload_sha256(manifest)

    MANIFEST_PATH.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Synced {UPSTREAM_REPO}: {latest_sha[:12]} ({latest_tag}), go {go_version}, changed={changed}")
    print(f"Manifest SHA-256: {manifest['checksumSha256']}")

    github_output = os.environ.get("GITHUB_OUTPUT")
    if github_output:
        with open(github_output, "a", encoding="utf-8") as fh:
            fh.write(f"changed={'true' if changed else 'false'}\n")
            fh.write(f"upstream_commit={latest_sha}\n")
            fh.write(f"upstream_tag={latest_tag}\n")
            fh.write(f"go_version={go_version}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
