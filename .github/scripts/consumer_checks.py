#!/usr/bin/env python3
"""Exercise installed SDK artifacts from independent, external Maven consumers."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape
import zipfile


SOURCE = Path(__file__).resolve().parents[2]
SDK_GROUP = Path("nl/pim16aap2/lightkeeper")
VERSION = "1.2.0-SNAPSHOT"
METHOD = ("example.SourceFreshnessIT#packagedCommand_shouldReturnCurrentProductionRevision"
          "(nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework)")


def require(condition, message):
    """Fail with a bounded, actionable assertion instead of silently skipping a scenario."""
    if not condition:
        raise AssertionError(message)


class ConsumerChecks:
    """Run real Maven/JUnit processes; retain diagnostics outside the source checkout."""

    def __init__(self, output, cache_dir=None):
        self.output = output
        self.repository = Path.home() / ".m2/repository"
        self.java = str(Path(os.environ["JAVA_HOME"]) / "bin/java")
        self.settings = output / "settings.xml"
        self.settings.write_text(
            '<settings><mirrors><mirror><id>installed-lightkeeper</id>'
            '<mirrorOf>eldonexus-snapshots</mirrorOf>'
            f'<url>{escape(self.repository.as_uri())}</url>'
            '</mirror></mirrors></settings>')
        if cache_dir is not None:
            cache_root = cache_dir.resolve()
            self.cache_args = (
                f"-Dlightkeeper.jarCacheDirectoryRoot={cache_root / 'jars'}",
                f"-Dlightkeeper.baseServerCacheDirectoryRoot={cache_root / 'server'}",
                f"-Dlightkeeper.pluginArtifactCacheDirectoryRoot={cache_root / 'plugins'}",
            )
        else:
            self.cache_args = ()
        self.completed = []

    def copy(self, name, destination):
        """Copy committed examples without an enclosing LK reactor or its .mvn settings."""
        return Path(shutil.copytree(SOURCE / "examples" / name, self.output / destination))

    def run(self, command, directory, name, succeeds=True):
        """Bound a process and its children, retaining a separate log per invocation."""
        log = self.output / f"{name}.log"
        with log.open("w") as stream:
            process = subprocess.Popen(command, cwd=directory, stdout=stream,
                                       stderr=subprocess.STDOUT, start_new_session=True)
            try:
                code = process.wait(timeout=600)
            except BaseException:
                import signal
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                raise
        text = log.read_text(errors="replace")
        require((code == 0) == succeeds,
                f"Unexpected exit {code}: {name}. See {log}\n{text[-5000:]}")
        return text

    def maven(self, directory, name, *arguments, succeeds=True):
        return self.run(["mvn", "--batch-mode", "--no-transfer-progress", "--settings",
                         str(self.settings), *self.cache_args, *arguments], directory, name, succeeds)

    def classpath(self, directory, reactor=False):
        """Resolve from Maven artifacts, never append SDK target/classes directories."""
        arguments = ["org.apache.maven.plugins:maven-dependency-plugin:3.11.0:build-classpath",
                     "-Dmdep.outputFile=target/test-classpath.txt", "-DincludeScope=test"]
        if reactor:
            arguments = ["-pl", ":e2e", "-am", *arguments]
        self.maven(directory, directory.name + "-classpath", *arguments)
        module = directory / "e2e" if reactor else directory
        return str(module / "target/test-classes") + os.pathsep + (
            module / "target/test-classpath.txt").read_text().strip()

    def native(self, directory, cp, name, expected, selectors, count, succeeds=True, jvm=()):
        return self.run([self.java, f"-Dexpected.version={expected}",
                         f"-Dexpected.test.count={count}", *jvm, "-cp", cp,
                         "example.DirectJUnitLauncher", *selectors], directory, name, succeeds)

    def single_module(self, platform):
        root = self.copy("single-module", "single-" + platform)
        before = {path.relative_to(root): path.read_bytes() for path in root.rglob("*") if path.is_file()}
        doctor = self.maven(root, platform + "-doctor", "lightkeeper:doctor")
        after = {path.relative_to(root): path.read_bytes() for path in root.rglob("*") if path.is_file()}
        require(before == after and "[OK] Preparation" in doctor and "[WARN] Packaged JAR" in doctor,
                "Setup doctor wrote project state or rejected a valid unbuilt consumer")
        # Ordinary unit tests must remain independent of any server provisioning.
        log = self.maven(root, platform + "-unit", "-Dtest=OrdinaryUnitTest", "test")
        require("LK_BUILD:" not in log and not (root / ".lightkeeper/snapshots").exists()
                and not (root / "target/lightkeeper-server").exists(),
                "An unrelated unit test triggered LightKeeper preparation")
        log = self.maven(root, platform + "-verify", f"-Dlightkeeper.serverType={platform}",
                         f"-Dexpected.platform={platform.upper()}", "-Dit.test=GettingStartedIT,SourceFreshnessIT", "verify")
        require("LK_BUILD:" not in log, "Failsafe unexpectedly invoked a nested producer build")
        cp = self.classpath(root)
        source = root / "src/main/java/example/ConsumerPlugin.java"
        source.write_text(source.read_text().replace("code-v1:", "code-v2:"))
        pom = root / "pom.xml"
        pom.write_text(pom.read_text().replace("<consumer.revision>v1", "<consumer.revision>v2"))
        (root / "target/consumer-plugin-1.0.jar").unlink()
        shutil.rmtree(root / "target/lightkeeper-server")
        expected = "code-v2:resource-v2:present"
        log = self.native(root, cp, platform + "-native-method", expected, [METHOD], 1,
                          jvm=[f"-Dexpected.platform={platform.upper()}"])
        require(log.count("LK_BUILD:") == 1, "Native method did not build exactly once")
        require("LK_PROGRESS: Compiling production inputs" in log and "cache" in log
                and "Server and agent ready for tests" in log,
                "Native launch did not expose actual build/cache/startup progress")
        self.parallel_classes(root, cp, platform, expected)
        if platform == "paper":
            self.missing_preparation(root)
            # Deleting a resource needs a clean Maven build to remove the old output.
            (root / "src/main/resources/removed.txt").unlink()
            expected = "code-v2:resource-v2:removed"
            self.maven(root, "removed-resource", "-Dit.test=SourceFreshnessIT", f"-Dexpected.version={expected}",
                       "clean", "verify")
            with zipfile.ZipFile(root / "target/consumer-plugin-1.0.jar") as jar:
                require("removed.txt" not in jar.namelist(), "Deleted resource survived clean packaging")
            self.single_launch_cases(root, self.classpath(root), expected)
        self.completed.append(f"{platform}: ordinary unit, normal Failsafe, native source/POM/resource freshness")
        return root, cp

    def missing_preparation(self, root):
        """A previous successful runtime must not authorize a new Maven test launch."""
        for name, args in (
            ("early-surefire", ["-Dtest=SourceFreshnessIT", "test"]),
            ("skipped-preparation", ["-Dlightkeeper.skip=true", "-Dit.test=SourceFreshnessIT", "verify"]),
        ):
            log = self.maven(root, name, *args, succeeds=False)
            require("has not captured packaged runtime" in log and "LK_BUILD:" not in log,
                    f"{name} must report the missing export without launching another Maven build")
        self.completed.append("unprepared Surefire and Failsafe runs reject stale exports without nested Maven")

    def parallel_classes(self, root, cp, platform, expected):
        selectors = [
            "example.SourceFreshnessIT",
            "example.FreshSessionIT",
            "example.ReusableSessionFirstIT",
            "example.ReusableSessionSecondIT",
            "example.IndependentSessionIT",
        ]
        log = self.native(
            root, cp, platform + "-native-parallel-classes", expected, selectors, 6,
            jvm=[
                f"-Dexpected.platform={platform.upper()}",
                "-Djunit.jupiter.execution.parallel.enabled=true",
                "-Djunit.jupiter.execution.parallel.mode.default=same_thread",
                "-Djunit.jupiter.execution.parallel.mode.classes.default=concurrent",
                "-Djunit.jupiter.execution.parallel.config.strategy=fixed",
                "-Djunit.jupiter.execution.parallel.config.fixed.parallelism=4",
                "-Dlightkeeper.maxConcurrentServers=2",
                "-Dconsumer.expectParallelServers=true",
                "-Dconsumer.expectedParallelDirectories=4",
            ],
        )
        require(log.count("LK_BUILD:") == 1, "Parallel classes did not share one producer build")
        require("fresh-process-and-restart-retain-world=true" in log and
                "reusable-classes-shared-server=true" in log and
                "independent-class-clean-world=true" in log and
                "SESSION_PROOF parallel-peak-servers=2 distinct-directories=4 distinct-concurrent-ports=true" in log,
                "Parallel session isolation/reuse/restart/overlap proof missing")
        self.completed.append(f"{platform}: parallel JUnit test classes with maxConcurrentServers=2")

    def single_launch_cases(self, root, cp, expected):
        selectors = [
            "example.SourceFreshnessIT",
            "example.FreshSessionIT",
            "example.ReusableSessionFirstIT",
            "example.ReusableSessionSecondIT",
            "example.IndependentSessionIT",
        ]
        log = self.native(root, cp, "native-multiple-classes", expected, selectors, 6)
        require(log.count("LK_BUILD:") == 1, "Classes did not share one producer build")
        require("fresh-process-and-restart-retain-world=true" in log and
                "reusable-classes-shared-server=true" in log and
                "independent-class-clean-world=true" in log, "Session isolation/reuse/restart proof missing")
        source = root / "src/main/java/example/ConsumerPlugin.java"
        original = source.read_text()
        try:
            source.write_text(original + "\ninvalid producer java source\n")
            log = self.native(root, cp, "native-failed-producer", expected,
                              ["example.SourceFreshnessIT", "example.IndependentSessionIT"], 2, False)
            require(log.count("LK_BUILD:") == 1 and "No previous runtime will be used" in log,
                    "A failed build was retried or an old runtime reused")
            match = re.search(r"log: (.*maven.log)", log)
            require(match is not None and "COMPILATION ERROR" in Path(match[1]).read_text(),
                    "Original producer compilation diagnostic missing")
            report = Path(match[1]).with_name("index.html")
            require(report.is_file() and "ConsumerPlugin.java" in report.read_text()
                    and "Next action" in report.read_text() and "Cause:" in log,
                    "Failed producer did not retain an actionable consolidated report")
        finally:
            source.write_text(original)
        self.native(root, cp, "native-after-failure", expected, [METHOD], 1)
        self.completed.append("multiple classes, restart persistence, clean sessions, failure recovery")
        self.active_artifact(root, cp, expected)
        self.intentional_failure(root, cp)
        self.selector_cases(root, cp, expected.replace("code-v2:", "code-v3:"))

    def active_artifact(self, root, cp, expected):
        probe = self.output / "active-session-probe"
        probe.mkdir()
        with ThreadPoolExecutor(max_workers=1) as workers:
            launch = workers.submit(self.native, root, cp, "native-active-session", expected,
                                    ["example.StableArtifactIT"], 1, True,
                                    [f"-Dconsumer.probeDirectory={probe}"])
            deadline = time.monotonic() + 120
            while not (probe / "session-ready").exists():
                if launch.done():
                    launch.result()
                    raise AssertionError("Active-session test did not publish readiness")
                require(time.monotonic() < deadline, "Timed out waiting for the active session")
                time.sleep(0.1)
            try:
                source = root / "src/main/java/example/ConsumerPlugin.java"
                source.write_text(source.read_text().replace("code-v2:", "code-v3:"))
                self.maven(root, "rebuild-during-active-session", "-DskipTests", "package")
            finally:
                (probe / "producer-rebuilt").write_text("continue")
            launch.result()
        self.native(root, cp, "native-after-active-session", expected.replace("code-v2:", "code-v3:"), [METHOD], 1)
        self.completed.append("active session retains private v2 JAR while real Maven builds v3; next launch sees v3")

    def intentional_failure(self, root, cp):
        descriptor = root / "src/main/resources/plugin.yml"
        original = descriptor.read_text()
        try:
            descriptor.write_text(original.replace("main: example.ConsumerPlugin", "main: example.IntentionallyAbsent"))
            self.native(root, cp, "native-intentional-load-failure", "unused",
                        ["example.IntentionalLoadFailureIT"], 1, jvm=["-Dconsumer.expectAbsent=true"])
        finally:
            descriptor.write_text(original)
        self.completed.append("valid descriptor with intentional load failure reaches a passing absence assertion")

    def skip_controls(self):
        for flag in ("skipITs", "maven.test.skip"):
            root = self.copy("single-module", "skip-" + flag)
            self.maven(root, "skip-" + flag, f"-D{flag}=true", "verify")
            require(not (root / "target/lightkeeper-server").exists(),
                    f"Skipped tests still provisioned a server: {flag}")
        root = self.copy("single-module", "no-matching-its")
        log = self.maven(root, "no-matching-its", "-Dit.test=DefinitelyMissingIT", "verify", succeeds=False)
        require("No tests matching pattern" in log, "Missing IT selection did not fail clearly")
        self.completed.append("skipITs/maven.test.skip avoid provisioning; no matching active IT fails clearly")

    def selector_cases(self, root, cp, expected):
        pom = root / "pom.xml"
        original = pom.read_text()
        namespace = "{http://maven.apache.org/POM/4.0.0}"
        ET.register_namespace("", namespace[1:-1])
        project = ET.fromstring(original)
        plugins = project.find(namespace + "build/" + namespace + "plugins")
        selected = next(plugin for plugin in plugins
                        if plugin.findtext(namespace + "artifactId") == "lightkeeper-maven-plugin")
        configuration = ET.SubElement(selected, namespace + "configuration")
        target = ET.SubElement(configuration, namespace + "pluginUnderTest")
        classifier = ET.SubElement(target, namespace + "classifier")
        classifier.text = "deploy"
        plugins.append(ET.fromstring('''<plugin xmlns="http://maven.apache.org/POM/4.0.0">
            <artifactId>maven-jar-plugin</artifactId><version>3.5.1</version><executions><execution>
            <id>deploy-artifact</id><phase>package</phase><goals><goal>jar</goal></goals>
            <configuration><classifier>deploy</classifier></configuration></execution></executions></plugin>'''))
        try:
            pom.write_text(ET.tostring(project, encoding="unicode"))
            self.native(root, cp, "native-attached-classifier", expected, [METHOD], 1)
            target.remove(classifier)
            path = ET.SubElement(target, namespace + "path")
            path.text = "${project.build.directory}/consumer-plugin-1.0-deploy.jar"
            pom.write_text(ET.tostring(project, encoding="unicode"))
            self.native(root, cp, "native-explicit-path", expected, [METHOD], 1)
            path.text = "${project.build.directory}/intentionally-missing.jar"
            pom.write_text(ET.tostring(project, encoding="unicode"))
            log = self.native(root, cp, "native-invalid-explicit-path", expected, [METHOD], 1, False)
            require("No previous runtime will be used" in log,
                    "Invalid explicit artifact silently fell back to a valid main artifact")
        finally:
            pom.write_text(original)
        self.completed.append("attached classifier and explicit JAR path work; invalid explicit path never falls back")

    def reactor(self, launcher_root):
        root = self.copy("reactor", "reactor")
        doctor = self.maven(root, "reactor-doctor", "-pl", ":e2e", "-am",
                            f"nl.pim16aap2.lightkeeper:lightkeeper-maven-plugin:{VERSION}:doctor")
        require("[OK] Preparation" in doctor, "Doctor did not find the E2E module from the reactor root")
        source = root / "core/src/main/java/example/internal/Revision.java"
        original = source.read_text()
        source.write_text(original.replace('return "v1";', 'return "stale-installed";'))
        self.maven(root, "reactor-install-stale", "-pl", ":packager", "-am", "-DskipTests", "install")
        source.write_text(original)
        log = self.maven(root, "reactor-current-verify", "-pl", ":e2e", "-am", "verify")
        require("LK_BUILD:" not in log, "Reactor Failsafe invoked another producer build")
        cp = self.classpath(root, True)
        # The launcher is test infrastructure, after the owning module's anchor on the classpath.
        cp += os.pathsep + str(launcher_root / "target/test-classes")
        source.write_text(original.replace('return "v1";', 'return "v2";'))
        log = self.native(root, cp, "reactor-native-v2", "v2", [METHOD], 1)
        require(log.count("LK_BUILD:") == 1, "Reactor source refresh did not build exactly once")
        with zipfile.ZipFile(root / "packager/target/Actual-Assembly-Plugin.jar") as jar:
            require("shaded/example/internal/Revision.class" in jar.namelist(),
                    "Final Assembly artifact lost Shade relocation")
        self.completed.append("reactor: stale installed artifact defeated, current Shade/Assembly replacement tested")
        self.both_servers()

    def both_servers(self):
        """Exercise different plugin repositories in one reactor and two preparations in one test module."""
        root = self.copy("reactor", "both-servers")
        parent = ET.parse(root / "pom.xml")
        module = ET.parse(root / "e2e/pom.xml")
        ns = "{http://maven.apache.org/POM/4.0.0}"
        ET.register_namespace("", ns[1:-1])
        repositories = parent.find(ns + "pluginRepositories")
        parent.getroot().remove(repositories)
        module.getroot().append(repositories)
        for plugin in module.findall(f"{ns}build/{ns}plugins/{ns}plugin"):
            artifact = plugin.findtext(ns + "artifactId")
            if artifact not in ("lightkeeper-maven-plugin", "maven-failsafe-plugin"):
                continue
            executions = plugin.find(ns + "executions")
            template = executions.find(ns + "execution")
            executions.remove(template)
            for server in ("paper", "spigot"):
                execution = deepcopy(template)
                config = ET.SubElement(execution, ns + "configuration")
                if artifact == "lightkeeper-maven-plugin":
                    execution.find(ns + "id").text = server
                    ET.SubElement(config, ns + "serverType").text = server
                    ET.SubElement(config, ns + "serverWorkDirectoryRoot").text = f"${{project.build.directory}}/servers/{server}"
                    ET.SubElement(config, ns + "runtimeManifestPath").text = f"${{project.build.directory}}/lightkeeper/{server}.json"
                else:
                    ET.SubElement(execution, ns + "id").text = f"test-{server}"
                    properties = ET.SubElement(config, ns + "systemPropertyVariables")
                    ET.SubElement(properties, ns + "lightkeeper.executionId").text = server
                    ET.SubElement(properties, ns + "expected.platform").text = server.upper()
                    reports = f"${{project.build.directory}}/failsafe-reports/{server}"
                    ET.SubElement(config, ns + "reportsDirectory").text = reports
                    ET.SubElement(config, ns + "summaryFile").text = f"{reports}/failsafe-summary.xml"
                executions.append(execution)
        parent.write(root / "pom.xml")
        module.write(root / "e2e/pom.xml")
        log = self.maven(root, "both-servers", "verify")
        require(log.count(":prepare-server (") == 2 and "LK_BUILD:" not in log,
                "Expected exactly two preparations without nested Maven builds")
        for server in ("paper", "spigot"):
            summary = root / "e2e/target/failsafe-reports" / server / "failsafe-summary.xml"
            require(ET.parse(summary).findtext("completed") == "1", f"Missing {server} test")
        for path in root.rglob(".lightkeeper/build"):
            require(not (path / "outputs.lock").exists() and not (path / "owner.json").exists(),
                    "Preparing the reactor should not lock build outputs")
        self.completed.append("Paper and Spigot verified in one reactor build with E2E-only plugin repository")

    def isolated_resolution(self):
        root = self.copy("single-module", "isolated-consumer")
        repository = self.output / "isolated-repository"
        groups = [SDK_GROUP, Path("org/spigotmc/spigot-api")]
        for group in groups:
            base = self.repository / group
            require(base.is_dir(), f"Missing installed artifacts: {base}")
            for pom in base.rglob("*.pom"):
                if pom.parent.name not in (VERSION, "1.21.11-R0.2-SNAPSHOT"):
                    continue
                destination = repository / pom.parent.relative_to(self.repository)
                if destination.exists():
                    continue
                destination.mkdir(parents=True)
                for artifact in pom.parent.iterdir():
                    if artifact.suffix in (".jar", ".pom"):
                        shutil.copy2(artifact, destination / artifact.name)
                # A local installation is authoritative; do not request timestamped remote snapshots.
                artifact_id, version = pom.parent.parent.name, pom.parent.name
                group_id = '.'.join(pom.parent.parent.parent.relative_to(self.repository).parts)
                (destination / "maven-metadata-local.xml").write_text(
                    f'<metadata><groupId>{group_id}</groupId><artifactId>{artifact_id}</artifactId>'
                    f'<version>{version}</version><versioning><snapshot><localCopy>true</localCopy>'
                    '</snapshot><lastUpdated>20261114000000</lastUpdated></versioning></metadata>')
        settings = self.output / "isolated-settings.xml"
        settings.write_text('<settings><mirrors><mirror><id>read-only-warmed-artifacts</id>'
                            f'<mirrorOf>*</mirrorOf><url>{escape(self.repository.as_uri())}</url>'
                            '</mirror></mirrors></settings>')
        self.run(["mvn", "--batch-mode", "--no-transfer-progress", "--settings", str(settings),
                  f"-Dmaven.repo.local={repository}", "-Dtest=OrdinaryUnitTest", "test"],
                 root, "isolated-starter-resolution")
        self.completed.append("isolated local repository: starter, JUnit engine/API and Bukkit test types compile/run")


def run_suite(checks, suite):
    """Execute all consumer checks or one parallel CI slice."""
    if suite == "all":
        root, _ = checks.single_module("paper")
        checks.single_module("spigot")
        checks.reactor(root)
        checks.skip_controls()
        checks.isolated_resolution()
    elif suite == "paper-single":
        checks.single_module("paper")
    elif suite == "spigot-reactor":
        spigot_root, _ = checks.single_module("spigot")
        checks.reactor(spigot_root)
        checks.skip_controls()
        checks.isolated_resolution()
    else:
        raise ValueError(f"Unknown consumer check suite: {suite}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, help="New external directory for sources and logs")
    parser.add_argument("--cache-dir", type=Path,
                        help="Optional external root for LightKeeper server/JAR/plugin caches")
    parser.add_argument("--suite", choices=("all", "paper-single", "spigot-reactor"), default="all",
                        help="Subset of consumer checks to execute (default: all)")
    args = parser.parse_args()
    require(bool(os.environ.get("JAVA_HOME")), "Set JAVA_HOME to JDK 21 before running consumer checks")
    output = args.output.resolve() if args.output else Path(tempfile.mkdtemp(prefix="lk-consumers-"))
    if args.output:
        output.mkdir(parents=True, exist_ok=False)
    require(not output.is_relative_to(SOURCE), "Consumer checks must run outside the LK checkout")
    cache_dir = args.cache_dir.resolve() if args.cache_dir else None
    if cache_dir is not None:
        require(not cache_dir.is_relative_to(SOURCE), "Cache directory must reside outside the LK checkout")
    checks = ConsumerChecks(output, cache_dir=cache_dir)
    print(f"Consumer logs and reports: {output}", flush=True)
    run_suite(checks, args.suite)
    (output / "results.json").write_text(json.dumps(checks.completed, indent=2) + "\n")
    for result in checks.completed:
        print("PASS " + result, flush=True)


if __name__ == "__main__":
    main()
