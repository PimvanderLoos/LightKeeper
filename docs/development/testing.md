# Testing LightKeeper

## Choose what must run

| Behavior under test | Start with | What that proves |
| --- | --- | --- |
| Input validation and wire compatibility | [AgentCommandValidationTest][], [AgentCommandSerializationTest][] | A typed record validates correctly and round-trips with the shared mapper. |
| Handler, dispatch or client failure | [AgentRequestDispatcherTest][], [UdsAgentClientTest][] | A domain action is routed correctly or a structured error reaches the caller. |
| Framework logic or custom assertions | [PlayerHandleTest][], [ItemContainerAssertionsTest][] | Delegation, live versus frozen observations, failure messages and matching semantics. |
| A real Bukkit effect or server interaction | [LightkeeperBotIT][], [LightkeeperItemAssertionsIT][] | The agent and client work together on Paper and Spigot. Use `lightkeeper-spigot-test-plugin` for fixture commands and GUI behavior. |
| Maven packaging, IDE launch or class isolation | [NativeMavenPreparationTest][], [LightkeeperParallelExecutionIT][] and [consumer scenarios](../consumer-validation.md) | Unit tests check lifecycle/concurrency guards; the parallel IT and external consumer checks prove concurrent isolated classes on Paper and Spigot. |

For a new RPC, cover the affected layers together as described in [the player action example](architecture.md#add-a-player-action).
For a local bug, first reproduce it at the narrowest boundary that exhibits it. Cover both expected and invalid
inputs for new functionality. Aim for at least 80% unit coverage where practical.

## Fixtures and isolation

- **Prepared server on disk** — use [PreparedServerFixture][] in provisioning session tests with `@TempDir`.
  `create(root)` builds a stopped server and returns its manifest. `snapshot(root)` captures that input.
  See [ServerSnapshotsTest][] and [ServerSessionTest][]. For pure value validation, construct just the value.
- **Full-login players** — use [FullLoginItSupport][] in full-login integration tests for `offlineUuid`,
  `playerPosition`, `assertPositionCloseTo` and `eventsWithPlayerRef`. See [LightkeeperFullLoginSessionIT][].
  Ordinary synthetic spawn skips the full login handshake. Choose it when login behavior is irrelevant.
- **Server reuse** — unannotated classes remain isolated per class and share one process across ordinary methods.
  See [LightkeeperSharedLifecycleIT][]. Annotate compatible sequential test classes with [ReusableServer][] to reuse
  one launch-scoped running server process across classes; see [LightkeeperReusableServerIT][]. Method-only
  [FreshServer][] starts a new process for the annotated method (retaining the class session world in unannotated
  classes, or using an isolated fresh process and session without disturbing the shared server inside
  `@ReusableServer` classes). For clean inputs between classes, exercise discovered sessions as in consumer scenario A15.
- **Test boundaries** — separate independent outcomes. Combine scenarios when they form one behavior or when
  you measured more than about one second of extra overhead per test. Avoid cross-method state dependencies.

## Assertions and retries

1. Check the relevant row of [assertion coverage](../assertion-coverage.md) and the existing
   [LightkeeperAssertions][] overloads. Use ordinary AssertJ for straightforward values.
2. Use [MaterialKeys][] for `normalize` and [MenuItemSnapshot][] for `matchesMaterial` and `matches`.
   `matchesMaterial(null)` returns false. For block matching reuse [BlockStateSnapshot][]'s `matches`.
   Extend [AbstractItemContainerAssert][] when inventory and menu semantics coincide.
3. For an asynchronous effect, perform the action once. Use `LightkeeperAssertions.eventually` around a
   fresh read and assertion. A snapshot taken outside the retry stays frozen. See [EventuallyTest][] for how
   assertion failures, exceptions and nested retries behave.

## JUnit and Mockito

- Write JUnit 6 tests in the module's `src/test/java`. Use `*Test` for Surefire and `*IT` for Failsafe.
  Name methods `methodToTest_whatWeTest`. Include explicit `// setup`, `// execute` and `// verify` sections.
  Follow [Java conventions](java-conventions.md) for imports, nullability and assertion layout.
- With `MockitoExtension`, rely on the default strict stubs. Only override an inherited setting when needed.
  Stub only invoked calls. When using argument matchers, use matchers for every argument of that call.
- Prefer `final PlayerHandle handle = mock();` when the declared type supplies the target type.
  With `var`, supply the class literal. For sealed interfaces use permitted subtypes.
- Put common `verifyNoMoreInteractions(...)` checks in `@AfterEach`. Keep behavior-specific verification
  in each test. Retain `verifyNoInteractions(...)` only if it adds evidence, such as proving no interaction
  before a later operation.

## Focused commands

Run from the repository root. Replace the module and selectors with the affected tests.
With `-am`, allow unrelated upstream Surefire modules to have no match. Check that the selected tests
actually ran, especially when using this flag.

```sh
mvn -pl lightkeeper-provisioning -am -Dtest=ServerSessionTest -Dsurefire.failIfNoSpecifiedTests=false test
```

The `test` phase skips Checkstyle, PMD and ErrorProne/NullAway (`verify` runs Checkstyle and PMD, while
`-Perrorprone` enables ErrorProne and NullAway; see [static analysis](java-conventions.md#static-analysis)).
Include them when validating Java changes on a focused module:

```sh
mvn -pl lightkeeper-provisioning -am -Perrorprone -Dtest=ServerSessionTest \
  -Dsurefire.failIfNoSpecifiedTests=false test checkstyle:check pmd:check
```

For a live integration test, `-Dit.test` selects Failsafe tests only. Select the affected upstream unit tests
separately with `-Dtest` to avoid running every unit test in the reactor.

```sh
mvn -pl lightkeeper-integration-tests -am -Dtest=TabCompletePlayerTest,PlayerHandleTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=LightkeeperTabCompleteIT verify
```

The [integration POM](../../lightkeeper-integration-tests/pom.xml) runs the selected ITs in two executions.
Check both `paper/` and `spigot/` under `lightkeeper-integration-tests/target/failsafe-reports/`.
For another release, consult [CI](../../.github/workflows/build.yml) for the server JVM, profiles and selectors.

## Diagnosing failures

- **Works in Failsafe, fails in the IDE** — identify the [launch path](architecture.md#server-startup-and-ownership).
  The SDK integration tests supply manifests explicitly. For automatic discovery see [LightkeeperRuntimeResolverTest][],
  [direct JUnit preparation](../ide-testing.md#what-runs-at-launch) and [external consumer checks](../consumer-validation.md)
  A02, A09 and A13. A passing explicit-manifest test leaves automatic preparation untested.
- **Server or test failure** — inspect the [diagnostic bundle](../usage-reference.md#integration-test-logs-and-reports)
  and the failing backend's report. Redact secrets. Avoid posting raw manifests.
- **JDK, property or plugin resolution failure** — record exact Maven and Java versions, the separate server
  executable if relevant, required environment variable names and `-D` inputs. Confirm the fix on a clean,
  focused run before declaring success.

[AgentCommandValidationTest]: ../../lightkeeper-protocol/src/test/java/nl/pim16aap2/lightkeeper/protocol/AgentCommandValidationTest.java
[AgentCommandSerializationTest]: ../../lightkeeper-protocol/src/test/java/nl/pim16aap2/lightkeeper/protocol/AgentCommandSerializationTest.java
[AgentRequestDispatcherTest]: ../../lightkeeper-agent-spigot/src/test/java/nl/pim16aap2/lightkeeper/agent/spigot/AgentRequestDispatcherTest.java
[UdsAgentClientTest]: ../../lightkeeper-framework-junit/src/test/java/nl/pim16aap2/lightkeeper/framework/internal/UdsAgentClientTest.java
[PlayerHandleTest]: ../../lightkeeper-framework-junit/src/test/java/nl/pim16aap2/lightkeeper/framework/PlayerHandleTest.java
[ItemContainerAssertionsTest]: ../../lightkeeper-framework-junit/src/test/java/nl/pim16aap2/lightkeeper/framework/assertions/ItemContainerAssertionsTest.java
[LightkeeperBotIT]: ../../lightkeeper-integration-tests/src/test/java/nl/pim16aap2/lightkeeper/maven/test/LightkeeperBotIT.java
[LightkeeperItemAssertionsIT]: ../../lightkeeper-integration-tests/src/test/java/nl/pim16aap2/lightkeeper/maven/test/LightkeeperItemAssertionsIT.java
[NativeMavenPreparationTest]: ../../lightkeeper-framework-junit/src/test/java/nl/pim16aap2/lightkeeper/framework/internal/NativeMavenPreparationTest.java
[PreparedServerFixture]: ../../lightkeeper-provisioning/src/test/java/nl/pim16aap2/lightkeeper/provisioning/session/PreparedServerFixture.java
[ServerSnapshotsTest]: ../../lightkeeper-provisioning/src/test/java/nl/pim16aap2/lightkeeper/provisioning/session/ServerSnapshotsTest.java
[ServerSessionTest]: ../../lightkeeper-provisioning/src/test/java/nl/pim16aap2/lightkeeper/provisioning/session/ServerSessionTest.java
[FullLoginItSupport]: ../../lightkeeper-integration-tests/src/test/java/nl/pim16aap2/lightkeeper/maven/test/FullLoginItSupport.java
[LightkeeperFullLoginSessionIT]: ../../lightkeeper-integration-tests/src/test/java/nl/pim16aap2/lightkeeper/maven/test/LightkeeperFullLoginSessionIT.java
[LightkeeperSharedLifecycleIT]: ../../lightkeeper-integration-tests/src/test/java/nl/pim16aap2/lightkeeper/maven/test/LightkeeperSharedLifecycleIT.java
[LightkeeperReusableServerIT]: ../../lightkeeper-integration-tests/src/test/java/nl/pim16aap2/lightkeeper/maven/test/LightkeeperReusableServerIT.java
[FreshServer]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/FreshServer.java
[ReusableServer]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/ReusableServer.java
[LightkeeperAssertions]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/assertions/LightkeeperAssertions.java
[MaterialKeys]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/MaterialKeys.java
[MenuItemSnapshot]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/MenuItemSnapshot.java
[BlockStateSnapshot]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/BlockStateSnapshot.java
[AbstractItemContainerAssert]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/assertions/AbstractItemContainerAssert.java
[EventuallyTest]: ../../lightkeeper-framework-junit/src/test/java/nl/pim16aap2/lightkeeper/framework/assertions/EventuallyTest.java
[LightkeeperRuntimeResolverTest]: ../../lightkeeper-framework-junit/src/test/java/nl/pim16aap2/lightkeeper/framework/LightkeeperRuntimeResolverTest.java
[LightkeeperParallelExecutionIT]: ../../lightkeeper-integration-tests/src/test/java/nl/pim16aap2/lightkeeper/maven/test/LightkeeperParallelExecutionIT.java
