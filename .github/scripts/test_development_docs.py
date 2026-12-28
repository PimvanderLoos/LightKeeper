"""Check the contributor guides against the actual LightKeeper source tree."""

import fnmatch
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


def maven_test_class_selectors(text):
    """Extract class selector patterns from -Dtest=... and -Dit.test=... examples."""
    for quoted, unquoted in re.findall(r"""-D(?:it\.)?test=(?:["']([^"'\s`]+)["']|([^"'\s`)]+))""", text):
        raw = quoted or unquoted
        for entry in raw.split(","):
            class_selector = entry.split("#", 1)[0].lstrip("!").strip()
            if class_selector:
                yield class_selector.rsplit(".", 1)[-1]


def has_package_javadoc(source):
    """Check that a package-info.java has a non-empty Javadoc comment before its package declaration."""
    package_decl = re.search(r"^\s*package\s+", source, re.MULTILINE)
    if package_decl is None:
        return False
    header = source[:package_decl.start()]
    for match in re.finditer(r"/\*\*(?!/)([\s\S]*?)\*/", header):
        body = re.sub(r"<[^>]+>", " ", match.group(1))
        if re.search(r"\w", body):
            return True
    return False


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
        for selector in maven_test_class_selectors(guide):
            if "*" in selector or "?" in selector:
                self.assertTrue(
                    any(fnmatch.fnmatchcase(name, selector) for name in tests),
                    f"No test class matches {selector} in testing.md",
                )
            else:
                self.assertIn(selector, tests, f"Unknown test class {selector} in testing.md")

    def test_production_packages_have_summaries(self):
        """Every production Java package needs a documented entry point."""
        packages = {path.parent for path in java_sources("main") if path.name != "module-info.java"}
        for package in sorted(packages):
            with self.subTest(package=package.relative_to(ROOT)):
                summary = package / "package-info.java"
                self.assertTrue(summary.is_file(), f"Missing {summary}")
                self.assertTrue(has_package_javadoc(summary.read_text(encoding="utf-8")), "Missing package Javadoc")

    def test_maven_test_class_selectors_handles_methods_and_lists(self):
        """Extract every class name when selectors include method filters, wildcards or quotes."""
        text = (
            "mvn -Dtest=ClassA#methodOne+methodTwo,ClassB test\n"
            "mvn '-Dit.test=FirstIT,SecondIT#fullLogin_shouldAck*,ThirdIT' verify\n"
            "Use `-Dtest=nl.example.QualifiedTest#caseA,!ExcludedTest` or (-Dtest=Glob*IT)."
        )
        self.assertEqual(
            list(maven_test_class_selectors(text)),
            ["ClassA", "ClassB", "FirstIT", "SecondIT", "ThirdIT", "QualifiedTest", "ExcludedTest", "Glob*IT"],
        )

    def test_has_package_javadoc_handles_tags_and_rejects_empty(self):
        """Accept Javadoc starting with tags or annotations and reject empty or non-Javadoc comments."""
        valid_examples = [
            "/** Summary. */\npackage nl.example;",
            "/**\n * {@link Foo} helpers.\n */\npackage nl.example;",
            "/**\n * <p>Internal helpers.\n */\n@org.jspecify.annotations.NullMarked\npackage nl.example;",
        ]
        invalid_examples = [
            "package nl.example;",
            "/** */\npackage nl.example;",
            "/**\n * <p></p>\n */\npackage nl.example;",
            "/**/\npackage nl.example;",
            "/* Block comment, not Javadoc. */\npackage nl.example;",
            "package nl.example;\n/** Too late. */",
        ]
        for source in valid_examples:
            with self.subTest(valid=source):
                self.assertTrue(has_package_javadoc(source))
        for source in invalid_examples:
            with self.subTest(invalid=source):
                self.assertFalse(has_package_javadoc(source))
