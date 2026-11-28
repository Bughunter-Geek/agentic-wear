#!/usr/bin/env python3
"""Build and check an unsigned Watch APK, then sign and verify those bytes."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
CERT = "bc70f367781d453b8dd22eb4daf5b735c291656a0d64137f974094aefdb6cda8"
PACKAGE = "io.github.sirbughunter.agenticwear"
SIMPLE = re.compile(r"[A-Za-z0-9._-]{1,40}")
STAMP = "assets/agentic-wear-update.json"


def build_environment():
    # Gradle, its plugins and all pre-signing helpers receive only build settings.
    allowed = {"HOME", "USER", "LOGNAME", "PATH", "TMPDIR", "LANG", "LC_ALL", "JAVA_HOME",
               "ANDROID_HOME", "ANDROID_SDK_ROOT", "GRADLE_USER_HOME", "AGENTIC_WEAR_PYTHON",
               "AGENTIC_WEAR_FIREBASE_CONFIG_FILE", "AGENTIC_WEAR_RELAY_URL",
               "AGENTIC_WEAR_PRIVATE_RELAY_URL", "AGENTIC_WEAR_UPDATE_MANIFEST_URL",
               "AGENTIC_WEAR_UPDATE_MANIFEST_FALLBACK_URL", "AGENTIC_WEAR_VERSION_CODE",
               "AGENTIC_WEAR_VERSION_NAME", "AGENTIC_WEAR_SOURCE_MANIFEST",
               "AGENTIC_WEAR_SOURCE_MANIFEST_SHA256", "AGENTIC_WEAR_FEEDBACK_URL"}
    env = {k: v for k, v in os.environ.items() if k in allowed}
    env.setdefault("JAVA_HOME", "/Applications/Android Studio.app/Contents/jbr/Contents/Home")
    env.setdefault("ANDROID_SDK_ROOT", env.get("ANDROID_HOME", str(Path.home() / "Library/Android/sdk")))
    return env


def check_signing_properties(env):
    # These files are readable by Gradle even if its signing configuration is disabled.
    # Decode Java property escapes and folded lines before comparing only their keys.
    def property_key(line):
        chars = []
        it = iter(line.lstrip())
        for char in it:
            if char in "=:" or char.isspace():
                break
            if char == "\\":
                char = next(it, "")
                if char == "u":
                    char = chr(int("".join(next(it, "") for _ in range(4)), 16))
            chars.append(char)
        return "".join(chars)
    for path in (ROOT / "local.properties", ROOT / "gradle.properties",
                 Path(env.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "gradle.properties"):
        if not path.is_file():
            continue
        pending = ""
        for line in path.read_text(encoding="latin-1").splitlines():
            if not pending and line.lstrip().startswith(("#", "!")):
                continue
            pending += line.lstrip() if pending else line
            if (len(pending) - len(pending.rstrip("\\"))) % 2:
                pending = pending[:-1]
                continue
            if property_key(pending).removeprefix("org.gradle.project.").startswith("ANDROID_RELEASE_"):
                raise ValueError("Move release signing settings out of Gradle-readable property files before building")
            pending = ""


def verify_bytes(apk, tools, env, stamp):
    with ZipFile(apk) as archive:
        matches = [entry for entry in archive.infolist() if entry.filename == STAMP]
        if len(matches) != 1 or matches[0].file_size > 2048:
            raise ValueError("Invalid or missing build capability")
        actual = json.loads(archive.read(matches[0]))
        if (actual != stamp or type(actual.get("schemaVersion")) is not int or
                type(actual.get("testerCapable")) is not bool):
            raise ValueError("Unexpected distribution capability")
    info = subprocess.check_output([str(tools / "aapt2"), "dump", "badging", str(apk)], env=env, text=True)
    match = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", info, re.M)
    if not match or match[1] != PACKAGE or int(match[2]) <= 0 or not SIMPLE.fullmatch(match[3]):
        raise ValueError("Unexpected APK package or version")
    return int(match[2]), match[3]


def sign(apk, signed, tools, env, password_file=None):
    # Obtain any password only after Gradle has exited. apksigner alone receives it, via stdin.
    key = os.environ.get("ANDROID_RELEASE_STORE_FILE") or os.environ.get("AGENTIC_WEAR_SIGNING_KEYSTORE") or str(Path.home() / "Library/Application Support/Agentic Wear/release.jks")
    if not Path(key).is_file():
        raise RuntimeError("Existing release keystore is unavailable")
    if password_file is not None:
        # Only the signer opens the one-use file. No Gradle task inherits its contents.
        password = password_file.read_text(encoding="utf-8").rstrip("\r\n")
    else:
        password = os.environ.get("ANDROID_RELEASE_STORE_PASSWORD")
    if password is None:
        lookup = subprocess.run(["/usr/bin/security", "find-generic-password", "-w", "-s",
                                 "io.github.sirbughunter.agenticwear.release-signing", "-a", "release-key"],
                                env=env, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True)
        password = lookup.stdout.decode().rstrip("\r\n")
    key_password = os.environ.get("ANDROID_RELEASE_KEY_PASSWORD", password)
    if not password or not key_password or any(c in password + key_password for c in "\r\n"):
        raise ValueError("Invalid signing credential")
    subprocess.run([str(tools / "apksigner"), "sign", "--ks", key, "--ks-key-alias",
                    os.environ.get("ANDROID_RELEASE_KEY_ALIAS", "agentic-wear"),
                    "--ks-pass", "stdin", "--key-pass", "stdin", "--out", str(signed), str(apk)],
                   input=(password + "\n" + key_password + "\n").encode(), env=env, check=True)
    certs = subprocess.check_output([str(tools / "apksigner"), "verify", "--print-certs", str(signed)], env=env, text=True)
    if re.findall(r"certificate SHA-256 digest: ([a-f0-9]{64})", certs) != [CERT]:
        raise RuntimeError("APK signer differs from the production identity")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--signing-password-file", type=Path, help="Read a private password file after Gradle completes")
    parser.add_argument("--version-code", type=int)
    parser.add_argument("--version-name")
    parser.add_argument("--public-only", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--prepare-dist", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--comparison-after-private", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--tester-track", choices=["public", "private"])
    args = parser.parse_args()
    if args.prepare_dist and not args.public_only:
        parser.error("Public dist requires public-only distribution")
    if args.comparison_after_private and (not args.public_only or args.prepare_dist):
        parser.error("Comparison shortcut applies only to local public-only builds paired with a private release")
    if not args.prepare_dist and (args.version_code is None or not args.version_name):
        parser.error("Specify both --version-code and --version-name")
    if args.version_code is not None and args.version_code <= 0 or args.version_name and not SIMPLE.fullmatch(args.version_name):
        parser.error("Invalid version")
    if args.public_only and (args.tester_track or "private" in (args.version_name or "").lower()):
        parser.error("Invalid public release settings")

    env = build_environment()
    check_signing_properties(env)
    track = "public" if args.public_only else args.tester_track or "private"
    distribution = "public" if args.public_only else "private"
    if args.version_code is not None:
        env["AGENTIC_WEAR_VERSION_CODE"] = str(args.version_code)
    if args.version_name:
        env["AGENTIC_WEAR_VERSION_NAME"] = args.version_name
    version = env.get("AGENTIC_WEAR_VERSION_NAME", "")
    public_channel = "Beta" if re.search(r"-beta(?:[.-][0-9]+)?$", version, re.IGNORECASE) else "Alpha"
    env.update(AGENTIC_WEAR_RELEASE_CHANNEL=public_channel if args.public_only else "Private",
               AGENTIC_WEAR_PRIVATE_UPDATES_ONLY="false" if args.public_only else "true",
               AGENTIC_WEAR_TESTER_TRACK=track, AGENTIC_WEAR_LIVE_VOICE_RUNTIME="true",
               AGENTIC_WEAR_LIVE_VOICE_ABI="armeabi-v7a,arm64-v8a", AGENTIC_WEAR_LIVE_VOICE_RESOURCE_LANGUAGES="en,de")
    if args.prepare_dist:
        bridge_root = ROOT if (ROOT / "bridge/scripts/check-receiver-package.mjs").is_file() else ROOT.parent
        subprocess.run(["node", str(bridge_root / "bridge/scripts/check-receiver-package.mjs")], cwd=bridge_root, env=env, check=True)
    log_dir = ROOT / "build/private-release"
    log_dir.mkdir(parents=True, exist_ok=True)
    log_path = log_dir / f"{args.version_code or 'public'}.log"
    gradle_tasks = (
        [":wear:assembleRelease", "-x", ":wear:lintVitalRelease",
         ":wear:testReleaseUnitTest", "--tests", "io.github.sirbughunter.agenticwear.data.RelayEndpointPreferencesTest"]
        if args.comparison_after_private
        else [":wear:testReleaseUnitTest", ":wear:assembleRelease", ":wear:lintRelease"]
    )
    with log_path.open("w") as log:
        result = subprocess.run(["./gradlew", "--offline", *gradle_tasks, "--daemon",
                                 "-Dorg.gradle.workers.max=4", "-Dorg.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8",
                                 "-Pandroid.experimental.runLintInProcess=true",
                                 "-PAGENTIC_WEAR_EXTERNAL_SIGNING=true",
                                 "-PAGENTIC_WEAR_UPDATE_DISTRIBUTION=" + distribution,
                                 "-PAGENTIC_WEAR_TESTER_TRACK=" + track, "--console=plain"],
                                cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
    if result.returncode:
        raise SystemExit(f"Unsigned Watch build failed. See {log_path}")
    release_dir = ROOT / "wear/build/outputs/apk/release"
    metadata = json.loads((release_dir / "output-metadata.json").read_text())["elements"]
    if len(metadata) != 1 or metadata[0].get("outputFile") != "wear-release-unsigned.apk":
        raise RuntimeError("Gradle must produce exactly one unsigned release APK")
    sdk = Path(env["ANDROID_SDK_ROOT"])
    versions = [d for d in (sdk / "build-tools").iterdir() if re.fullmatch(r"\d+(?:\.\d+)+", d.name)]
    tools = max(versions, key=lambda d: tuple(map(int, d.name.split("."))))
    stamp = {"schemaVersion": 1, "testerCapable": not args.public_only, "track": track}
    with tempfile.TemporaryDirectory(prefix="watch-sign-") as work:
        unsigned, signed = Path(work) / "unsigned.apk", Path(work) / "signed.apk"
        shutil.copyfile(release_dir / "wear-release-unsigned.apk", unsigned)
        code, name = verify_bytes(unsigned, tools, env, stamp)
        if (args.version_code is not None and code != args.version_code or args.version_name and name != args.version_name
                or args.public_only and "private" in name.lower()):
            raise ValueError("Built APK version differs from requested distribution")
        kind = "public-distribution" if args.public_only else "tester-" + track
        dest = ROOT / "dist" if args.prepare_dist else ROOT / "build/watch-artifacts" / f"{code}-{kind}"
        if dest.exists() and not args.prepare_dist:
            raise FileExistsError(dest)
        tag = os.environ.get("AGENTIC_WEAR_RELEASE_TAG", "v" + name)
        if args.prepare_dist and not re.fullmatch(r"[A-Za-z0-9._-]+", tag):
            raise ValueError("Invalid public release tag")
        sign(unsigned, signed, tools, env, args.signing_password_file)
        if verify_bytes(signed, tools, env, stamp) != (code, name):
            raise ValueError("Signed APK identity changed")
        dest.mkdir(parents=True, exist_ok=args.prepare_dist)
        target = dest / "agentic-wear.apk"
        shutil.copyfile(signed, target)
        manifest = {"versionCode": code, "versionName": name, "sha256": hashlib.sha256(signed.read_bytes()).hexdigest(),
                    "apkSize": signed.stat().st_size}
        if args.prepare_dist:
            manifest["apkUrl"] = f"https://github.com/Bughunter-Geek/agentic-wear/releases/download/{tag}/agentic-wear.apk"
        else:
            (dest / "artifact-capability.json").write_text(json.dumps(stamp, indent=2) + "\n")
        (dest / "update.json").write_text(json.dumps(manifest, indent=2) + "\n")
        print(f"Verified signed APK {target}")


if __name__ == "__main__":
    main()
