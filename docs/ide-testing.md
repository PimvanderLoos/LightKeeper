# Direct JUnit and IDE tests

After one normal `mvn verify`, run an ordinary JUnit class or method after saving production edits. LightKeeper
packages the current production sources and resources automatically through the project's real Maven lifecycle.
No LightKeeper IDE plugin, IDE before-launch task, manifest VM option or `lightkeeper.ide` flag is required.

## Initial setup

Use Java 21, Maven 3.9+, and Linux/macOS for the supported Unix-domain-socket transport. Add the starter test dependency
and bind `prepare-server`, plus Failsafe with `failIfNoTests=true`, as in the
[main README](../README.md#quick-start). No execution ID or explicit phase is needed in a single-module plugin.

1. Run `mvn verify` in the plugin project. For a reactor, use the root command below.
2. Save changes to production Java sources, filtered resources or other Maven packaging inputs.
3. Start a JUnit class/method in the IDE, or use a standard JUnit launcher with the compiled tests and dependencies.

```sh
mvn -pl :my-plugin-e2e -am verify
```

In a reactor, bind `prepare-server` and Failsafe in the test module. Declare a test-scoped dependency on the
module that packages the plugin and select it with `pluginUnderTest.artifactId`. The parent can share the
version and repositories. Only the test module needs the LightKeeper plugin.

Maven's lifecycle, dependency graph and actual artifact registration remain authoritative. LightKeeper does not zip
IDE class directories, infer JAR names or install your producer. Shade/Assembly replacements and attached artifacts
are selected from the current Maven invocation. A stale installed copy does not replace a selected reactor artifact.

## What runs at launch

A Failsafe test recognizes the immutable export from its actual ancestor Maven JVM by PID and start time. It uses that
invocation's current snapshot without starting another producer build. A leftover metadata file from an earlier build
does not enable this shortcut. Surefire and Failsafe set `surefire.test.class.path`. Without a current
export, LightKeeper rejects those Maven test launches to prevent a nested build.

A direct JUnit launch invokes Maven from the retained reactor POM, selects the test module with `-pl` and its upstreams
with `-am`, and runs through `pre-integration-test`. Unit/IT execution is suppressed in that preparation child. Maven
re-evaluates the current POM, performs compilation/filtering/packaging and prepares the selected runtime.
JUnit accepts only its own unique export after a successful build. Failed builds never fall back to an old runtime.

Preparation runs once per selected module/variant within a JUnit launch. Multiple test classes share immutable inputs
and by default copy them into separate mutable class sessions; classes annotated with `@ReusableServer` share one
launch-scoped running server session per compatible runtime.

**Run one build at a time per checkout.** Another IDE launch can start a second Maven build that writes to the
same outputs. Wait for packaging and preparation to finish, or use separate worktrees. A previously started
direct JUnit session keeps its private copy of the packaged plugin. Shared server caches remain protected
during rebuild, pruning and copying.

Maven manages incremental compilation and resource copying. After deleting or renaming a class or resource,
run `mvn clean verify` once to clear stale files before launching from the IDE.

## Build context and variants

The module plan retains explicitly requested active/inactive profiles, the Maven executable and Java home, existing
settings/toolchains **paths**, and a documented allowlist of non-secret user properties. Credentials remain in Maven
settings or the environment. Maven reads the current POM, wrapper and `.mvn` configuration on each native build.

Retained properties include `revision`, `changelist`, `sha1`, `maven.repo.local`, compiler release/source/target/encoding
and the supported persistent `lightkeeper.*` preparation inputs. The exact allowlist is
[`MavenBuildContext.RETAINED_PROPERTIES`](../lightkeeper-runtime-core/src/main/java/nl/pim16aap2/lightkeeper/runtime/MavenBuildContext.java).
Arbitrary CLI properties/options, test selectors, transient skip controls and repository authentication are not replayed.
Keep durable custom build inputs in the POM, `.mvn` configuration or an explicitly selected profile. Rerun normal
`mvn verify` to change retained invocation context or regenerate metadata after moving a checkout.

A module with one active preparation needs no execution ID. If several preparations are active, select the intended
variant explicitly with `-Dlightkeeper.executionId=<execution-id>`; ambiguity never selects a sibling arbitrarily.
For independent Paper/Spigot profiles, run initial setup with the desired profile. A later POM change is evaluated by
the preparation child, including a renamed single default execution.

`lightkeeper.buildTimeoutSeconds` limits the Maven process started by JUnit to 300 seconds by default.
Cancellation terminates the owned Maven child tree and waits up to five seconds for exit, then restores
the caller's interrupt status. Repeated interrupts do not abandon that cleanup wait. A watchdog also guards the
child if the test JVM dies.

## Session lifecycle and explicit overrides

By default, each test class is isolated with its own server process and session. Ordinary methods share one server
process within their class. Method-level `@FreshServer` creates a new process against the same class session, retaining
worlds and plugin data. `framework.server().restart()` retains that data too. Independent unannotated classes and
separate launches start from unchanged prepared inputs, with independent copied JARs, sockets, tokens and runtime ports.

Annotate compatible test classes with `@ReusableServer` to opt into sharing one launch-scoped running server process
(and its private session) across `@ReusableServer` classes using the same prepared runtime or explicit manifest within
a JUnit launch. Method-scoped and class-scoped synthetic players as well as captured server errors are cleaned up
between methods and classes, and the shared server stops when the JUnit launch finishes. Because `@ReusableServer`
classes share live world and server state, reserve it for sequential, well-behaved test classes and keep parallel or
destructive lifecycle tests unannotated. A `@FreshServer` method inside a `@ReusableServer` class starts its own
isolated fresh server process and session without stopping or polluting the shared reusable server.

The Maven process launched by direct JUnit exits before Minecraft starts. Use the standard Maven CLI or
wrapper. Persistent daemons and embedded multi-invocation JVMs are unsupported.

Successful `.lightkeeper/sessions/` directories (for both class sessions and launch-scoped reusable sessions) are
removed after the process stops. Failed sessions remain for diagnosis; framework diagnostics are written under
`target/lightkeeper-reports/`. Native launch snapshots and metadata are removed when the JUnit launch closes. Normal
Maven snapshots survive the invocation's Failsafe forks and are removed at Maven exit. A hard-killed build can leave
diagnostic/generated files behind, but those files never authorize
reuse by a later native launch.

`-Dlightkeeper.runtimeManifestPath=/absolute/path/runtime-manifest.json` and `Lightkeeper.start(Path)` remain
authoritative. They bypass discovery and producer builds, retain direct control over the existing server directory for
unannotated classes and direct `Lightkeeper.start(...)` calls, and support deliberate state reuse. Concurrent
unannotated test classes targeting the same explicit server directory serialize safely rather than colliding on
`session.lock` or sockets. `@ReusableServer` classes (and `@FreshServer` methods inside them) running with an explicit
manifest materialize a launch-scoped snapshot and private session outside that server directory so they do not lock or
collide with unannotated classes. Invalid explicit paths fail immediately. Maven's effective custom test-output path is
supported through an ownership anchor; unrelated custom IDE output paths require an explicit manifest.

## Parallel test class execution

Discovered JUnit test classes isolate their server files, TCP/UDP ports (`server-port` and `query.port`), UDS socket
and auth token per class via `ServerSession`, so independent test classes can run in parallel. Keep methods within a
class sequential (`same_thread`) because methods share one server process and world, and `@FreshServer` / per-method
error clearing expect sequential methods within a class.

Create `src/test/resources/junit-platform.properties`:

```properties
junit.jupiter.execution.parallel.enabled = true
junit.jupiter.execution.parallel.mode.default = same_thread
junit.jupiter.execution.parallel.mode.classes.default = concurrent
```

Annotate any test class that mutates JVM-global state (such as `System.setProperty`) with
`@Execution(ExecutionMode.SAME_THREAD)`.

LightKeeper caps concurrently running Minecraft servers per JVM via `-Dlightkeeper.maxConcurrentServers=<n>` (positive
integer, default `2`) so multi-core workstations do not launch unbounded 2 GB Minecraft JVMs simultaneously. Invalid
values fail loudly in `beforeAll` before any build or provisioning starts. Queued test classes wait fairly before
materializing their session copy and port reservation.

Concurrent `@ReusableServer` classes serialize automatically on their shared launch-scoped server (without holding
extra concurrency permits while waiting) while unannotated isolated classes run concurrently in the remaining slots.
Because a launch-scoped `@ReusableServer` keeps one concurrency slot pinned until the launch ends, set
`lightkeeper.maxConcurrentServers` to at least `2` (the default) when mixing `@ReusableServer` with isolated classes
or `@FreshServer` methods.

Parallel class execution for unannotated classes requires automatic discovery (`prepare-server`).
Explicit manifests (`-Dlightkeeper.runtimeManifestPath`) share one mutable directory for unannotated classes and
therefore serialize automatically instead of running concurrently.

## Troubleshooting and migration

| Symptom | Action |
| --- | --- |
| Missing module ownership anchor | Bind `prepare-server`, then run normal `mvn verify` once. |
| Preparation build failed | Open the reported `.lightkeeper/launches/<id>/maven.log`, fix the producer build and rerun JUnit. |
| Several active preparations | Select `lightkeeper.executionId` or activate one server profile. |
| Direct `mvn -Dtest=... test` runs before packaging | Use standard Failsafe: `mvn "-Dit.test=MyPluginIT#method" verify`, or direct JUnit. |
| Moved checkout or changed retained CLI context | Run normal `mvn verify` from the intended reactor entry point. |

Remove required `lightkeeper.ide` preparation commands and basic Failsafe manifest-property wiring when migrating to
the automatic route. Keep explicit manifests only where their direct-directory/state-reuse contract is intentional.
Ordinary unit tests without the extension or `Lightkeeper.start(Class<?>)` do no LightKeeper work.

The native-launcher path has been exercised with Temurin 21.0.10, Maven 3.9.9, Linux, Paper 1.21.11 and Spigot 1.21.11,
including changed production code, a Shade/Assembly reactor, stale installed artifacts and multiple JUnit classes.
The IntelliJ gutter UI itself was not automated. Debug test/framework code in the IDE; Bukkit/Paper production code
runs in the separate Minecraft JVM and needs server JVM debug arguments.
