"""Check the contributor guides against the actual LightKeeper source tree."""

from pathlib import Path
import re
import unittest
from urllib.parse import unquote, urlsplit


ROOT = Path(__file__).resolve().parents[2]
GUIDES = ROOT / "docs/development"


def java_sources(scope):
    """Include nested NMS modules, excluding generated trees and temporary Maven fixtures."""
    for source in ROOT.glob(f"lightkeeper-*/**/src/{scope}/java"):
        if "target" not in source.relative_to(ROOT).parts:
            yield from source.rglob("*.java")


class DevelopmentDocsTest(unittest.TestCase):
    """Catch stale navigation, Maven test examples and missing package documentation."""

    def test_local_links(self):
        """Check inline links and named Java references, including simple Markdown heading fragments."""
        documents = [
            ROOT / "AGENTS.md", ROOT / "CONTRIBUTING.md", ROOT / ".github/scripts/README.md",
            ROOT / "docs/README.md", ROOT / "docs/usage-reference.md",
            ROOT / ".agents/skills/lightkeeper-testing/SKILL.md", *GUIDES.glob("*.md"),
        ]
        for document in documents:
            text = document.read_text(encoding="utf-8")
            references = dict(re.findall(r"^\[([^\]\n]+)\]: +(\S+)", text, re.MULTILINE))
            for label, key in re.findall(r"\[([^\]\n]+)\]\[([^\]\n]*)\]", text):
                self.assertIn(key or label, references, f"Undefined reference in {document}")
            inline = re.findall(r"\]\(([^)\s]+)\)", text)
            for link in [*references.values(), *inline]:
                url = urlsplit(link)
                if url.scheme or url.netloc:
                    continue
                with self.subTest(document=document.relative_to(ROOT), link=link):
                    target = (document.parent / unquote(url.path)).resolve() if url.path else document
                    self.assertTrue(target.is_relative_to(ROOT), "Link leaves the repository")
                    self.assertTrue(target.is_file(), f"Missing file {target}")
                    if url.fragment and target.suffix == ".md":
                        headings = re.findall(r"^#+ +(.+)$", target.read_text(encoding="utf-8"), re.MULTILINE)
                        anchors = {re.sub(r"[^\w -]", "", h.lower()).replace(" ", "-") for h in headings}
                        self.assertIn(unquote(url.fragment), anchors)

    def test_maven_examples_select_existing_tests(self):
        """Reject missing test classes even when upstream Surefire allows an unmatched selector."""
        guide = (GUIDES / "testing.md").read_text(encoding="utf-8")
        tests = {path.stem for path in java_sources("test")}
        for selection in re.findall(r"-D(?:it\.)?test=([\w,]+)", guide):
            for name in selection.split(","):
                self.assertIn(name, tests, f"Unknown test class {name} in testing.md")

    def test_production_packages_have_summaries(self):
        """Every production Java package needs a documented entry point."""
        packages = {path.parent for path in java_sources("main") if path.name != "module-info.java"}
        for package in sorted(packages):
            with self.subTest(package=package.relative_to(ROOT)):
                summary = package / "package-info.java"
                self.assertTrue(summary.is_file(), f"Missing {summary}")
                self.assertRegex(summary.read_text(encoding="utf-8"), r"/\*\*[\s*]*\w", "Missing package Javadoc")
