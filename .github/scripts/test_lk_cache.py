"""Tests for LightKeeper CI cache pruning and fingerprinting."""

import os
from pathlib import Path
import tempfile
import unittest

import lk_cache


def _write(path, content=b"data", mtime=1_700_000_000):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(content)
    os.utime(path, (mtime, mtime))
    return path


class LkCacheTest(unittest.TestCase):
    """Verify cache pruning safety and fingerprint change sensitivity."""

    def test_prune_removes_buildtools_work_and_locks_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jar = _write(root / "jars/spigot/abc123/spigot-1.21.11.jar")
            work = _write(root / "jars/spigot/abc123/buildtools-work/craftbukkit.tmp")
            lock = _write(root / "jars/.lightkeeper-locks/cache.lock")
            eula = _write(root / "server/spigot/abc123/eula.txt")
            plugin = _write(root / "plugins/luckperms/LuckPerms.jar")

            removed = lk_cache.prune(root)

            self.assertEqual(len(removed), 2)
            self.assertFalse(work.parent.exists())
            self.assertFalse(lock.parent.exists())
            self.assertTrue(jar.is_file())
            self.assertTrue(eula.is_file())
            self.assertTrue(plugin.is_file())

    def test_fingerprint_ignores_rewritten_spigot_yml_and_detects_real_updates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jar = _write(root / "jars/spigot/key1/spigot-1.21.11.jar", b"jar-v1", mtime=1_700_000_000)
            _write(root / "jars/spigot/key1/BuildTools.jar", b"bt-v1", mtime=1_700_000_000)
            _write(root / "server/spigot/key1/eula.txt", b"eula=true", mtime=1_700_000_000)
            spigot_yml = _write(root / "server/spigot/key1/spigot.yml", b"timeout-time: 600", mtime=1_700_000_000)
            _write(root / "plugins/lp/LuckPerms.jar", b"lp-v1", mtime=1_700_000_000)

            first = lk_cache.evaluate_save(root, "lk-spigot-1.21.11-")
            self.assertTrue(first["has_cache"])
            self.assertTrue(first["should_save"])

            # Warm hit rewrites spigot.yml (watchdog config) without changing durable cache keys.
            _write(spigot_yml, b"timeout-time: 600\n", mtime=1_700_100_000)
            warm = lk_cache.evaluate_save(root, "lk-spigot-1.21.11-", matched_key=first["key"])
            self.assertEqual(warm["key"], first["key"])
            self.assertFalse(warm["should_save"])

            # Expiry rebuild updates the server JAR mtime -> triggers cache save.
            os.utime(jar, (1_700_800_000, 1_700_800_000))
            refreshed = lk_cache.evaluate_save(root, "lk-spigot-1.21.11-", matched_key=first["key"])
            self.assertNotEqual(refreshed["key"], first["key"])
            self.assertTrue(refreshed["should_save"])

            # New BuildTools/Paper cache key directory -> triggers cache save.
            _write(root / "jars/spigot/key2/spigot-1.21.11.jar", b"jar-v2", mtime=1_700_900_000)
            _write(root / "server/spigot/key2/eula.txt", b"eula=true", mtime=1_700_900_000)
            bumped = lk_cache.evaluate_save(root, "lk-spigot-1.21.11-", matched_key=refreshed["key"])
            self.assertNotEqual(bumped["key"], refreshed["key"])
            self.assertTrue(bumped["should_save"])

    def test_empty_or_incomplete_cache_never_saves(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            empty = lk_cache.evaluate_save(root, "lk-paper-")
            self.assertFalse(empty["has_cache"])
            self.assertFalse(empty["should_save"])
            self.assertEqual(empty["key"], "")

            # JAR without initialized base server is incomplete.
            _write(root / "jars/paper/key1/paper-1.21.11.jar")
            incomplete = lk_cache.evaluate_save(root, "lk-paper-")
            self.assertFalse(incomplete["has_cache"])
            self.assertFalse(incomplete["should_save"])


if __name__ == "__main__":
    unittest.main()
