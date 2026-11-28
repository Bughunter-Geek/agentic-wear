#!/usr/bin/env python3
"""Build a reproducible, public-safe Agentic Wear Mac companion ZIP without mutating --source."""
from __future__ import annotations
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

PLACEHOLDER_USERS = {
    "example", "you", "YOU", "USER", "user", "username",
    "runner", "Shared", "private", "me", "YOUR_NAME",
}
PLACEHOLDER_ZROK = re.compile(r"^(?:your-[a-z-]+|example|name|<[^>]+>)$", re.IGNORECASE)
PERSONAL_HOME_RE = re.compile(r"/(?:Users|home)/([A-Za-z0-9._-]+)/")
ZROK_HOST_RE = re.compile(r"\b([a-z0-9-]+)\.shares?\.zrok\.io\b", re.IGNORECASE)
PRIVATE_KEY_RE = re.compile(r"-----BEGIN (?:RSA |EC )?PRIVATE KEY-----(?:\\n|\s)+[A-Za-z0-9+/=]{40,}")
HARDCODED_DOT_URL_RE = re.compile(
    r"/dots/[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32}",
    re.IGNORECASE,
)

FORBIDDEN_BASENAMES = {
    "regression-ledger.md",
    "feature-status.md",
    "phonon-test.md",
    ".env",
    ".env.local",
    "settings.json",
    "google-services.json",
    "local.properties",
    ".DS_Store",
}
FORBIDDEN_SUFFIXES = {".jks", ".keystore", ".p12", ".pfx", ".pem", ".key"}
FORBIDDEN_SEGMENTS = {"deliverables", "node_modules", ".git", ".gradle", ".kotlin", "__pycache__", ".venv"}

ALLOWED_PUBLIC_DOCS = (
    "FAQ.md",
    "alpha-preview-status.md",
    "alpha-testing.md",
    "architecture.md",
    "cloud-native-voice.md",
    "cloud-voice-companion.md",
    "distribution.md",
    "mac-package-setup.md",
    "phonon-setup.md",
    "protocol.md",
    "read-aloud.md",
    "receiver-provenance.md",
    "self-hosted-setup.md",
    "testing.md",
)

ROOT_PUBLIC_FILES = ("README.md", "CHANGELOG.md", "LICENSE", "PRIVACY.md", "SECURITY.md", ".env.example")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    return sha256_bytes(path.read_bytes())


def extract_hook_version(voice_hook_path: Path) -> str:
    match = re.search(r"HOOK_VERSION\s*=\s*['\"]([^'\"]+)['\"]", voice_hook_path.read_text(encoding="utf-8"))
    if not match:
        raise ValueError(f"Could not find HOOK_VERSION in {voice_hook_path}")
    return match.group(1)


def scan_public_tree(root: Path) -> list[str]:
    """Return a list of public-safety violations found anywhere under root."""
    problems: list[str] = []
    root = root.resolve()
    for path in sorted(root.rglob("*")):
        rel = path.relative_to(root).as_posix()
        if path.is_symlink():
            problems.append(f"{rel}: symbolic link is not allowed in companion package")
            continue
        if not path.is_file():
            continue
        parts = rel.split("/")
        if any(seg in FORBIDDEN_SEGMENTS for seg in parts[:-1]):
            problems.append(f"{rel}: forbidden directory segment")
            continue
        if path.name in FORBIDDEN_BASENAMES or rel == "browser-receiver/host":
            problems.append(f"{rel}: forbidden internal or host-specific file")
            continue
        if path.suffix.lower() in FORBIDDEN_SUFFIXES:
            problems.append(f"{rel}: forbidden credential file extension")
            continue
        try:
            raw = path.read_bytes()
        except OSError as exc:
            problems.append(f"{rel}: unreadable file ({exc})")
            continue
        if b"\x00" in raw:
            continue
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError:
            continue
        for lineno, line in enumerate(text.splitlines(), start=1):
            for m in PERSONAL_HOME_RE.finditer(line):
                if m.group(1) not in PLACEHOLDER_USERS:
                    problems.append(f"{rel}:{lineno}: personal home path (/Users|home/{m.group(1)}/)")
                    break
            for m in ZROK_HOST_RE.finditer(line):
                if not PLACEHOLDER_ZROK.match(m.group(1)):
                    problems.append(f"{rel}:{lineno}: concrete tunnel address")
                    break
            if PRIVATE_KEY_RE.search(line):
                problems.append(f"{rel}:{lineno}: private key material")
            if HARDCODED_DOT_URL_RE.search(line):
                problems.append(f"{rel}:{lineno}: hardcoded personal Dot URL")
    return problems


def build_third_party_notices(bridge_dir: Path, version: str) -> str:
    lock_data = json.loads((bridge_dir / "package-lock.json").read_text(encoding="utf-8"))
    packages = lock_data.get("packages", {})
    sections = [
        f"Agentic Wear Mac companion / Receiver {version}\n\n"
        "Dependency source and license notices are included below. "
        "Platform account and distribution terms are separate from these code licenses.\n"
    ]
    found_prod = False
    for pkg_key in sorted(packages):
        if not pkg_key.startswith("node_modules/"):
            continue
        meta = packages[pkg_key]
        if meta.get("dev"):
            continue
        found_prod = True
        pkg_name = pkg_key.removeprefix("node_modules/")
        pkg_ver = meta.get("version", "unknown")
        license_file = bridge_dir / pkg_key / "LICENSE"
        if not license_file.is_file():
            raise FileNotFoundError(f"Missing LICENSE file for production dependency {pkg_name} at {license_file}")
        sections.append(f"\n--- {pkg_name} {pkg_ver} ---\n{license_file.read_text(encoding='utf-8').strip()}\n")
    if not found_prod:
        raise RuntimeError("No production dependencies found in bridge/package-lock.json")
    return "\n".join(sections)


def build_receiver_third_party_notices(bridge_dir: Path) -> str:
    zod_license = bridge_dir / "node_modules/zod/LICENSE"
    if not zod_license.is_file():
        raise FileNotFoundError(f"Missing zod LICENSE at {zod_license}")
    return (
        "Zod is included in the bundled native messaging helper.\n\n"
        + zod_license.read_text(encoding="utf-8").strip()
        + "\n"
    )


def copy_clean_tree(src: Path, dst: Path, *, exclude_dirs=(), exclude_names=()) -> None:
    dst.mkdir(parents=True, exist_ok=True)
    for entry in sorted(src.iterdir()):
        if entry.is_symlink():
            raise RuntimeError(f"Unexpected symlink in source tree: {entry}")
        if entry.is_dir():
            if entry.name in exclude_dirs or entry.name in FORBIDDEN_SEGMENTS:
                continue
            copy_clean_tree(entry, dst / entry.name, exclude_dirs=exclude_dirs, exclude_names=exclude_names)
        elif entry.is_file():
            if entry.name in exclude_names or entry.name in FORBIDDEN_BASENAMES:
                continue
            shutil.copy2(entry, dst / entry.name)


def compile_bridge_into_stage(source_bridge: Path, staged_bridge: Path) -> None:
    tsc_bin = source_bridge / "node_modules/typescript/bin/tsc"
    if not tsc_bin.is_file():
        raise FileNotFoundError(f"TypeScript compiler missing at {tsc_bin}; run npm ci in bridge/ first")
    dist_dir = staged_bridge / "dist"
    subprocess.run(
        ["node", str(tsc_bin), "-p", str(source_bridge / "tsconfig.json"), "--outDir", str(dist_dir)],
        cwd=source_bridge,
        check=True,
    )


def bundle_native_host_in_stage(source_bridge: Path, staged_root: Path) -> None:
    source_node_modules = (source_bridge / "node_modules").resolve()
    esbuild_entry = source_node_modules / "esbuild/lib/main.js"
    if not esbuild_entry.is_file():
        raise FileNotFoundError(f"esbuild missing at {esbuild_entry}; run npm ci in bridge/ first")
    stage_resolved = staged_root.resolve()
    entry = stage_resolved / "browser-receiver/native-host.mjs"
    outfile = stage_resolved / "browser-receiver/native-host.bundle.mjs"
    staged_bridge = stage_resolved / "bridge"
    staged_bridge.mkdir(parents=True, exist_ok=True)
    staged_node_modules = staged_bridge / "node_modules"
    if staged_node_modules.exists() or staged_node_modules.is_symlink():
        raise FileExistsError(f"Unexpected existing {staged_node_modules} in staging directory")
    node_script = (
        "import { pathToFileURL } from 'node:url';\n"
        "const { build } = await import(pathToFileURL(process.argv[1]).href);\n"
        "await build({\n"
        "  absWorkingDir: process.argv[2],\n"
        "  preserveSymlinks: true,\n"
        "  entryPoints: [process.argv[3]],\n"
        "  outfile: process.argv[4],\n"
        "  bundle: true,\n"
        "  platform: 'node',\n"
        "  format: 'esm',\n"
        "  target: 'node22',\n"
        "  minify: false,\n"
        "  legalComments: 'inline',\n"
        "  nodePaths: [process.argv[5]],\n"
        "});\n"
    )
    # Symlink node_modules inside the stage during bundling with preserveSymlinks so esbuild emits
    # stage-relative comments ("bridge/node_modules/...") instead of the builder's personal home path.
    staged_node_modules.symlink_to(source_node_modules, target_is_directory=True)
    try:
        subprocess.run(
            [
                "node",
                "--input-type=module",
                "-e",
                node_script,
                str(esbuild_entry),
                str(stage_resolved),
                str(entry),
                str(outfile),
                str(staged_node_modules),
            ],
            cwd=stage_resolved,
            check=True,
        )
    finally:
        if staged_node_modules.is_symlink():
            staged_node_modules.unlink()


def write_deterministic_zip(package_dir: Path, zip_path: Path) -> None:
    parent = package_dir.parent
    fixed_dt = (2026, 11, 23, 0, 0, 0)
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        for path in sorted(package_dir.rglob("*")):
            if path.is_dir():
                continue
            rel = path.relative_to(parent).as_posix()
            info = zipfile.ZipInfo(rel, date_time=fixed_dt)
            mode = path.stat().st_mode & 0o777
            info.external_attr = (0o100000 | mode) << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            zf.writestr(info, path.read_bytes())


def package_companion(
    *,
    source: Path,
    public_docs: Path,
    watch_version: str,
    watch_version_code: int,
    out_dir: Path,
    notices_path: Path | None = None,
    overwrite: bool = False,
) -> dict:
    source = source.resolve()
    public_docs = public_docs.resolve()
    out_dir = out_dir.resolve()
    if watch_version_code <= 0:
        raise ValueError("--watch-version-code must be positive")
    if not watch_version.strip():
        raise ValueError("--watch-version must be non-empty")

    source_bridge = source / "bridge"
    bridge_pkg = json.loads((source_bridge / "package.json").read_text(encoding="utf-8"))
    bridge_version = bridge_pkg["version"]
    ext_manifest = json.loads((source / "browser-receiver/extension/manifest.json").read_text(encoding="utf-8"))
    receiver_version = ext_manifest["version"]
    hook_version = extract_hook_version(source / "browser-receiver/extension/voice-hook.js")
    if not (bridge_version == receiver_version == hook_version):
        raise ValueError(
            f"Version mismatch: bridge={bridge_version}, manifest={receiver_version}, voice-hook={hook_version}"
        )

    out_dir.mkdir(parents=True, exist_ok=True)
    zip_name = f"agentic-wear-mac-{bridge_version}.zip"
    zip_dest = out_dir / zip_name
    if zip_dest.exists() and not overwrite:
        raise FileExistsError(f"Output already exists: {zip_dest}")

    with tempfile.TemporaryDirectory(prefix="aw-mac-companion-") as tmp:
        stage_parent = Path(tmp)
        folder_name = f"Agentic Wear Mac {bridge_version}"
        stage = stage_parent / folder_name
        stage.mkdir()

        # 1. Public top-level files + notices
        for fname in ROOT_PUBLIC_FILES:
            src_file = public_docs / fname
            if not src_file.is_file():
                raise FileNotFoundError(f"Missing public root file: {src_file}")
            shutil.copy2(src_file, stage / fname)

        if notices_path is not None:
            notices_text = notices_path.read_text(encoding="utf-8")
        elif (public_docs / "THIRD-PARTY-NOTICES.txt").is_file():
            notices_text = (public_docs / "THIRD-PARTY-NOTICES.txt").read_text(encoding="utf-8")
        else:
            notices_text = build_third_party_notices(source_bridge, bridge_version)
        (stage / "THIRD-PARTY-NOTICES.txt").write_text(notices_text, encoding="utf-8")

        # 2. Allowlisted public docs only
        docs_dst = stage / "docs"
        docs_dst.mkdir()
        docs_src = public_docs / "docs"
        for doc_name in ALLOWED_PUBLIC_DOCS:
            candidate = docs_src / doc_name
            if candidate.is_file():
                shutil.copy2(candidate, docs_dst / doc_name)

        # These guides and the local relay are used directly by the bundled setup instructions.
        for directory, names in (
            ("feedback-worker", ("README.md",)),
            ("delivery-metrics", ("README.md", "collector.mjs", "protocol.mjs", "reporter.mjs", "delivery.test.mjs")),
            ("local-relay", ("README.md", "adapter.mjs", "server.mjs", "recovery.mjs",
                             "package.json", "package-lock.json", "vendor/relay.mjs", "vendor/provenance.json", "test/server.test.mjs")),
        ):
            for name in names:
                target = stage / directory / name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(public_docs / directory / name, target)
        copy_clean_tree(public_docs / "local-relay/tunnel", stage / "local-relay/tunnel")

        # 3. Clean bridge runtime + fresh TypeScript build
        staged_bridge = stage / "bridge"
        staged_bridge.mkdir()
        for fname in ("package.json", "package-lock.json", "whisper_worker.py", "phonon_worker.py", "bark_worker.py", "whisper-requirements.txt"):
            src_file = source_bridge / fname
            shutil.copy2(src_file, staged_bridge / fname)
        if (source_bridge / "paradee-runtime").is_dir():
            copy_clean_tree(
                source_bridge / "paradee-runtime",
                staged_bridge / "paradee-runtime",
                exclude_names={"test_worker.py"},
            )
        copy_clean_tree(source_bridge / "scripts", staged_bridge / "scripts")
        compile_bridge_into_stage(source_bridge, staged_bridge)

        # 4. Clean browser-receiver + fresh native-host bundle + source manifest
        staged_receiver = stage / "browser-receiver"
        staged_receiver.mkdir()
        copy_clean_tree(source / "browser-receiver/extension", staged_receiver / "extension")
        for fname in (
            "native-host.mjs",
            "dot-route-diagnostic.mjs",
            "dot-route-diagnostic.d.mts",
            "open-refusal.mjs",
            "open-refusal.d.mts",
            "queue-retirement.mjs",
        ):
            src_file = source / "browser-receiver" / fname
            if src_file.is_file():
                shutil.copy2(src_file, staged_receiver / fname)
        shutil.copy2(stage / "LICENSE", staged_receiver / "LICENSE")
        (staged_receiver / "THIRD-PARTY-NOTICES.txt").write_text(
            build_receiver_third_party_notices(source_bridge), encoding="utf-8"
        )
        (staged_receiver / "README.txt").write_text(
            f"Agentic Wear Cloud Receiver / Mac companion {bridge_version}\n\n"
            f"Matches Watch {watch_version} (build {watch_version_code}). See README.md and docs/mac-package-setup.md.\n"
            "Enable Agentic Wear Cloud Receiver in Chrome, open your own Dot with no active call,\n"
            "and choose Connect this Dot in the popup. No Dot is selected by default.\n"
            "Microphone recording and speaker playback remain inactive until explicit Call.\n",
            encoding="utf-8",
        )
        bundle_native_host_in_stage(source_bridge, stage)

        ext_manifest_map = {
            p.relative_to(stage).as_posix(): sha256_file(p)
            for p in sorted((staged_receiver / "extension").rglob("*"))
            if p.is_file()
        }
        receiver_manifest_path = staged_receiver / "receiver-source-manifest.json"
        receiver_manifest_path.write_text(json.dumps(ext_manifest_map, indent=2) + "\n", encoding="utf-8")
        receiver_manifest_sha = sha256_file(receiver_manifest_path)

        # 5. Registration script + companion metadata
        scripts_dst = stage / "scripts"
        scripts_dst.mkdir()
        reg_script = source / "watch/scripts/register-receiver-host.mjs"
        if not reg_script.is_file():
            reg_script = source / "scripts/register-receiver-host.mjs"
        shutil.copy2(reg_script, scripts_dst / "register-receiver-host.mjs")

        (stage / "versions.json").write_text(
            json.dumps(
                {
                    "version": bridge_version,
                    "bridgeVersion": bridge_version,
                    "receiverVersion": receiver_version,
                    "components": ["Mac bridge", "Chrome receiver", "native messaging helper"],
                    "watchVersion": watch_version,
                    "watchVersionCode": watch_version_code,
                },
                indent=2,
            ) + "\n",
            encoding="utf-8",
        )
        (stage / "build-manifest.json").write_text(
            json.dumps(
                {
                    "status": f"Agentic Wear {watch_version} companion package",
                    "watchVersion": watch_version,
                    "watchVersionCode": watch_version_code,
                    "macVersion": bridge_version,
                    "nativeDotPreparation": False,
                    "audioActivation": "explicit Call only",
                    "physicalAcceptance": "pending",
                },
                indent=2,
            ) + "\n",
            encoding="utf-8",
        )
        (stage / "README.txt").write_text(
            f"Agentic Wear Mac {bridge_version} — Companion package\n\n"
            f"Matches Watch {watch_version} (build {watch_version_code}). See README.md and docs/mac-package-setup.md.\n"
            "Preserve existing pairing/configuration and receiver identity/selection. End calls before activation.\n"
            "Microphone recording and playback remain inactive until explicit Call.\n",
            encoding="utf-8",
        )

        # 6. Run security & policy checks against the staged package
        subprocess.run(
            [
                "node",
                str(source_bridge / "scripts/check-explicit-call-policy.mjs"),
                str(staged_bridge / "dist/native-dot-voice.js"),
            ],
            cwd=source_bridge,
            check=True,
        )
        subprocess.run(
            [
                "node",
                str(source_bridge / "scripts/check-receiver-package.mjs"),
                "--extension-dir",
                str(staged_receiver / "extension"),
                "--source-manifest",
                str(receiver_manifest_path),
                "--source-manifest-sha256",
                receiver_manifest_sha,
            ],
            cwd=source_bridge,
            check=True,
        )
        problems = scan_public_tree(stage)
        if problems:
            raise RuntimeError("Public safety scan failed:\n" + "\n".join(problems))

        tmp_zip = stage_parent / zip_name
        write_deterministic_zip(stage, tmp_zip)
        shutil.copy2(tmp_zip, zip_dest)

    zip_sha = sha256_file(zip_dest)
    (out_dir / "SHA256SUMS.txt").write_text(f"{zip_sha}  {zip_name}\n", encoding="utf-8")
    receipt = {
        "schema": 1,
        "macVersion": bridge_version,
        "watchVersion": watch_version,
        "watchVersionCode": watch_version_code,
        "zipName": zip_name,
        "zipSha256": zip_sha,
        "zipBytes": zip_dest.stat().st_size,
        "receiverSourceManifestSha256": receiver_manifest_sha,
        "checks": {
            "explicitCallPolicy": True,
            "receiverPackageGuard": True,
            "publicSafetyScan": True,
        },
    }
    (out_dir / "package-receipt.json").write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
    return receipt


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--public-docs", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--watch-version", required=True)
    parser.add_argument("--watch-version-code", type=int, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--notices", type=Path)
    parser.add_argument("--overwrite", action="store_true")
    args = parser.parse_args()
    receipt = package_companion(
        source=args.source,
        public_docs=args.public_docs,
        watch_version=args.watch_version,
        watch_version_code=args.watch_version_code,
        out_dir=args.out,
        notices_path=args.notices,
        overwrite=args.overwrite,
    )
    print(json.dumps(receipt, indent=2))


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, ValueError, subprocess.CalledProcessError) as exc:
        print(f"Companion packaging failed: {exc}", file=sys.stderr)
        sys.exit(1)
