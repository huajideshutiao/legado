#!/usr/bin/env python3
"""Package desktop Python and Node.js bridge resources for all supported targets."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import sys
import tempfile
import urllib.request
import zipfile
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[1]
LOCK_PATH = SCRIPT_DIR / "runtime-lock.json"
CHUNK_SIZE = 1024 * 1024
USER_AGENT = "Legado-compat-pack/1.0"
ZIP_TIME = (1980, 1, 1, 0, 0, 0)
TARGETS = (
    "windows-x64",
    "windows-arm64",
    "linux-x64",
    "linux-arm64",
    "macos-x64",
    "macos-arm64",
)


class PackageError(RuntimeError):
    """A locked input or package layout is invalid."""


def load_lock() -> dict:
    try:
        return json.loads(LOCK_PATH.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise PackageError(f"Cannot read runtime lock: {LOCK_PATH}: {exc}") from exc


def download_verified(url: str, destination: Path, expected: str) -> Path:
    destination.parent.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256()
    temporary = destination.with_name(destination.name + ".partial")
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(request, timeout=60) as response, temporary.open("wb") as output:
            while chunk := response.read(CHUNK_SIZE):
                digest.update(chunk)
                output.write(chunk)
        actual = digest.hexdigest()
        if actual.lower() != expected.lower():
            raise PackageError(
                f"SHA256 mismatch for {url}: expected {expected}, got {actual}"
            )
        os.replace(temporary, destination)
        return destination
    except Exception:
        temporary.unlink(missing_ok=True)
        raise


def copy_wheel_member(wheel_path: Path, member_name: str, destination: Path) -> None:
    try:
        with zipfile.ZipFile(wheel_path) as wheel, wheel.open(member_name) as source:
            destination.parent.mkdir(parents=True, exist_ok=True)
            with destination.open("xb") as output:
                shutil.copyfileobj(source, output, length=CHUNK_SIZE)
    except KeyError as exc:
        raise PackageError(f"Locked member is missing from verified wheel: {member_name}") from exc
    if not destination.is_file() or destination.stat().st_size == 0:
        raise PackageError(f"Locked wheel member is empty: {member_name}")


def copy_regular_tree(source: Path, destination: Path) -> None:
    if not source.is_dir():
        raise PackageError(f"Desktop Python bridge resources are missing: {source}")
    for current, directory_names, file_names in os.walk(source, topdown=True, followlinks=False):
        current_path = Path(current)
        directory_names[:] = sorted(
            name for name in directory_names
            if name != "__pycache__" and not (current_path / name).is_symlink()
        )
        relative_dir = current_path.relative_to(source)
        target_dir = destination / relative_dir
        target_dir.mkdir(parents=True, exist_ok=True)
        for name in sorted(file_names):
            if name == ".DS_Store" or name.endswith(".pyc"):
                continue
            source_file = current_path / name
            if source_file.is_symlink() or not source_file.is_file():
                continue
            shutil.copyfile(source_file, target_dir / name)


def write_requirements(package_lock: dict, destination: Path) -> None:
    versions = package_lock["versions"]
    with destination.open("w", encoding="utf-8", newline="\n") as output:
        output.write("# Reference dependency versions selected for the desktop bridge.\n")
        output.write("# They are not a cross-platform or Python-version compatibility guarantee.\n")
        output.write("# Prepare your own system Python environment; this package includes no interpreter or Python packages.\n")
        output.write("# Install these dependencies yourself when they are needed.\n")
        for name, version in sorted(versions.items()):
            output.write(f"{name}=={version}\n")


def write_sources_file(bundle_root: Path, target: str, module: str, lock: dict) -> None:
    lines = ["Legado desktop compatibility bridge package", f"Target: {target}"]
    if module == "python":
        python = lock["pythonPackages"]
        py4j = lock["py4j"]
        lines.extend([
            "",
            "System Python and Python dependencies must be prepared by the user; neither is included.",
            "Reference dependency versions are not a cross-platform or Python-version compatibility guarantee.",
            f"Reference dependency versions: {python['requirementsSource']} (see requirements.txt)",
            f"Python bridge source: {lock['pythonBridge']['sourceDirectory']}",
            f"Py4J Java JAR: {py4j['wheelFilename']} sha256:{py4j['sha256']}",
            f"  wheel member: {py4j['wheelJarPath']}",
            f"  package path: {py4j['archiveJarPath']}",
            f"Py4J license copied from wheel member: {py4j['wheelLicensePath']}",
            f"  package path: {py4j['archiveLicensePath']}",
        ])
    else:
        node = lock["nodeBridge"]
        lines.extend([
            "",
            "A system Node.js installation must be prepared by the user; no Node.js executable is included.",
            f"Node Java archive source: {node['javaSourcePath']}",
            f"Node Java archive package path: {node['javaArchivePath']}",
            f"Node bridge source: {node['bootstrapSourcePath']}",
            f"Node bridge package path: {node['bootstrapArchivePath']}",
        ])
    lines.append("")
    (bundle_root / lock["archive"]["provenanceFileName"]).write_text(
        "\n".join(lines), encoding="utf-8", newline="\n"
    )


def write_zip_tree(source_root: Path, output: Path) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(
        output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9, allowZip64=True
    ) as archive:
        for current, directory_names, file_names in os.walk(
            source_root, topdown=True, followlinks=False
        ):
            current_path = Path(current)
            directory_names[:] = sorted(
                name for name in directory_names
                if not (current_path / name).is_symlink()
            )
            for name in sorted(file_names):
                source = current_path / name
                if source.is_symlink() or not source.is_file():
                    continue
                relative = source.relative_to(source_root).as_posix()
                if not relative or relative.startswith("/") or ".." in Path(relative).parts:
                    raise PackageError(f"Unsafe package path: {relative!r}")
                info = zipfile.ZipInfo(relative, ZIP_TIME)
                info.create_system = 3
                info.compress_type = zipfile.ZIP_DEFLATED
                info.external_attr = 0o100644 << 16
                with source.open("rb") as input_stream, archive.open(
                    info, "w", force_zip64=True
                ) as output_stream:
                    shutil.copyfileobj(input_stream, output_stream, length=CHUNK_SIZE)


def write_project_license(repo_root: Path, package_root: Path) -> None:
    license_path = repo_root / "LICENSE"
    if not license_path.is_file():
        raise PackageError(f"Project LICENSE is missing: {license_path}")
    shutil.copyfile(license_path, package_root / "LICENSE")


def write_quickjs_engine(
    target: str, lock: dict, quickjs_dir: Path, package_root: Path
) -> None:
    engine = lock["quickjsEngine"]
    os_name = target.rsplit("-", 1)[0]
    source = quickjs_dir / target
    jar_source = source / engine["jarName"]
    library_source = source / engine["libraryNames"][os_name]
    license_source = source / "LICENSE"
    for path in (jar_source, library_source, license_source):
        if not path.is_file():
            raise PackageError(f"QuickJS engine input is missing: {path}")
    jar_path = package_root / engine["archiveJarPath"]
    shutil.copyfile(jar_source, jar_path)
    shutil.copyfile(library_source, package_root / engine["libraryNames"][os_name])
    license_path = package_root / engine["archiveLicensePath"]
    license_path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(license_source, license_path)


def build_python_package(
    target: str, lock: dict, work: Path, package_root: Path, quickjs_dir: Path
) -> None:
    bridge = lock["pythonBridge"]
    copy_regular_tree(REPO_ROOT / bridge["sourceDirectory"], package_root / bridge["archiveDirectory"])

    py4j = lock["py4j"]
    jar_path = package_root / py4j["archiveJarPath"]
    jar_path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / "py4j.jar", jar_path)
    license_path = package_root / py4j["archiveLicensePath"]
    license_path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / "py4j-license", license_path)

    write_requirements(lock["pythonPackages"], package_root / lock["archive"]["requirementsFileName"])
    write_quickjs_engine(target, lock, quickjs_dir, package_root)
    write_project_license(REPO_ROOT, package_root)
    write_sources_file(package_root, target, "python", lock)


def build_node_package(
    target: str, lock: dict, work: Path, package_root: Path, quickjs_dir: Path
) -> None:
    node = lock["nodeBridge"]
    jar_source = REPO_ROOT / node["javaSourcePath"]
    bootstrap_source = REPO_ROOT / node["bootstrapSourcePath"]
    if not jar_source.is_file():
        raise PackageError(f"Node runtime JAR is missing: {jar_source}")
    if not bootstrap_source.is_file():
        raise PackageError(f"Node bridge bootstrap is missing: {bootstrap_source}")
    jar_path = package_root / node["javaArchivePath"]
    jar_path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(jar_source, jar_path)
    bootstrap_path = package_root / node["bootstrapArchivePath"]
    bootstrap_path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(bootstrap_source, bootstrap_path)

    write_quickjs_engine(target, lock, quickjs_dir, package_root)
    write_project_license(REPO_ROOT, package_root)
    write_sources_file(package_root, target, "nodejs", lock)


def parse_args(default_output: Path) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--module",
        choices=("all", "python", "nodejs"),
        default="all",
        help="bridge module to package (default: all)",
    )
    parser.add_argument(
        "--target",
        choices=("all", *TARGETS),
        default="all",
        help="desktop target name(s) to package (default: all)",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=default_output,
        help="directory for compat-{module}-{os}-{arch}.zip",
    )
    parser.add_argument(
        "--quickjs-dir",
        type=Path,
        required=True,
        help="directory holding <target>/ quickjs jar, native library and LICENSE",
    )
    return parser.parse_args()


def main() -> int:
    lock = load_lock()
    args = parse_args(REPO_ROOT / lock["archive"]["outputDirectory"])
    modules = ("python", "nodejs") if args.module == "all" else (args.module,)
    targets = TARGETS if args.target == "all" else (args.target,)

    output_dir = args.output_dir.resolve()
    quickjs_dir = args.quickjs_dir.resolve()
    if not quickjs_dir.is_dir():
        raise PackageError(f"QuickJS engine directory is missing: {quickjs_dir}")
    output_dir.mkdir(parents=True, exist_ok=True)
    staged: list[tuple[Path, Path]] = []

    with tempfile.TemporaryDirectory(prefix="legado-compat-pack-") as temporary:
        work = Path(temporary)
        if "python" in modules:
            py4j = lock["py4j"]
            wheel_path = download_verified(
                py4j["url"], work / py4j["wheelFilename"], py4j["sha256"]
            )
            copy_wheel_member(wheel_path, py4j["wheelJarPath"], work / "py4j.jar")
            copy_wheel_member(wheel_path, py4j["wheelLicensePath"], work / "py4j-license")

        for module in modules:
            for target in targets:
                package_root = work / f"{module}-{target}"
                package_root.mkdir()
                if module == "python":
                    build_python_package(target, lock, work, package_root, quickjs_dir)
                    filename = lock["archive"]["pythonFileName"]
                else:
                    build_node_package(target, lock, work, package_root, quickjs_dir)
                    filename = lock["archive"]["nodeFileName"]
                os_name, arch = target.rsplit("-", 1)
                package_zip = work / filename.format(os=os_name, arch=arch)
                write_zip_tree(package_root, package_zip)
                staged.append((package_zip, output_dir / package_zip.name))

        for source, destination in staged:
            temporary_output = destination.with_name(destination.name + ".partial")
            shutil.copyfile(source, temporary_output)
            os.replace(temporary_output, destination)

    print(f"Packaged {', '.join(modules)} bridge resources for {', '.join(targets)} into {output_dir}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except PackageError as exc:
        print(f"package.py: {exc}", file=sys.stderr)
        raise SystemExit(1)
