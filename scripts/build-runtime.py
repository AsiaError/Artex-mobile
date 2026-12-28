#!/usr/bin/env python3
"""Build trimmed, binary-patched Termux aarch64 PostgreSQL + shell runtime.bin."""

import gzip
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from collections import deque

TERMUX_MIRROR = "https://packages.termux.dev/apt/termux-main"
PACKAGES_URL = f"{TERMUX_MIRROR}/dists/stable/main/binary-aarch64/Packages.gz"

OLD_PREFIX = b"/data/data/com.termux/"
NEW_PREFIX = b"/data/data/com.artexm/"
assert len(OLD_PREFIX) == len(NEW_PREFIX)

ROOT_PACKAGES = [
    "postgresql",
    "bash",
    "coreutils",
    "curl",
    "grep",
    "sed",
    "ca-certificates",
    "libandroid-shmem",
    "libandroid-posix-semaphore",
]

SKIP_PACKAGES = {
    "dpkg",
    "apt",
    "termux-tools",
    "termux-exec",
    "termux-keyring",
    "termux-licenses",
    "dash",
    "debianutils",
}

TRIM_DIRS = [
    "usr/share/doc",
    "usr/share/man",
    "usr/share/info",
    "usr/share/locale",
    "usr/share/bash-completion",
    "usr/include",
    "usr/lib/pkgconfig",
    "usr/lib/cmake",
]


def parse_packages(raw_text: str) -> dict[str, dict[str, str]]:
    pkgs: dict[str, dict[str, str]] = {}
    for stanza in raw_text.strip().split("\n\n"):
        rec: dict[str, str] = {}
        last_key = None
        for line in stanza.splitlines():
            if line.startswith((" ", "\t")) and last_key:
                rec[last_key] += " " + line.strip()
            elif ":" in line:
                k, v = line.split(":", 1)
                last_key = k.strip()
                rec[last_key] = v.strip()
        name = rec.get("Package")
        if name:
            pkgs[name] = rec
    return pkgs


def resolve_deps(pkgs: dict[str, dict[str, str]], roots: list[str]) -> list[str]:
    visited: set[str] = set()
    queue = deque(roots)
    order: list[str] = []

    while queue:
        name = queue.popleft()
        if name in visited or name in SKIP_PACKAGES:
            continue
        if name not in pkgs:
            raise RuntimeError(f"Required runtime dependency is missing from the Termux package index: {name}")
        visited.add(name)
        order.append(name)

        deps_raw = pkgs[name].get("Depends", "")
        for part in deps_raw.split(","):
            part = part.strip()
            if not part:
                continue
            # Handle alternatives like "pkgA | pkgB"
            chosen = None
            for alt in part.split("|"):
                cand = re.sub(r"\s*\(.*?\)", "", alt).strip()
                cand = cand.split(":")[0].strip()
                if cand in pkgs and cand not in SKIP_PACKAGES:
                    chosen = cand
                    break
            if chosen is None:
                alternatives = [re.sub(r"\\s*\\(.*?\\)", "", alt).strip().split(":")[0].strip() for alt in part.split("|")]
                if not all(candidate in SKIP_PACKAGES for candidate in alternatives):
                    raise RuntimeError(f"No available package alternative for dependency {part!r} required by {name}")
            elif chosen not in visited:
                queue.append(chosen)
    return order


def download_and_extract(pkgs: dict[str, dict[str, str]], names: list[str], stage_dir: str) -> None:
    deb_dir = os.path.join(stage_dir, "debs")
    extract_dir = os.path.join(stage_dir, "extracted")
    os.makedirs(deb_dir, exist_ok=True)
    os.makedirs(extract_dir, exist_ok=True)

    for i, name in enumerate(names, 1):
        filename = pkgs[name]["Filename"]
        expected_sha256 = pkgs[name].get("SHA256", "").strip().lower()
        if not expected_sha256:
            raise RuntimeError(f"Package index has no SHA256 checksum for {name}")
        url = f"{TERMUX_MIRROR}/{filename}"
        deb_path = os.path.join(deb_dir, os.path.basename(filename))
        print(f"[{i}/{len(names)}] Fetching {name}...")
        urllib.request.urlretrieve(url, deb_path)
        digest = hashlib.sha256()
        with open(deb_path, "rb") as package_file:
            for chunk in iter(lambda: package_file.read(1024 * 1024), b""):
                digest.update(chunk)
        if digest.hexdigest().lower() != expected_sha256:
            os.remove(deb_path)
            raise RuntimeError(f"SHA256 verification failed for runtime package {name}")
        subprocess.run(["dpkg-deb", "-x", deb_path, extract_dir], check=True)


def patch_and_normalize(usr_dir: str) -> None:
    for rel in TRIM_DIRS:
        target = os.path.join(os.path.dirname(usr_dir), rel)
        if os.path.isdir(target):
            shutil.rmtree(target, ignore_errors=True)

    # Create required tmp and etc directories
    usr_tmp = os.path.join(usr_dir, "tmp")
    usr_var_tmp = os.path.join(usr_dir, "var", "tmp")
    usr_etc = os.path.join(usr_dir, "etc")
    os.makedirs(usr_tmp, exist_ok=True)
    os.makedirs(usr_var_tmp, exist_ok=True)
    os.makedirs(usr_etc, exist_ok=True)

    hosts = os.path.join(usr_etc, "hosts")
    if not os.path.exists(hosts):
        with open(hosts, "w", encoding="utf-8") as f:
            f.write("127.0.0.1 localhost\n::1 localhost\n")

    resolv = os.path.join(usr_etc, "resolv.conf")
    if not os.path.exists(resolv):
        with open(resolv, "w", encoding="utf-8") as f:
            f.write("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")

    patched_files = 0
    for root, dirs, files in os.walk(usr_dir):
        for fn in files:
            fp = os.path.join(root, fn)
            if os.path.islink(fp):
                continue
            # Remove static archives to save space
            if fn.endswith(".a") or fn.endswith(".la"):
                os.remove(fp)
                continue
            with open(fp, "rb") as f:
                data = f.read()
            if OLD_PREFIX in data:
                data = data.replace(OLD_PREFIX, NEW_PREFIX)
                with open(fp, "wb") as f:
                    f.write(data)
                patched_files += 1
    print(f"Binary-patched {OLD_PREFIX.decode()} -> {NEW_PREFIX.decode()} in {patched_files} files.")


def pack_runtime(usr_dir: str, out_path: str) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    bin_prefix = os.path.join(usr_dir, "bin") + os.sep
    libexec_prefix = os.path.join(usr_dir, "libexec") + os.sep
    usr_tmp = os.path.join(usr_dir, "tmp")
    usr_var_tmp = os.path.join(usr_dir, "var", "tmp")

    def normalize_tarinfo(ti: tarfile.TarInfo) -> tarfile.TarInfo:
        ti.uid = 0
        ti.gid = 0
        ti.uname = "root"
        ti.gname = "root"
        if ti.issym() or ti.islnk():
            return ti
        full = os.path.join(os.path.dirname(usr_dir), ti.name)
        if ti.isdir():
            if full in (usr_tmp, usr_var_tmp):
                ti.mode = 0o777
            else:
                ti.mode = 0o755
        elif ti.isreg():
            base = os.path.basename(full)
            is_exe = (
                full.startswith(bin_prefix)
                or full.startswith(libexec_prefix)
                or base.endswith(".so")
                or ".so." in base
            )
            ti.mode = 0o755 if is_exe else 0o644
        return ti

    with tarfile.open(out_path, "w:gz", compresslevel=6) as tf:
        tf.add(usr_dir, arcname="usr", filter=normalize_tarinfo)

    size_mb = os.path.getsize(out_path) / (1024 * 1024)
    print(f"Packed runtime.bin -> {out_path} ({size_mb:.2f} MB)")


def main() -> None:
    out_path = sys.argv[1] if len(sys.argv) > 1 else "app/src/main/assets/runtime.bin"
    print(f"Downloading Termux aarch64 package index from {PACKAGES_URL}...")
    with urllib.request.urlopen(PACKAGES_URL) as resp:
        raw = gzip.decompress(resp.read()).decode("utf-8", errors="replace")

    pkgs = parse_packages(raw)
    selected = resolve_deps(pkgs, ROOT_PACKAGES)
    print(f"Resolved {len(selected)} packages: {', '.join(selected)}")

    with tempfile.TemporaryDirectory(prefix="artex-rt-") as stage:
        download_and_extract(pkgs, selected, stage)
        usr_dir = os.path.join(stage, "extracted", "data", "data", "com.termux", "files", "usr")
        if not os.path.isdir(usr_dir):
            raise RuntimeError(f"Expected Termux usr dir not found at {usr_dir}")
        patch_and_normalize(usr_dir)
        pack_runtime(usr_dir, out_path)


if __name__ == "__main__":
    main()
