"""Tests for deterministic integration-test sharding."""

from pathlib import Path
import tempfile
import unittest

import shard_its


class ShardItsTest(unittest.TestCase):
    """Verify full IT coverage, deterministic balance, and boundary validation."""

    def test_repository_integration_tests_partition_completely(self):
        discovered = {name for name, _ in shard_its.discover_integration_tests(shard_its.DEFAULT_SOURCE_DIR)}
        self.assertGreaterEqual(len(discovered), 20)
        for total in (1, 2, 3, 4):
            with self.subTest(total=total):
                shards = [shard_its.select_shard(shard_its.DEFAULT_SOURCE_DIR, idx, total)
                          for idx in range(1, total + 1)]
                for classes in shards:
                    self.assertTrue(classes)
                    self.assertEqual(classes, sorted(classes))
                combined = [name for classes in shards for name in classes]
                self.assertEqual(len(combined), len(set(combined)))
                self.assertEqual(set(combined), discovered)

    def test_new_integration_test_is_included_automatically(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "AlphaIT.java").write_text("class AlphaIT { @Test void a() {} }\n", encoding="utf-8")
            (root / "BetaIT.java").write_text("class BetaIT { @Test void b() {} }\n", encoding="utf-8")
            (root / "AddedLaterIT.java").write_text(
                "class AddedLaterIT { @Test @FreshServer void c() {} }\n", encoding="utf-8")
            (root / "HelperTest.java").write_text("class HelperTest {}\n", encoding="utf-8")

            shard1 = shard_its.select_shard(root, 1, 2)
            shard2 = shard_its.select_shard(root, 2, 2)
            self.assertEqual(set(shard1) | set(shard2), {"AlphaIT", "BetaIT", "AddedLaterIT"})
            self.assertTrue(set(shard1).isdisjoint(shard2))

    def test_reusable_server_classes_weigh_less_than_isolated_classes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "IsolatedIT.java").write_text("class IsolatedIT { @Test void a() {} }\n", encoding="utf-8")
            (root / "ReusableIT.java").write_text(
                "@ReusableServer class ReusableIT { @Test void a() {} }\n", encoding="utf-8")

            weights = dict(shard_its.discover_integration_tests(root))
            self.assertLess(weights["ReusableIT"], weights["IsolatedIT"])

    def test_fresh_server_classes_balance_across_shards(self):
        weighted = [
            ("HeavyA_IT", 8),
            ("HeavyB_IT", 8),
            ("LightA_IT", 3),
            ("LightB_IT", 3),
        ]
        shards = shard_its.partition_shards(weighted, 2)
        self.assertIn("HeavyA_IT", shards[0])
        self.assertIn("HeavyB_IT", shards[1])
        self.assertEqual(len(shards[0]), 2)
        self.assertEqual(len(shards[1]), 2)

    def test_invalid_inputs_fail_clearly(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with self.assertRaises(ValueError):
                shard_its.discover_integration_tests(root)
            (root / "OnlyIT.java").write_text("class OnlyIT { @Test void a() {} }\n", encoding="utf-8")
            with self.assertRaises(ValueError):
                shard_its.select_shard(root, 0, 1)
            with self.assertRaises(ValueError):
                shard_its.select_shard(root, 2, 1)
            with self.assertRaises(ValueError):
                shard_its.select_shard(root, 1, 2)
            (root / "sub").mkdir()
            (root / "sub/OnlyIT.java").write_text("class OnlyIT {}\n", encoding="utf-8")
            with self.assertRaises(ValueError):
                shard_its.discover_integration_tests(root)


if __name__ == "__main__":
    unittest.main()
