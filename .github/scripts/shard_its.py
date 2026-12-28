#!/usr/bin/env python3
"""Deterministically partition integration tests across CI shards."""

import argparse
from pathlib import Path
import re


DEFAULT_SOURCE_DIR = Path(__file__).resolve().parents[2] / "lightkeeper-integration-tests/src/test/java"
FRESH_SERVER_PATTERN = re.compile(r"@FreshServer\b")
REUSABLE_SERVER_PATTERN = re.compile(r"@ReusableServer\b")
TEST_METHOD_PATTERN = re.compile(r"@(?:Test|ParameterizedTest|RepeatedTest)\b")


def discover_integration_tests(source_dir):
    """Discover every *IT.java file under source_dir with a deterministic runtime weight."""
    root = Path(source_dir)
    if not root.is_dir():
        raise ValueError(f"Integration test source directory does not exist: {root}")
    tests = []
    seen = set()
    for path in sorted(root.rglob("*IT.java")):
        if not path.is_file():
            continue
        name = path.stem
        if name in seen:
            raise ValueError(f"Duplicate integration test simple class name: {name}")
        seen.add(name)
        text = path.read_text(encoding="utf-8")
        fresh_servers = len(FRESH_SERVER_PATTERN.findall(text))
        test_methods = len(TEST_METHOD_PATTERN.findall(text))
        boot_weight = 0 if REUSABLE_SERVER_PATTERN.search(text) else 2
        weight = max(1, boot_weight + 2 * fresh_servers + test_methods)
        tests.append((name, weight))
    if not tests:
        raise ValueError(f"No *IT.java files found under {root}")
    return tests


def partition_shards(weighted_tests, total):
    """Assign integration tests across total balanced, disjoint shards."""
    if total < 1:
        raise ValueError(f"Shard total must be at least 1, got {total}")
    if len(weighted_tests) < total:
        raise ValueError(f"Cannot split {len(weighted_tests)} integration test(s) into {total} shards")
    buckets = [[0, []] for _ in range(total)]
    for name, weight in sorted(weighted_tests, key=lambda item: (-item[1], item[0])):
        target_index = min(range(total), key=lambda idx: (buckets[idx][0], len(buckets[idx][1]), idx))
        buckets[target_index][0] += weight
        buckets[target_index][1].append(name)
    return [sorted(classes) for _, classes in buckets]


def select_shard(source_dir, shard, total):
    """Return the sorted class names for 1-indexed shard out of total."""
    if shard < 1 or shard > total:
        raise ValueError(f"Shard index must be in 1..{total}, got {shard}")
    return partition_shards(discover_integration_tests(source_dir), total)[shard - 1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--shard", type=int, required=True, help="1-indexed shard number")
    parser.add_argument("--total", type=int, required=True, help="Total number of shards")
    parser.add_argument("--source-dir", type=Path, default=DEFAULT_SOURCE_DIR,
                        help="Integration test Java source root")
    args = parser.parse_args()
    print(",".join(select_shard(args.source_dir, args.shard, args.total)))


if __name__ == "__main__":
    main()
