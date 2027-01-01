#!/usr/bin/env python3
"""Generate and validate update.json from a verified signed release APK."""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import pathlib
import re
import sys


def parse_gradle_version(gradle_path: pathlib.Path) -> tuple[str, int]:
    text = gradle_path.read_text(encoding="utf-8")
    name_match = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    code_match = re.search(r'versionCode\s*=\s*(\d+)', text)
    if not name_match or not code_match:
        raise ValueError(f"Could not read versionName/versionCode from {gradle_path}")
    return name_match.group(1).strip(), int(code_match.group(1))


def compute_sha256(file_path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with file_path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest().lower()


def build_payload(
    version_name: str,
    version_code: int,
    apk_path: pathlib.Path,
    cert_fp: str,
    repo: str,
    published_at: str | None = None,
    release_tag: str | None = None,
) -> dict[str, object]:
    clean_version = version_name.strip().lstrip("vV")
    if not clean_version:
        raise ValueError("versionName must not be empty")
    if version_code <= 0:
        raise ValueError(f"versionCode must be positive, got {version_code}")
    if not apk_path.is_file():
        raise FileNotFoundError(f"APK file not found: {apk_path}")

    size = apk_path.stat().st_size
    if size <= 0:
        raise ValueError(f"APK file is empty: {apk_path}")

    sha256 = compute_sha256(apk_path)
    tag = (release_tag or f"v{clean_version}").strip()
    apk_url = f"https://github.com/{repo}/releases/download/{tag}/USB-Switcher-v{clean_version}.apk"
    timestamp = published_at or dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    payload: dict[str, object] = {
        "versionName": clean_version,
        "versionCode": int(version_code),
        "releaseTag": tag,
        "apkUrl": apk_url,
        "size": int(size),
        "sha256": sha256,
        "signingCertSha256": cert_fp.strip(),
        "publishedAt": timestamp,
    }
    validate_payload(payload)
    return payload


def validate_payload(payload: dict[str, object]) -> None:
    required = ("versionName", "versionCode", "releaseTag", "apkUrl", "size", "sha256", "publishedAt")
    missing = [key for key in required if key not in payload]
    if missing:
        raise ValueError(f"update.json missing required fields: {', '.join(missing)}")

    version_name = payload["versionName"]
    version_code = payload["versionCode"]
    release_tag = payload["releaseTag"]
    apk_url = payload["apkUrl"]
    size = payload["size"]
    sha256 = payload["sha256"]
    published_at = payload["publishedAt"]

    if not isinstance(version_name, str) or not version_name.strip():
        raise ValueError("versionName must be a non-empty string")
    if not isinstance(version_code, int) or isinstance(version_code, bool) or version_code <= 0:
        raise ValueError("versionCode must be a positive integer")
    if not isinstance(release_tag, str) or not release_tag.strip():
        raise ValueError("releaseTag must be a non-empty string")
    if not isinstance(apk_url, str) or not apk_url.startswith("https://"):
        raise ValueError("apkUrl must be an https:// URL")
    if not isinstance(size, int) or isinstance(size, bool) or size <= 0:
        raise ValueError("size must be a positive integer")
    if not isinstance(sha256, str) or not re.fullmatch(r"[0-9a-fA-F]{64}", sha256):
        raise ValueError("sha256 must be a 64-character hex string")
    if not isinstance(published_at, str) or not published_at.strip():
        raise ValueError("publishedAt must be a non-empty string")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Generate update.json for USB Switcher auto-updater.")
    parser.add_argument("--version-name", default=None, help="App versionName (defaults to app/build.gradle.kts)")
    parser.add_argument("--version-code", type=int, default=None, help="App versionCode (defaults to app/build.gradle.kts)")
    parser.add_argument("--gradle-file", default="app/build.gradle.kts", help="Path to app/build.gradle.kts")
    parser.add_argument("--apk", required=True, help="Path to the verified signed release APK")
    parser.add_argument("--cert-fp-file", default="app/release.keystore.sha256", help="Path to signing cert SHA-256 file")
    parser.add_argument("--repo", default="tohid2025-cell/Wifi-", help="GitHub owner/repo")
    parser.add_argument("--release-tag", default=None, help="Optional release tag override (default v<versionName>)")
    parser.add_argument("--published-at", default=None, help="Optional ISO-8601 UTC timestamp")
    parser.add_argument("--output", default="update.json", help="Output JSON file path")
    args = parser.parse_args(argv)

    version_name = args.version_name
    version_code = args.version_code
    if version_name is None or version_code is None:
        gradle_name, gradle_code = parse_gradle_version(pathlib.Path(args.gradle_file))
        if version_name is None:
            version_name = gradle_name
        if version_code is None:
            version_code = gradle_code

    cert_fp = ""
    cert_path = pathlib.Path(args.cert_fp_file)
    if cert_path.is_file():
        cert_fp = cert_path.read_text(encoding="utf-8").strip()

    payload = build_payload(
        version_name=version_name,
        version_code=version_code,
        apk_path=pathlib.Path(args.apk),
        cert_fp=cert_fp,
        repo=args.repo,
        published_at=args.published_at,
        release_tag=args.release_tag,
    )

    out_path = pathlib.Path(args.output)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    rendered = json.dumps(payload, indent=2) + "\n"
    out_path.write_text(rendered, encoding="utf-8")

    # Re-parse what was written to guarantee valid JSON and schema conformance.
    reloaded = json.loads(out_path.read_text(encoding="utf-8"))
    validate_payload(reloaded)
    print(f"Generated {out_path} for v{payload['versionName']} (code {payload['versionCode']}, {payload['size']} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
