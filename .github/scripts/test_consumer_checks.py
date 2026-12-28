"""Tests for consumer_checks CLI suite routing and external cache-root arguments."""

import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import consumer_checks


class ConsumerChecksUnitTest(unittest.TestCase):
    """Verify suite partitioning and optional external cache directory properties."""

    def test_suite_all_runs_every_scenario(self):
        checks = mock.MagicMock()
        checks.single_module.side_effect = lambda platform: (Path(f"/tmp/{platform}"), "cp")

        consumer_checks.run_suite(checks, "all")

        self.assertEqual(checks.single_module.call_args_list, [mock.call("paper"), mock.call("spigot")])
        checks.reactor.assert_called_once_with(Path("/tmp/paper"))
        checks.skip_controls.assert_called_once_with()
        checks.isolated_resolution.assert_called_once_with()

    def test_split_suites_cover_same_scenarios_without_overlap(self):
        paper_checks = mock.MagicMock()
        paper_checks.single_module.return_value = (Path("/tmp/paper"), "cp")
        consumer_checks.run_suite(paper_checks, "paper-single")
        paper_checks.single_module.assert_called_once_with("paper")
        paper_checks.reactor.assert_not_called()
        paper_checks.skip_controls.assert_not_called()
        paper_checks.isolated_resolution.assert_not_called()

        spigot_checks = mock.MagicMock()
        spigot_checks.single_module.return_value = (Path("/tmp/spigot"), "cp")
        consumer_checks.run_suite(spigot_checks, "spigot-reactor")
        spigot_checks.single_module.assert_called_once_with("spigot")
        spigot_checks.reactor.assert_called_once_with(Path("/tmp/spigot"))
        spigot_checks.skip_controls.assert_called_once_with()
        spigot_checks.isolated_resolution.assert_called_once_with()

    def test_cache_dir_adds_all_three_lightkeeper_cache_properties(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "out"
            cache = Path(tmp) / "lk-cache"
            output.mkdir()
            with mock.patch.dict(os.environ, {"JAVA_HOME": "/fake/jdk21"}):
                with_cache = consumer_checks.ConsumerChecks(output, cache_dir=cache)
                without_cache = consumer_checks.ConsumerChecks(output)

            self.assertEqual(without_cache.cache_args, ())
            self.assertEqual(
                with_cache.cache_args,
                (
                    f"-Dlightkeeper.jarCacheDirectoryRoot={cache.resolve() / 'jars'}",
                    f"-Dlightkeeper.baseServerCacheDirectoryRoot={cache.resolve() / 'server'}",
                    f"-Dlightkeeper.pluginArtifactCacheDirectoryRoot={cache.resolve() / 'plugins'}",
                ),
            )
            with mock.patch.object(with_cache, "run", return_value="ok") as run_mock:
                with_cache.maven(output, "verify", "verify")
            command = run_mock.call_args.args[0]
            for flag in with_cache.cache_args:
                self.assertIn(flag, command)


if __name__ == "__main__":
    unittest.main()
