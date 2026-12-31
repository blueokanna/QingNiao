"""Create backward-compatible update metadata for signed Android APKs.

Uses Android SDK apkanalyzer/apksigner; no third-party Python packages required.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
import zipfile


APK_NAME = "qingniao-release.apk"
PACKAGE_NAME = "com.blue.qingniao"
ANDROID = "{http://schemas.android.com/apk/res/android}"
MAX_VERSION_CODE = 2_100_000_000  # Current Flutter/Android versionCode contract.
MAX_APK_SIZE = 256 * 1024 * 1024  # Matches the app updater's download limit.
ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
VARIANTS = {"armeabi-v7a": "qingniao-armv7.apk", "arm64-v8a": "qingniao-armv8.apk"}
VERSION_PATTERN = r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"


def read_version(pubspec: Path, tag: str | None = None) -> tuple[str, int]:
    values = re.findall(r"^version:\s*([^#\r\n]+)", pubspec.read_text(encoding="utf-8-sig"), re.M)
    if len(values) != 1:
        raise ValueError("pubspec must contain exactly one top-level version")
    value = values[0].strip()
    if value[:1] in ("'", '"') and value[-1:] == value[:1]:
        value = value[1:-1]
    if not re.fullmatch(VERSION_PATTERN + r"\+[1-9][0-9]*", value):
        raise ValueError("Production version must be stable major.minor.patch+positiveBuildNumber")
    name, code_text = value.split("+")
    code = int(code_text)
    if code > MAX_VERSION_CODE:
        raise ValueError("versionCode must be in the supported Android range 1..2100000000")
    if tag is not None and tag != f"v{name}":
        raise ValueError(f"Release tag must be v{name}, got {tag!r}")
    return name, code


def android_version_code(pubspec: Path, build: int) -> int:
    properties = pubspec.parent / "android/gradle.properties"
    # Older source tags used Flutter's build number directly.
    if not properties.exists():
        return build
    text = properties.read_text(encoding="utf-8")
    values = re.findall(r"^qingniao\.versionCode[ \t]*=([^\r\n]*)", text, re.M)
    if not values and "qingniao.versionCode" not in text:
        return build
    if len(values) != 1 or not re.fullmatch(r"[1-9][0-9]*", values[0].strip()):
        raise ValueError("Expected one positive qingniao.versionCode in android/gradle.properties")
    code = int(values[0])
    if code > MAX_VERSION_CODE:
        raise ValueError("Android versionCode exceeds the supported range")
    return code


def check_upgrade(previous: dict, name: str, code: int) -> None:
    old_name, old_code = previous.get("versionName"), previous.get("versionCode")
    if (not isinstance(old_name, str) or not re.fullmatch(VERSION_PATTERN, old_name)
            or type(old_code) is not int or not 0 < old_code < code
            or tuple(map(int, name.split('.'))) < tuple(map(int, old_name.split('.')))):
        raise ValueError("Release must upgrade the published version with a higher Android versionCode")


def check_project(root: Path, version: str) -> None:
    import tomllib
    for relative in ("rust/Cargo.toml", "server-rs/Cargo.toml"):
        package = tomllib.loads((root / relative).read_text(encoding="utf-8"))["package"]
        if package["version"] != version:
            raise ValueError(f"{relative} version must match Flutter {version}")
    plugin = (root / "rust_builder/pubspec.yaml").read_text(encoding="utf-8")
    if re.findall(r"^version: +([^\r\n]+)", plugin, re.M) != [version]:
        raise ValueError(f"Rust plugin version must match Flutter {version}")
    properties = (root / "android/gradle.properties").read_text(encoding="utf-8")
    if not re.search(r"^qingniao\.versionCode=", properties, re.M):
        raise ValueError("Missing independent Android versionCode")


def inspect_manifest(xml: str, name: str, code: int) -> None:
    try:
        root = ET.fromstring(xml)
    except ET.ParseError as error:
        raise ValueError(f"Cannot parse APK manifest: {error}") from error
    if root.tag != "manifest" or root.get("package") != PACKAGE_NAME:
        raise ValueError(f"APK package must be {PACKAGE_NAME}")
    if root.get("split") is not None or root.get(ANDROID + "isFeatureSplit") not in (None, "false"):
        raise ValueError("Split APK cannot be the universal release APK")
    applications = root.findall("application")
    if len(applications) != 1:
        raise ValueError("APK must have exactly one application")
    for attribute in ("debuggable", "testOnly"):
        if applications[0].get(ANDROID + attribute) not in (None, "false", "0"):
            raise ValueError(f"Production APK must not be {attribute}")
    if root.get(ANDROID + "versionName") != name:
        raise ValueError("APK versionName does not match pubspec/tag")
    minor_text = root.get(ANDROID + "versionCode", "")
    major_text = root.get(ANDROID + "versionCodeMajor", "0")
    if not re.fullmatch(r"[0-9]+", minor_text) or not re.fullmatch(r"[0-9]+", major_text):
        raise ValueError("APK version code components must be unsigned integers")
    minor, major = int(minor_text), int(major_text)
    if major != 0 or not 0 < minor <= MAX_VERSION_CODE:
        raise ValueError("APK versionCode must be in 1..2100000000 without versionCodeMajor")
    if minor != code:
        raise ValueError(f"APK versionCode {minor} does not match Android versionCode {code}")


def inspect_signature(report: str, expected_certificate: str) -> None:
    expected = expected_certificate.strip().lower().replace(":", "")
    if not re.fullmatch(r"[0-9a-f]{64}", expected):
        raise ValueError("QINGNIAO_SIGNING_CERT_SHA256 must be the production certificate SHA-256 fingerprint")
    if re.search(r"Android\s+Debug", report, re.I):
        raise ValueError("Android Debug certificate is forbidden for production updates")
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$", report, re.M)
    if len(digests) != 1 or digests[0].lower() != expected:
        raise ValueError("APK must have exactly one signer matching the pinned production certificate")
    if not re.search(r"^Verified using v(?:2|3|3\.1) scheme .*: true\s*$", report, re.M):
        raise ValueError("APK requires a verified v2 or v3 signature")


def create_metadata(apk: Path, name: str, code: int, manifest: str,
                    signature: str, certificate: str, abi: str | None = None) -> dict:
    expected_name = APK_NAME if abi is None else VARIANTS[abi]
    expected_abis = ABIS if abi is None else (abi,)
    if apk.name != expected_name:
        raise ValueError(f"Release APK must be named {expected_name}")
    size = apk.stat().st_size
    if size <= 0:
        raise ValueError("Release APK is empty")
    if size > MAX_APK_SIZE:
        raise ValueError("Release APK exceeds the updater's 256 MiB download limit")
    inspect_manifest(manifest, name, code)
    inspect_signature(signature, certificate)
    try:
        with zipfile.ZipFile(apk) as archive:
            entries = archive.namelist()
            if len(entries) != len(set(entries)):
                raise ValueError("APK contains duplicate ZIP entries")
            for arch in expected_abis:
                for library in ("libapp.so", "libflutter.so", "librust_lib_qingniao.so"):
                    entry = f"lib/{arch}/{library}"
                    if entry not in entries or archive.getinfo(entry).file_size == 0:
                        raise ValueError(f"{abi or 'Universal'} APK is missing {entry}")
            actual = {p.split('/')[1] for p in entries if p.startswith('lib/') and p.endswith('.so')}
            if actual != set(expected_abis):
                raise ValueError(f"Unexpected native ABIs in {apk.name}: {sorted(actual)}")
    except zipfile.BadZipFile as error:
        raise ValueError("Release APK is not a valid ZIP archive") from error
    with apk.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    entry = {"apkName": expected_name, "sha256": digest, "size": size}
    if abi is not None:
        return entry
    return {"schemaVersion": 1, "versionName": name, "versionCode": code, **entry}


def run_tool(arguments: list[str]) -> str:
    result = subprocess.run(arguments, capture_output=True, text=True, encoding="utf-8",
                            errors="replace", check=False, timeout=120)
    if result.returncode:
        raise ValueError(f"{Path(arguments[0]).name} failed ({result.returncode}): {result.stderr.strip()}")
    return result.stdout


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)
    version = subparsers.add_parser("version", help="Validate pubspec/tag before building")
    version.add_argument("--pubspec", type=Path, default=Path("pubspec.yaml"))
    version.add_argument("--tag")
    version.add_argument("--github-output", type=Path)
    version.add_argument("--previous-update", type=Path)
    version.add_argument("--check-project", action="store_true")
    create = subparsers.add_parser("create", help="Verify APK and write update.json")
    create.add_argument("--pubspec", type=Path, default=Path("pubspec.yaml"))
    create.add_argument("--tag", required=True)
    create.add_argument("--apk", type=Path, required=True)
    create.add_argument("--armv7", type=Path)
    create.add_argument("--armv8", type=Path)
    create.add_argument("--apkanalyzer", required=True)
    create.add_argument("--apksigner", required=True)
    create.add_argument("--output", type=Path, required=True)
    create.add_argument("--signature-report", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "create":
            inputs = {p.resolve() for p in (args.apk, args.armv7, args.armv8, args.pubspec) if p}
            if args.output.resolve() in inputs:
                raise ValueError("Metadata output must not overwrite APK or pubspec")
            # A failed check must not leave an earlier update manifest behind.
            args.output.unlink(missing_ok=True)
        name, build = read_version(args.pubspec, args.tag)
        code = android_version_code(args.pubspec, build)
        if args.command == "version":
            if args.check_project:
                check_project(args.pubspec.parent, name)
            if args.previous_update:
                check_upgrade(json.loads(args.previous_update.read_text(encoding="utf-8")), name, code)
            if args.github_output:
                with args.github_output.open("a", encoding="utf-8", newline="\n") as output:
                    output.write(f"version_name={name}\nbuild_number={build}\nversion_code={code}\nrelease_tag=v{name}\n")
            print(f"Verified Flutter {name}+{build}, Android versionCode {code} (release tag v{name})")
            return
        if bool(args.armv7) != bool(args.armv8):
            raise ValueError("Supply both ARMv7 and ARMv8 APKs together")
        reports = {}

        def inspect(apk, abi=None):
            manifest = run_tool([args.apkanalyzer, "manifest", "print", str(apk)])
            signature = run_tool([args.apksigner, "verify", "--verbose", "--print-certs", str(apk)])
            if args.signature_report:
                report = args.signature_report
                if abi:
                    report = report.with_stem(report.stem + '-' + apk.stem.removeprefix('qingniao-'))
                if report.resolve() in inputs | {args.output.resolve()}:
                    raise ValueError("Signature report must not overwrite APK, pubspec or metadata")
                reports[report] = signature
            return create_metadata(apk, name, code, manifest, signature,
                                   os.environ.get("QINGNIAO_SIGNING_CERT_SHA256", ""), abi)

        metadata = inspect(args.apk)
        if args.armv7:
            metadata["buildNumber"] = build
            metadata["variants"] = {"armeabi-v7a": inspect(args.armv7, "armeabi-v7a"),
                                    "arm64-v8a": inspect(args.armv8, "arm64-v8a")}
        args.output.parent.mkdir(parents=True, exist_ok=True)
        for report, signature in reports.items():
            report.write_text(signature, encoding="utf-8")
        args.output.write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(f"Verified {1 + len(metadata.get('variants', {}))} production APK(s) {name}+{build} ({code}); wrote {args.output}")
    except (ValueError, OSError, subprocess.TimeoutExpired) as error:
        parser.exit(1, f"Release metadata verification failed: {error}\n")


if __name__ == "__main__":
    main()
