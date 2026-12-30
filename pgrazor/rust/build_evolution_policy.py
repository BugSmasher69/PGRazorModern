#!/usr/bin/env python3
"""Build the Rust batch-evolution policy staticlibs for Android ABIs.

This is the explicit cross-build step for pgrazor/rust/pgr-evolution-policy.
It resolves the same pinned NDK as pgrazor/native_build.py (NDK r27d /
27.3.13750724), then runs cargo-ndk for each requested ABI and verifies the
expected per-ABI static library was produced. It never installs tools and
never enables the Rust policy in a production build by itself; consumption
is opt-in through pgrazor/native_build.py --rust-evolution-policy.

Prerequisites (one time, on a dev machine):
  * rustup with the pinned toolchain from pgrazor/rust/rust-toolchain.toml
  * Android targets: aarch64-linux-android and x86_64-linux-android
  * cargo-ndk (cargo install cargo-ndk)
  * the pinned Android NDK (ANDROID_NDK_HOME or the usual dev fallback)
"""

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
PGRAZOR_ROOT = SCRIPT_DIR.parent
CRATE_DIR = SCRIPT_DIR / "pgr-evolution-policy"
LIB_NAME = "libpgr_evolution_policy.a"
SUPPORTED_ABIS = ("arm64-v8a", "x86_64")
# cargo-ndk ABI name -> Rust target triple (for locating the built .a).
TRIPLE_BY_ABI = {
    "arm64-v8a": "aarch64-linux-android",
    "x86_64": "x86_64-linux-android",
}

sys.path.insert(0, str(PGRAZOR_ROOT))
import native_build  # noqa: E402


def sha256(path):
    with open(path, "rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def find_cargo():
    cargo = shutil.which("cargo")
    if not cargo:
        raise RuntimeError(
            "cargo not found. Install rustup (https://rustup.rs), then run "
            "`rustup target add aarch64-linux-android x86_64-linux-android` "
            "so the pinned toolchain in pgrazor/rust/rust-toolchain.toml is ready.")
    probe = subprocess.run([cargo, "ndk", "--version"],
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                           text=True)
    if probe.returncode != 0:
        raise RuntimeError(
            "cargo-ndk not found. Install it with: cargo install cargo-ndk")
    return cargo


def resolve_android_ndk(explicit=None):
    if explicit is not None:
        os.environ["ANDROID_NDK_HOME"] = str(Path(explicit).resolve())
    ndk, version = native_build.resolve_ndk(PGRAZOR_ROOT)
    return ndk, version


def build(abis, output_dir, ndk, offline=False):
    cargo = find_cargo()
    output_dir = Path(output_dir).resolve()
    command = [cargo, "ndk"]
    for abi in abis:
        command += ["-t", abi]
    command += ["-o", str(output_dir), "build", "--release"]
    if offline:
        command.append("--offline")

    env = dict(os.environ)
    env["ANDROID_NDK_HOME"] = str(ndk)
    # Keep cargo-ndk quiet on machines where ANDROID_NDK_ROOT points at a
    # different (preinstalled) NDK than the pinned one we resolved.
    env["ANDROID_NDK_ROOT"] = str(ndk)
    print("+", " ".join(command), flush=True)
    subprocess.run(command, cwd=str(CRATE_DIR), env=env, check=True)

    # cargo-ndk copies cdylib artifacts to the output directory; the
    # staticlib we actually ship stays under target/. Copy it next to the
    # per-ABI location CMake expects.
    for abi in abis:
        built = CRATE_DIR / "target" / TRIPLE_BY_ABI[abi] / "release" / LIB_NAME
        if not built.is_file():
            raise RuntimeError(
                "cargo build did not produce the expected staticlib: "
                + str(built))
        dest = output_dir / abi / LIB_NAME
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(built, dest)

    results = {}
    for abi in abis:
        lib = output_dir / abi / LIB_NAME
        if not lib.is_file():
            raise RuntimeError(
                "cargo-ndk did not produce the expected staticlib: " + str(lib))
        results[abi] = lib
        print(abi, "->", lib, lib.stat().st_size, "bytes sha256=" + sha256(lib))
    return results


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", action="append", dest="abis",
                        choices=SUPPORTED_ABIS,
                        help="ABI to build; repeat for several "
                             "(default: arm64-v8a and x86_64)")
    parser.add_argument("--ndk", type=Path, default=None,
                        help="Android NDK home (default: pinned-NDK resolution "
                             "from native_build.py)")
    parser.add_argument("--output-dir", type=Path,
                        default=CRATE_DIR / "android-jni-libs",
                        help="cargo-ndk output directory "
                             "(default: pgrazor/rust/pgr-evolution-policy/android-jni-libs)")
    parser.add_argument("--offline", action="store_true",
                        help="pass --offline to cargo (no dependency network access)")
    args = parser.parse_args(argv)

    abis = tuple(args.abis) if args.abis else SUPPORTED_ABIS
    ndk, version = resolve_android_ndk(args.ndk)
    print("NDK", version, "->", ndk)
    build(abis, args.output_dir, ndk, offline=args.offline)
    return 0


if __name__ == "__main__":
    sys.exit(main())
