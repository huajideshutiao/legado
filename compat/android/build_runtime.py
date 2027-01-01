#!/usr/bin/env python3
"""Build FongMi's pinned Android Python/Node runtime APKs without repacking them."""

from __future__ import annotations

import argparse
import contextlib
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath

from check_apk import verify_native_elf_abi


REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_UPSTREAM = REPO_ROOT / "compat-upstream"
UPSTREAM_COMMIT = "cdc311120b03c310f8b475ae89108b6e178a052d"
PYTHON_ANDROID_COMMIT = "4cabf1d1bce37d1fc517d939c54b8087af8f9cd3"
CXX_NDK = "30.0.16248370"
PYTHON_ANDROID_LICENSE_URL = (
    "https://raw.githubusercontent.com/FongMi/python-android/"
    f"{PYTHON_ANDROID_COMMIT}/LICENSE.md"
)
PYTHON_ANDROID_LICENSE_SHA256 = "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986"
NODE_VERSION = "18.20.4"
NODE_COMMIT = "e922fb64b53530af4ad2e3df298a302225645f5b"
NODE_LICENSE_URL = f"https://raw.githubusercontent.com/nodejs/node/{NODE_COMMIT}/LICENSE"
NODE_LICENSE_SHA256 = "66233b87054d6bca9b0c2f23b027bb2caf1ebd961a6f981616d098dade33af34"
ABI_FLAVORS = {"arm32": "armeabi-v7a", "arm64": "arm64-v8a"}
CXX_TRIPLE = {"armeabi-v7a": "arm-linux-androideabi", "arm64-v8a": "aarch64-linux-android"}
LICENSE_BASENAME = re.compile(r"^(licenses?|licences?|copying|notice|copyright)(?:[._-].*)?$", re.IGNORECASE)


def run(command: list[str], cwd: Path) -> None:
    print("+ " + subprocess.list2cmdline(command), flush=True)
    subprocess.run(command, cwd=cwd, check=True)


def file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def git_output(upstream: Path, *args: str) -> str:
    return subprocess.check_output(["git", "-C", str(upstream), *args], text=True).strip()


def verify_upstream(upstream: Path, module: str) -> dict[str, str]:
    if git_output(upstream, "rev-parse", "HEAD") != UPSTREAM_COMMIT:
        raise RuntimeError(f"compat-upstream must be exactly {UPSTREAM_COMMIT}")
    dirty = git_output(upstream, "status", "--porcelain", "--untracked-files=all", "--ignore-submodules=all")
    if dirty:
        raise RuntimeError("compat-upstream has tracked modifications; use a clean pinned checkout")

    required = [
        upstream / "gradlew",
        upstream / "gradlew.bat",
        upstream / "runtime/build.gradle",
        upstream / "buildSrc/src/main/groovy/com/fongmi/gradle/AbiApkPackaging.groovy",
        upstream / "LICENSE.md",
        upstream / "catvod/src/main/java/com/github/catvod/utils/RuntimeModule.java",
        upstream / "chaquo/src/main/java/com/fongmi/chaquo/Platform.java",
    ]
    if module == "nodejs":
        required.append(upstream / "nodejs/src/main/java/com/fongmi/nodejs/NodeClient.java")
    for path in required:
        if not path.is_file():
            raise RuntimeError(f"Pinned upstream file is missing: {path.relative_to(upstream)}")

    # This pinned Platform already uses the private runtime payload and a read-only assets APK.
    platform = (upstream / "chaquo/src/main/java/com/fongmi/chaquo/Platform.java").read_text(encoding="utf-8")
    runtime_api = [
        "RuntimeModule.PYTHON.load(path -> System.load(path));",
        "File directory = RuntimeModule.PYTHON.getDirectory();",
        "info.sourceDir = info.publicSourceDir = snapshot.getPath();",
        "info.splitSourceDirs = info.splitPublicSourceDirs = null;",
    ]
    for marker in runtime_api:
        if platform.count(marker) != 1:
            raise RuntimeError(f"Pinned Chaquopy Platform no longer has the expected private-APK adapter: {marker}")

    runtime_module = (upstream / "catvod/src/main/java/com/github/catvod/utils/RuntimeModule.java").read_text(encoding="utf-8")
    for marker in [
        "public synchronized File getDirectory()",
        "public synchronized File getLoadedFile()",
        "public synchronized void load(Consumer<String> loader)",
        "public static ClassLoader getSpiderClassLoader()",
    ]:
        if runtime_module.count(marker) != 1:
            raise RuntimeError(f"Pinned RuntimeModule API changed: {marker}")

    profile_source = (upstream / "buildSrc/src/main/groovy/com/fongmi/gradle/AbiApkPackaging.groovy").read_text(encoding="utf-8")
    profile_pattern = re.compile(
        rf"(?m)^\s*{re.escape(module)}:\s*\[packageName:\s*'([^']+)',\s*"
        r"compatibilityId:\s*'([^']+)',\s*entryClass:\s*'([^']+)',\s*"
        r"library:\s*'([^']+)',\s*label:\s*'[^']+',\s*property:\s*'([^']+)'\]"
    )
    matches = profile_pattern.findall(profile_source)
    if len(matches) != 1:
        raise RuntimeError(f"Cannot uniquely read the pinned {module} runtime profile")
    package_name, compatibility_id, entry_class, library, property_prefix = matches[0]
    return {
        "packageName": package_name,
        "compatibilityId": compatibility_id,
        "entryClass": entry_class,
        "library": library,
        "property": property_prefix,
    }


def gradle_command(upstream: Path, project: str, *tasks_and_options: str) -> None:
    if os.name == "nt":
        wrapper = upstream / "gradlew.bat"
        command = [os.environ.get("COMSPEC", "cmd.exe"), "/d", "/s", "/c"]
        command.append(subprocess.list2cmdline([str(wrapper), "-p", project, *tasks_and_options]))
    else:
        wrapper = upstream / "gradlew"
        command = ["sh", str(wrapper), "-p", project, *tasks_and_options]
    if not wrapper.is_file():
        raise RuntimeError(f"Gradle wrapper is missing: {wrapper}")
    run(command, upstream)


def ensure_python_lock(upstream: Path) -> dict:
    lock_path = upstream / "chaquo/runtime/native.lock.json"
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    if (lock.get("repository"), lock.get("tag"), lock.get("commit")) != (
        "FongMi/python-android",
        "v1.1.0",
        PYTHON_ANDROID_COMMIT,
    ):
        raise RuntimeError("Python native.lock.json no longer matches the approved python-android pin")
    for kind, record in lock.get("manifests", {}).items():
        if kind not in {"wheels", "native-bundles", "pure-wheels"} or not re.fullmatch(r"[0-9a-f]{64}", record.get("sha256", "")):
            raise RuntimeError(f"Invalid Python runtime lock entry: {kind}")
    return lock


def gradle_wrapper_python(upstream: Path) -> None:
    run([sys.executable, "scripts/sync_python_runtime.py"], upstream)


def resolve_patchelf(explicit: str | None) -> Path:
    candidate = explicit or os.environ.get("COMPAT_PATCHELF") or shutil.which("patchelf")
    if not candidate:
        raise RuntimeError("Python APK packaging needs patchelf; install it or set COMPAT_PATCHELF")
    path = Path(candidate).expanduser().resolve()
    if not path.is_file():
        raise RuntimeError(f"patchelf executable does not exist: {path}")
    return path


def fixed_license(url: str, expected_sha256: str, label: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": "Legado-compat-runtime-packager"})
    with urllib.request.urlopen(request, timeout=30) as response:
        data = response.read(8 * 1024 * 1024 + 1)
    if len(data) > 8 * 1024 * 1024 or hashlib.sha256(data).hexdigest() != expected_sha256:
        raise RuntimeError(f"Pinned {label} license SHA-256 mismatch")
    return data


def wheel_manifest_entries(kind: str, manifest: dict) -> list[dict]:
    if kind == "pure-wheels":
        return manifest.get("wheels", [])
    entries = []
    for abi, report in manifest.get("abis", {}).items():
        if report.get("abi") != abi:
            raise RuntimeError(f"Python {kind} manifest ABI mismatch: {abi}")
        if kind == "wheels":
            entries.extend(report.get("wheels", []))
        else:
            entries.append(report)
    return entries


def is_license_member(name: str) -> bool:
    path = PurePosixPath(name)
    lower_parts = [part.lower() for part in path.parts]
    if any(part in {"", ".", ".."} for part in path.parts) or "\\" in name or name.startswith("/"):
        raise RuntimeError(f"Unsafe path in pinned Python archive: {name}")
    base = path.name
    if any(part.endswith(".dist-info") for part in lower_parts) and base.lower() == "metadata":
        return True
    if any(part == "licenses" for part in lower_parts):
        return True
    return LICENSE_BASENAME.fullmatch(base) is not None


def add_archive_licenses(archive_path: Path, kind: str, asset_root: Path) -> int:
    if not zipfile.is_zipfile(archive_path):
        return 0
    stem = re.sub(r"[^A-Za-z0-9._+-]", "_", archive_path.name.rsplit(".", 1)[0])
    written = 0
    with zipfile.ZipFile(archive_path) as archive:
        for info in archive.infolist():
            if info.is_dir() or not is_license_member(info.filename):
                continue
            if info.file_size <= 0 or info.file_size > 4 * 1024 * 1024:
                raise RuntimeError(f"Unreasonable license metadata size in {archive_path.name}: {info.filename}")
            relative = PurePosixPath(info.filename)
            target = asset_root / "python-dependencies" / kind / stem
            for part in relative.parts:
                target = target / re.sub(r"[^A-Za-z0-9._+-]", "_", part)
            target.parent.mkdir(parents=True, exist_ok=True)
            if target.exists():
                raise RuntimeError(f"Duplicate staged Python license file: {target.name}")
            target.write_bytes(archive.read(info))
            written += 1
    return written


def collect_python_licenses(upstream: Path, lock: dict, asset_root: Path) -> int:
    runtime_root = upstream / "chaquo/runtime"
    count = 0
    for kind, locked in lock["manifests"].items():
        manifest_path = runtime_root / kind / "manifest.json"
        raw = manifest_path.read_bytes()
        if hashlib.sha256(raw).hexdigest() != locked["sha256"]:
            raise RuntimeError(f"Python {kind} manifest differs from native.lock.json")
        manifest = json.loads(raw)
        (asset_root / "python-dependencies" / "manifests").mkdir(parents=True, exist_ok=True)
        (asset_root / "python-dependencies" / "manifests" / f"{kind}.json").write_bytes(raw)
        for entry in wheel_manifest_entries(kind, manifest):
            name = entry.get("file", "")
            if not name or Path(name).name != name:
                raise RuntimeError(f"Invalid Python {kind} archive filename: {name}")
            archive_path = runtime_root / kind / name
            if not archive_path.is_file():
                raise RuntimeError(f"Python runtime archive is missing: {kind}/{name}")
            found = add_archive_licenses(archive_path, kind, asset_root)
            if kind in {"wheels", "pure-wheels"} and found == 0:
                raise RuntimeError(f"Python wheel has no license or dist-info metadata: {name}")
            count += found
    if count == 0:
        raise RuntimeError("No Python dependency license material was staged")
    note = (
        "Python dependency license material extracted from the SHA-256 locked wheels and native bundles.\n"
        "Per-wheel .dist-info/METADATA and explicit LICENSE/COPYING/NOTICE files are retained when present.\n"
        "See manifests/ for the pinned artifact manifests.\n"
    )
    (asset_root / "python-dependencies" / "README.txt").write_text(note, encoding="utf-8")
    return count


@contextlib.contextmanager
def runtime_license_assets(upstream: Path, module: str, python_lock: dict | None):
    assets_directory = upstream / "runtime/src/main/assets"
    overlay = assets_directory / "compat-licenses"
    if overlay.exists():
        raise RuntimeError(f"Refusing to overwrite existing runtime license assets: {overlay}")
    overlay.mkdir(parents=True)
    try:
        shutil.copyfile(upstream / "LICENSE.md", overlay / "LICENSE-FongMi-GPL-3.0.md")
        shutil.copytree(REPO_ROOT / "compat/quickjs/build/upstream/licenses", overlay / "quickjs")
        if module == "python":
            (overlay / "LICENSE-python-android-v1.1.0.md").write_bytes(
                fixed_license(
                    "https://raw.githubusercontent.com/FongMi/python-android/"
                    f"{PYTHON_ANDROID_COMMIT}/LICENSE.md",
                    PYTHON_ANDROID_LICENSE_SHA256,
                    "python-android v1.1.0",
                )
            )
            collect_python_licenses(upstream, python_lock, overlay)
        else:
            (overlay / f"LICENSE-nodejs-{NODE_VERSION}.txt").write_bytes(
                fixed_license(NODE_LICENSE_URL, NODE_LICENSE_SHA256, f"Node.js {NODE_VERSION}")
            )
            notice = (
                f"This FongMi Android runtime embeds Node.js {NODE_VERSION}, which is end-of-life.\n"
                "It is not equivalent to the desktop Node.js 24 runtime.\n"
            )
            (overlay / "NODE-RUNTIME-NOTICE.txt").write_text(notice, encoding="utf-8")
        yield overlay
    finally:
        shutil.rmtree(overlay, ignore_errors=True)
        if assets_directory.is_dir() and not any(assets_directory.iterdir()):
            assets_directory.rmdir()
        parent = assets_directory.parent
        if parent.is_dir() and not any(parent.iterdir()):
            parent.rmdir()


@contextlib.contextmanager
def quickjs_engine_sources(upstream: Path, sources: Path, libraries: Path):
    for abi in ABI_FLAVORS.values():
        library = libraries / abi / "libquickjs.so"
        if not library.is_file():
            raise RuntimeError(f"QuickJS native library is missing: {library}")
    if not (sources / "io/legado/compat/quickjs/TimedScripts.java").is_file():
        raise RuntimeError(f"QuickJS engine sources are missing: {sources}")
    build_gradle = upstream / "runtime/build.gradle"
    original = build_gradle.read_bytes()
    original_mode = build_gradle.stat().st_mode

    def groovy_path(path: Path) -> str:
        return str(path.resolve()).replace("\\", "/").replace("'", "\\'")

    rules = Path(__file__).with_name("quickjs.pro")
    # The pinned Python build restricts main.java to PackageAbi.java.
    addition = (
        "\nandroid {\n"
        f"    sourceSets.release.java.srcDir '{groovy_path(sources)}'\n"
        f"    sourceSets.release.jniLibs.srcDir '{groovy_path(libraries)}'\n"
        f"    buildTypes.release.proguardFile '{groovy_path(rules)}'\n"
        "}\n"
        "dependencies { compileOnly libs.annotation }\n"
    ).encode("utf-8")
    try:
        build_gradle.write_bytes(original + addition)
        yield
    finally:
        build_gradle.write_bytes(original)
        if os.name != "nt":
            build_gradle.chmod(original_mode)


def signing_properties() -> dict[str, str]:
    keystore_value = os.environ.get("COMPAT_ANDROID_KEYSTORE")
    key_alias = os.environ.get("COMPAT_ANDROID_KEY_ALIAS")
    store_password = os.environ.get("COMPAT_ANDROID_STORE_PASSWORD")
    key_password = os.environ.get("COMPAT_ANDROID_KEY_PASSWORD") or store_password
    if not all((keystore_value, key_alias, store_password, key_password)):
        raise RuntimeError(
            "Set COMPAT_ANDROID_KEYSTORE, COMPAT_ANDROID_KEY_ALIAS, and COMPAT_ANDROID_STORE_PASSWORD "
            "from the repository keystore/CI secrets; COMPAT_ANDROID_KEY_PASSWORD is optional"
        )
    keystore = Path(keystore_value).expanduser()
    if not keystore.is_absolute():
        keystore = (REPO_ROOT / keystore).resolve()
    if not keystore.is_file():
        raise RuntimeError(f"Android signing keystore is missing: {keystore}")

    return dict(storeFile=str(keystore), keyAlias=key_alias, storePassword=store_password, keyPassword=key_password)


@contextlib.contextmanager
def runtime_properties(upstream: Path, **properties: str):
    local_properties = upstream / "local.properties"
    original = local_properties.read_bytes() if local_properties.exists() else None
    original_mode = local_properties.stat().st_mode if original is not None else None

    def escape_property(value: str) -> str:
        if "\n" in value or "\r" in value:
            raise RuntimeError("Android signing properties cannot contain newlines")
        return (value.replace("\\", "\\\\").replace(":", "\\:").replace("=", "\\=")
                .replace("#", "\\#").replace("!", "\\!").replace(" ", "\\ "))

    content = original or b""
    if content and not content.endswith((b"\n", b"\r")):
        content += b"\n"
    content += "".join(f"{key}={escape_property(value)}\n" for key, value in properties.items()).encode("iso-8859-1")
    try:
        local_properties.write_bytes(content)
        if os.name != "nt":
            local_properties.chmod(0o600)
        yield
    finally:
        if original is None:
            local_properties.unlink(missing_ok=True)
        else:
            local_properties.write_bytes(original)
            if original_mode is not None:
                local_properties.chmod(original_mode)


@contextlib.contextmanager
def node_client_runtime_revision_source(upstream: Path, module: str):
    if module != "nodejs":
        yield
        return

    source = upstream / "nodejs/src/main/java/com/fongmi/nodejs/NodeClient.java"
    original = source.read_bytes()
    original_mode = source.stat().st_mode
    method = b"    private void bindProcess(NodeBundle prepared) throws IOException {"
    end_method = b"\n    private void awaitStarted()"
    marker = b".putExtra(NodeService.EXTRA_TOKEN, token);"
    newline = b"\r\n" if b"\r\n" in original else b"\n"
    if original.count(method) != 1:
        raise RuntimeError("Pinned NodeClient bindProcess method is not a unique expected match")
    start = original.index(method)
    end = original.find(end_method, start)
    if end < 0:
        raise RuntimeError("Pinned NodeClient bindProcess method boundary is missing")
    body = original[start:end]
    if body.count(marker) != 1:
        raise RuntimeError("Pinned NodeClient bindProcess intent marker is not a unique expected match")
    replacement = marker + newline + b"                intent.putExtra(\"runtimeRevision\", RuntimeModule.NODEJS.requireRevision());"
    try:
        source.write_bytes(original[:start] + body.replace(marker, replacement, 1) + original[end:])
        yield
    finally:
        source.write_bytes(original)
        if os.name != "nt":
            source.chmod(original_mode)


@contextlib.contextmanager
def runtime_key_password_source(upstream: Path) -> None:
    build_gradle = upstream / "runtime/build.gradle"
    original = build_gradle.read_bytes()
    original_mode = build_gradle.stat().st_mode
    marker = b"keyPassword = localProps.getProperty('storePassword')"
    replacement = b"keyPassword = localProps.getProperty('keyPassword', localProps.getProperty('storePassword'))"
    if original.count(marker) != 1:
        raise RuntimeError("Pinned runtime/build.gradle signing source is not a unique expected match")
    try:
        build_gradle.write_bytes(original.replace(marker, replacement, 1))
        yield
    finally:
        build_gradle.write_bytes(original)
        if os.name != "nt":
            build_gradle.chmod(original_mode)


def locate_tool(name: str, env_name: str, sdk_env: str | None = None) -> str:
    value = os.environ.get(env_name)
    if value:
        path = Path(value).expanduser()
        if not path.is_file():
            raise RuntimeError(f"{env_name} does not name a file: {path}")
        return str(path.resolve())
    sdk_root = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    if sdk_env and sdk_root:
        candidate = Path(sdk_root) / "build-tools" / "37.0.0" / sdk_env
        if os.name == "nt":
            candidate = candidate.with_suffix(".exe")
        if candidate.is_file():
            return str(candidate.resolve())
    value = shutil.which(name)
    if value:
        return str(Path(value).resolve())
    raise RuntimeError(f"Required Android tool {name} not found; add it to PATH or set {env_name}")


def write_cxx_aar(upstream: Path) -> None:
    # 上游从这个 aar 只读 jni/<abi>/libc++_shared.so，并要求 arm64 的 RELRO 16 KB 对齐：
    # python-android 构建用的 NDK 27.3 原版不满足，r30 是唯一满足的官方原版；ABI 命名空间同为 __ndk1
    sdk_root = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME") or ""
    sysroots = list((Path(sdk_root) / "ndk" / CXX_NDK / "toolchains/llvm/prebuilt").glob("*/sysroot"))
    if not sysroots:
        raise RuntimeError(
            f"NDK {CXX_NDK} not found under {sdk_root or 'ANDROID_HOME/ANDROID_SDK_ROOT'}/ndk; "
            "install it and set ANDROID_HOME or ANDROID_SDK_ROOT"
        )
    prebuilt = sysroots[0].parent
    strip = prebuilt / "bin" / ("llvm-strip.exe" if os.name == "nt" else "llvm-strip")
    with zipfile.ZipFile(upstream / "app/libs/lib-mpvplayer-release.aar", "w", zipfile.ZIP_DEFLATED) as aar:
        for abi, triple in CXX_TRIPLE.items():
            with tempfile.TemporaryDirectory() as temporary:
                stripped = Path(temporary) / "libc++_shared.so"
                run([str(strip), "--strip-debug", "-o", str(stripped), str(sysroots[0] / "usr/lib" / triple / "libc++_shared.so")], upstream)
                aar.write(stripped, f"jni/{abi}/libc++_shared.so")



def verify_runtime_apk(apk_path: Path, module: str, abi: str, version_code: int, version_name: str, profile: dict) -> None:
    with zipfile.ZipFile(apk_path) as apk:
        try:
            metadata_bytes = apk.read("assets/runtime.json")
        except KeyError as error:
            raise RuntimeError(f"Runtime metadata missing from {apk_path}") from error
        if len(metadata_bytes) > 64 * 1024:
            raise RuntimeError(f"Runtime metadata is too large: {apk_path}")
        metadata = json.loads(metadata_bytes)
        expected = {
            "module": module,
            "abi": abi,
            "packageName": profile["packageName"],
            "compatibilityId": profile["compatibilityId"],
            "entryClass": profile["entryClass"],
            "versionCode": version_code,
            "versionName": version_name,
            "library": f"lib/{abi}/{profile['library']}",
        }
        for key, value in expected.items():
            if metadata.get(key) != value:
                raise RuntimeError(f"Runtime metadata {key} mismatch in {apk_path}: expected {value!r}, got {metadata.get(key)!r}")
        files = metadata.get("files")
        if not isinstance(files, list) or not files:
            raise RuntimeError(f"Runtime payload list is missing: {apk_path}")
        native_payloads = [item for item in files if isinstance(item, dict) and item.get("path", "").startswith("lib/")]
        if not native_payloads or not any(item.get("path") == expected["library"] for item in native_payloads):
            raise RuntimeError(f"Runtime native payload metadata is incomplete: {apk_path}")
        for item in native_payloads:
            name = item.get("path", "")
            if not name.startswith(f"lib/{abi}/") or not name.endswith(".so"):
                raise RuntimeError(f"Wrong-ABI native payload in {apk_path}: {name}")
            try:
                info = apk.getinfo(name)
            except KeyError as error:
                raise RuntimeError(f"Native payload missing from APK: {name}") from error
            if info.compress_type != zipfile.ZIP_STORED:
                raise RuntimeError(f"Native payload must be uncompressed: {name}")
            if info.file_size != item.get("size"):
                raise RuntimeError(f"Native payload size differs from runtime.json: {name}")
            digest = hashlib.sha256()
            with apk.open(info) as stream:
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(chunk)
            if digest.hexdigest() != item.get("sha256"):
                raise RuntimeError(f"Native payload digest differs from runtime.json: {name}")
        all_native = {name for name in apk.namelist() if name.startswith("lib/") and name.endswith(".so")}
        engine = f"lib/{abi}/libquickjs.so"
        if engine not in all_native:
            raise RuntimeError(f"QuickJS engine native library is missing: {apk_path}")
        verify_native_elf_abi(apk, abi)
        for name in all_native:
            if apk.getinfo(name).compress_type != zipfile.ZIP_STORED:
                raise RuntimeError(f"Native library is compressed: {name}")
        required_licenses = [
            "assets/compat-licenses/LICENSE-FongMi-GPL-3.0.md",
            "assets/compat-licenses/quickjs/Apache-2.0.txt",
            "assets/compat-licenses/quickjs/QuickJS-MIT.txt",
            "assets/compat-licenses/quickjs/GPL-3.0.txt",
        ]
        if module == "python":
            required_licenses.extend([
                "assets/compat-licenses/LICENSE-python-android-v1.1.0.md",
                "assets/compat-licenses/python-dependencies/README.txt",
            ])
        else:
            required_licenses.extend([
                f"assets/compat-licenses/LICENSE-nodejs-{NODE_VERSION}.txt",
                "assets/compat-licenses/NODE-RUNTIME-NOTICE.txt",
            ])
        for name in required_licenses:
            if name not in apk.namelist():
                raise RuntimeError(f"Required license/compatibility notice missing from APK: {name}")


def runtime_apk_path(upstream: Path, module: str, flavor: str, abi: str) -> Path:
    return (
        upstream / "runtime" / "build" / module / "outputs" / "apk" / flavor / "release"
        / f"runtime-{module}-{abi.replace('-', '_')}.apk"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--module", required=True, choices=("python", "nodejs"))
    parser.add_argument("--upstream", type=Path, default=DEFAULT_UPSTREAM)
    parser.add_argument("--compat-pack", type=Path, default=REPO_ROOT / "compat-pack")
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--patchelf", help="patchelf executable required for the Chaquopy Python runtime")
    parser.add_argument("--quickjs-sources", type=Path, required=True,
                        help="Java sources directory of the bundled js.eval engine")
    parser.add_argument("--quickjs-libs", type=Path, required=True,
                        help="directory holding <abi>/libquickjs.so for the bundled js.eval engine")
    args = parser.parse_args()

    upstream = args.upstream.resolve()
    if args.version_code <= 0 or not args.version_name.strip():
        raise RuntimeError("Runtime version must have a positive code and a non-empty name")
    profile = verify_upstream(upstream, args.module)
    zipalign = locate_tool("zipalign", "COMPAT_ZIPALIGN", "zipalign")
    apksigner = locate_tool("apksigner", "COMPAT_APKSIGNER", "apksigner")

    gradle_options = [
        f"-P{profile['property']}VersionCode={args.version_code}",
        f"-P{profile['property']}VersionName={args.version_name}",
    ]
    if args.module == "python":
        lock = ensure_python_lock(upstream)
        if not (upstream / "scripts/sync_python_runtime.py").is_file():
            raise RuntimeError("Pinned Python runtime sync script is missing")
        write_cxx_aar(upstream)
        patchelf = resolve_patchelf(args.patchelf)
        gradle_wrapper_python(upstream)
        with runtime_properties(upstream, tvPatchelf=str(patchelf)):
            gradle_command(upstream, "chaquo/runtime", "assembleArm32Release", "assembleArm64Release")
    else:
        lock = None
        print(
            f"WARNING: FongMi Android Node.js {NODE_VERSION} is end-of-life; "
            "it is not equivalent to desktop Node.js 24.",
            file=sys.stderr,
        )

    outputs = [
        (flavor, abi, runtime_apk_path(upstream, args.module, flavor, abi))
        for flavor, abi in ABI_FLAVORS.items()
    ]

    with runtime_license_assets(upstream, args.module, lock):
        with (
            quickjs_engine_sources(upstream, args.quickjs_sources, args.quickjs_libs),
            runtime_properties(upstream, **signing_properties()),
            runtime_key_password_source(upstream),
            node_client_runtime_revision_source(upstream, args.module),
        ):
            gradle_command(
                upstream,
                "runtime",
                f"-PtvRuntimeModule={args.module}",
                *gradle_options,
                "assembleArm32Release",
                "assembleArm64Release",
            )
        for flavor, abi, apk in outputs:
            if not apk.is_file():
                raise RuntimeError(f"Upstream Gradle task did not produce its ABI APK: {apk}")
            verify_runtime_apk(apk, args.module, abi, args.version_code, args.version_name, profile)
            run([zipalign, "-c", "-P16", "4", str(apk)], upstream)
            run([apksigner, "verify", "--verbose", "--print-certs", str(apk)], upstream)

        args.compat_pack.mkdir(parents=True, exist_ok=True)
        staged = []
        for _, abi, apk in outputs:
            destination = args.compat_pack / f"compat-{args.module}-android-{abi}.apk"
            temporary = destination.with_suffix(destination.suffix + ".part")
            shutil.copyfile(apk, temporary)
            if file_sha256(temporary) != file_sha256(apk):
                temporary.unlink(missing_ok=True)
                raise RuntimeError(f"APK copy verification failed: {destination.name}")
            staged.append((temporary, destination))
        for temporary, destination in staged:
            os.replace(temporary, destination)

    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, ValueError, KeyError, RuntimeError, json.JSONDecodeError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        print(f"compat Android runtime packaging failed: {error}", file=sys.stderr)
        raise SystemExit(1)
