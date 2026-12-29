"""Behavioral checks for source-derived consumer setup."""

import unittest
import xml.etree.ElementTree as ET

from setup_examples import presets


class SetupExamplesTest(unittest.TestCase):
    def test_single_module_includes_complete_lifecycle_and_starter(self):
        configuration = ET.fromstring("<project>" + presets()["single"] + "</project>")
        self.assertEqual(configuration.findtext("dependencies/dependency/artifactId"), "lightkeeper-junit-starter")
        self.assertEqual([goal.text for goal in configuration.findall("build/plugins/plugin/executions/execution/goals/goal")],
                         ["prepare-server", "integration-test", "verify"])
        self.assertEqual(configuration.findtext("build/plugins/plugin[artifactId='maven-failsafe-plugin']/configuration/failIfNoTests"), "true")

    def test_reactor_shares_repositories_and_only_e2e_prepares(self):
        data = presets()
        parent = ET.fromstring("<project>" + data["parent"] + "</project>")
        e2e = ET.fromstring("<project>" + data["e2e"] + "</project>")
        self.assertIsNone(parent.find("build"))
        self.assertEqual(parent.findtext("pluginRepositories/pluginRepository/id"), "eldonexus-snapshots")
        self.assertEqual([goal.text for goal in e2e.findall(".//goal")],
                         ["prepare-server", "integration-test", "verify"])
        self.assertEqual(e2e.findtext("dependencies/dependency/groupId"), "__PRODUCER_GROUP__")
        self.assertEqual(e2e.findtext("build/plugins/plugin/configuration/pluginUnderTest/groupId"), "__PRODUCER_GROUP__")
        self.assertIn("package example;", data["test"])


if __name__ == "__main__":
    unittest.main()
