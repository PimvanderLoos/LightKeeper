#!/usr/bin/env python3
"""Prune throwaway LightKeeper cache files and compute deterministic cache keys for CI."""

import argparse
import hashlib
from pathlib import Path
import shutil


def prune(cache_dir):
    """Remove throwaway BuildTools work trees and lock directories before saving a CI cache."""
    root = Path(cache_dir)
    removed = []
    if not root.is_dir():
        return removed
    for candidate in sorted(root.glob("jars/spigot/*/buildtools-work")):
        if candidate.is_dir():
            shutil.rmtree(candidate)
            removed.append(candidate)
    for lock_dir in sorted(root.glob("*/.lightkeeper-locks")):
        if lock_dir.is_dir():
            shutil.rmtree(lock_dir)
            removed.append(lock_dir)
    return removed


def fingerprint(cache_dir):
    """Hash durable server JAR, base-server EULA, and cached plugin identities and mtimes."""
    root = Path(cache_dir)
    jar_entries = []
    server_entries = []
    plugin_entries = []

    jars_root = root / "jars"
    if jars_root.is_dir():
        for jar in sorted(jars_root.glob("*/*/*.jar")):
            if jar.is_file() and jar.name.lower() != "buildtools.jar":
                jar_entries.append(_entry(root, jar))

    server_root = root / "server"
    if server_root.is_dir():
        for eula in sorted(server_root.glob("*/*/eula.txt")):
            if eula.is_file():
                server_entries.append(_entry(root, eula))

    plugins_root = root / "plugins"
    if plugins_root.is_dir():
        for plugin_file in sorted(plugins_root.rglob("*")):
            if plugin_file.is_file() and ".lightkeeper-locks" not in plugin_file.relative_to(plugins_root).parts:
                plugin_entries.append(_entry(root, plugin_file))

    has_cache = bool(jar_entries and server_entries)
    digest = hashlib.sha256()
    for line in (*jar_entries, *server_entries, *plugin_entries):
        digest.update(line.encode("utf-8") + b"\n")
    return has_cache, digest.hexdigest()[:16] if has_cache else ""


def _entry(root, path):
    stat = path.stat()
    return f"{path.relative_to(root).as_posix()}\0{stat.st_size}\0{int(stat.st_mtime)}"


def evaluate_save(cache_dir, prefix, matched_key=""):
    """Determine the target cache key and whether CI should upload a new cache entry."""
    has_cache, digest = fingerprint(cache_dir)
    key = f"{prefix}{digest}" if has_cache else ""
    should_save = has_cache and key != matched_key
    return {"has_cache": has_cache, "key": key, "should_save": should_save}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)

    prune_parser = commands.add_parser("prune")
    prune_parser.add_argument("--cache-dir", type=Path, required=True)

    fp_parser = commands.add_parser("fingerprint")
    fp_parser.add_argument("--cache-dir", type=Path, required=True)
    fp_parser.add_argument("--prefix", required=True)
    fp_parser.add_argument("--matched-key", default="")
    fp_parser.add_argument("--github-output", type=Path)

    args = parser.parse_args()
    if args.command == "prune":
        removed = prune(args.cache_dir)
        print(f"Pruned {len(removed)} temporary LightKeeper cache director{'y' if len(removed) == 1 else 'ies'}")
    else:
        result = evaluate_save(args.cache_dir, args.prefix, args.matched_key)
        if args.github_output is not None:
            with args.github_output.open("a", encoding="utf-8") as stream:
                stream.write(
                    f"has_cache={str(result['has_cache']).lower()}\n"
                    f"key={result['key']}\n"
                    f"should_save={str(result['should_save']).lower()}\n"
                )
        print(f"has_cache={result['has_cache']} should_save={result['should_save']} key={result['key']}")


if __name__ == "__main__":
    main()
