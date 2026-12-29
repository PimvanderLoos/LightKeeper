# Finding the right implementation

For a module overview see [What this project contains](../usage-reference.md#what-this-project-contains).
Then read the relevant package summary and follow one existing call through the part you need to change.

## Server startup and ownership

First identify how the test launched. [LightkeeperRuntimeResolver][] checks an explicit manifest before
looking for a Maven module plan. This distinction determines which code ran and which files it owns.

| Launch path | What to trace |
| --- | --- |
| Explicit `lightkeeper.runtimeManifestPath` | Uses the supplied server directory directly. Both [SDK integration executions](../../lightkeeper-integration-tests/pom.xml) set this property. |
| Consumer Failsafe with automatic discovery | [NativeMavenPreparation][] checks the producer's identity against the running Maven ancestry before reusing its export. A leftover file alone is insufficient. |
| Direct JUnit or IDE with discovery | The same preparation code invokes Maven for current saved inputs. [RuntimePreparation][] shares success or failure for this launch. See [What runs at launch](../ide-testing.md#what-runs-at-launch). |

For automatic discovery, Maven owns packaging, provisioning captures stopped inputs, and JUnit owns a private
mutable session per class by default (or one launch-scoped session across opt-in `@ReusableServer` classes). A process
restart preserves session files, while method-level `@FreshServer` inside `@ReusableServer` uses its own isolated
session. See [LightkeeperExtension][] for cleanup and diagnostics, including how explicit manifests differ.

Concurrency is governed in a strict lock order: **shared-resource lock** ([ServerDirectoryGuard][] for explicit
manifests or [ReusableServerSession][] for `@ReusableServer` classes) → **concurrency permit**
([ServerConcurrencyLimiter][], controlled by `lightkeeper.maxConcurrentServers`, default `2`) → **server start**.
Acquiring the shared-resource lock first ensures waiting shared-server classes never hold concurrency slots needed by
isolated parallel classes. For isolated sessions, permits are acquired before materializing [ServerSession][] so queued
classes do not copy server trees or reserve ports early; each session holds a [ServerPortReservation][] from
[TargetServerPropertiesConfigurer][] until `ServerSession.close()`.

**Two classes are named MinecraftServerProcess.** For a hang preparing a base server, use
[the provisioning process][provisioning-MinecraftServerProcess]. For a test server that leaks after JUnit exits,
start with [the framework process][framework-junit-MinecraftServerProcess] and [OrphanReaper][].
The framework reaper protects the live test server.

### Preparation and caching

| Task | Start here |
| --- | --- |
| Select the plugin JAR | [PluginUnderTestResolver][] resolves the actual Maven artifact. Preserve attached artifacts and reactor ownership. Avoid inferring filenames or packaging IDE output. |
| Diagnose an unexpected prepare or skip | [PrepareServerSkipPolicy][] evaluates skip settings. Use [DoctorInspection][] for read-only setup diagnosis. |
| Record the Maven module for JUnit | [ModuleTestPlanExporter][] selects active preparations, records the build context and associates the test output with the module. |
| Protect shared server caches | [ServerCacheLease][] coordinates cache work across processes. Builds writing to the same module outputs must run separately. |
| Build a deterministic cache identity | [CacheKeyUtil][] and [HashUtil][] live in provisioning. Distinguish shared prepared inputs from session-specific values. |
| Capture, copy or dispose of a server | [ServerSnapshots][] captures and checks immutable input. [ServerSession][] owns the private copy, [ServerPortReservation][], socket and token. Preserve unrelated directories on cleanup. |
| Cap parallel servers or serialize explicit manifests | [ServerConcurrencyLimiter][] enforces `lightkeeper.maxConcurrentServers`; [ServerDirectoryGuard][] serializes concurrent explicit-manifest classes sharing a directory. See [ServerConcurrencyLimiterTest][] and [consumer scenarios](../consumer-validation.md). |

## Framework and RPC

Keep consumer handles, builders and assertions in `framework` and runtime implementation in `framework.internal`.
Use [FrameworkHandleFactory][] to wire handles without widening constructors. Keep method-scoped players under
[PlayerScopeRegistry][]. Check [FrameworkApiVisibilityTest][] when changing visibility.

### Add a player action

Trace `tabComplete` as a small example. For a local convenience method, first check whether an existing
observation already supplies the data.

1. Define the wire contract following [TabCompletePlayer][]. Follow the registration checklist on [IAgentCommand][]
   for Jackson and both sealed hierarchies. Check [RuntimeProtocol][] for handshake compatibility.
2. Add the exhaustive case in [AgentRequestDispatcher][] and implement the domain operation alongside
   [AgentPlayerActions][]. Use [AgentMainThreadExecutor][] for Bukkit work requiring the server thread.
3. Follow [PlayerHandle][] through [IFrameworkGatewayView][], [DefaultLightkeeperFramework][] and [UdsAgentClient][].
   Preserve open-state checks, validation at each boundary and the typed response. Tab completion, for example,
   preserves trailing spaces even though the public call rejects blank input.
4. Exercise serialization, invalid inputs, dispatch, handler and client behavior, then the real operation on both
   backends. See [testing](testing.md) and [LightkeeperTabCompleteIT][]. For consumer changes follow the
   [documentation policy](../../CONTRIBUTING.md) and record the assertion decision.

### Reuse existing conversions

| Need | Existing behavior |
| --- | --- |
| Wire validation and JSON | Use [ProtocolPreconditions][] in command record constructors to validate input during deserialization. [AgentProtocolMapper][] configures both endpoints. |
| Protocol failures | [AgentResponses][] writes request identity and structured success or error fields. Translate failures once at the framework boundary. |
| Bukkit lookup | [AgentRequestParsers][] resolves material identifiers and block faces. [AgentMaterials][] classifies air without initializing the Bukkit registry in unit tests. |
| Menu or inventory slots | [AgentItemSnapshots][] maps a non-air stack to the shared wire representation. See [assertion helpers](testing.md#assertions-and-retries) for consumer matching. |
| Event fields | [ProtocolValueEncoder][] converts observed values to the protocol's typed value hierarchy. Check its limits before exposing more data. |

## Minecraft releases

1. Check [ServerCompatibility][] for supported releases, defaults and minimum server JVMs. [ServerVersionSelector][]
   handles backend selection and optional Paper build pins. A new build of an existing release may need no NMS code.
2. Keep Paper and Spigot support together. Reuse [ReflectiveBotPlayerNmsAdapter][] in `lightkeeper-nms-common`.
   Isolate release-specific bindings such as [TeleportAcknowledgementV26_3][] in a release module.
3. Wire new bindings into the release switch in [SpigotLightkeeperAgentPlugin][]. Check
   [NMS modules](../../lightkeeper-nms-parent/pom.xml) and [agent packaging](../../lightkeeper-agent-spigot/pom.xml).
4. Exercise compatibility checks, affected bindings and live synthetic players on both backends. Use the
   [CI job](../../.github/workflows/build.yml) for the actual server Java executable, selectors and profiles.

[LightkeeperRuntimeResolver]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/LightkeeperRuntimeResolver.java
[NativeMavenPreparation]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/NativeMavenPreparation.java
[RuntimePreparation]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/RuntimePreparation.java
[LightkeeperExtension]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/LightkeeperExtension.java
[provisioning-MinecraftServerProcess]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/serverprocess/MinecraftServerProcess.java
[framework-junit-MinecraftServerProcess]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/MinecraftServerProcess.java
[OrphanReaper]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/OrphanReaper.java
[PluginUnderTestResolver]: ../../lightkeeper-maven-plugin/src/main/java/nl/pim16aap2/lightkeeper/maven/mojo/prepareserver/PluginUnderTestResolver.java
[PrepareServerSkipPolicy]: ../../lightkeeper-maven-plugin/src/main/java/nl/pim16aap2/lightkeeper/maven/mojo/prepareserver/PrepareServerSkipPolicy.java
[DoctorInspection]: ../../lightkeeper-maven-plugin/src/main/java/nl/pim16aap2/lightkeeper/maven/mojo/prepareserver/DoctorInspection.java
[ModuleTestPlanExporter]: ../../lightkeeper-maven-plugin/src/main/java/nl/pim16aap2/lightkeeper/maven/mojo/prepareserver/ModuleTestPlanExporter.java
[ServerCacheLease]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/serverprovider/ServerCacheLease.java
[CacheKeyUtil]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/util/CacheKeyUtil.java
[HashUtil]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/util/HashUtil.java
[ServerSnapshots]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/session/ServerSnapshots.java
[ServerSession]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/session/ServerSession.java
[ServerPortReservation]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/serverprovider/ServerPortReservation.java
[TargetServerPropertiesConfigurer]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/serverprovider/TargetServerPropertiesConfigurer.java
[ServerConcurrencyLimiter]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/ServerConcurrencyLimiter.java
[ServerDirectoryGuard]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/ServerDirectoryGuard.java
[ReusableServerSession]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/ReusableServerSession.java
[ServerConcurrencyLimiterTest]: ../../lightkeeper-framework-junit/src/test/java/nl/pim16aap2/lightkeeper/framework/internal/ServerConcurrencyLimiterTest.java
[FrameworkHandleFactory]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/FrameworkHandleFactory.java
[PlayerScopeRegistry]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/PlayerScopeRegistry.java
[FrameworkApiVisibilityTest]: ../../lightkeeper-framework-junit/src/test/java/nl/pim16aap2/lightkeeper/framework/FrameworkApiVisibilityTest.java
[TabCompletePlayer]: ../../lightkeeper-protocol/src/main/java/nl/pim16aap2/lightkeeper/protocol/TabCompletePlayer.java
[IAgentCommand]: ../../lightkeeper-protocol/src/main/java/nl/pim16aap2/lightkeeper/protocol/IAgentCommand.java
[RuntimeProtocol]: ../../lightkeeper-runtime-core/src/main/java/nl/pim16aap2/lightkeeper/runtime/RuntimeProtocol.java
[AgentRequestDispatcher]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/AgentRequestDispatcher.java
[AgentPlayerActions]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/AgentPlayerActions.java
[AgentMainThreadExecutor]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/AgentMainThreadExecutor.java
[PlayerHandle]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/PlayerHandle.java
[IFrameworkGatewayView]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/IFrameworkGatewayView.java
[DefaultLightkeeperFramework]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/DefaultLightkeeperFramework.java
[UdsAgentClient]: ../../lightkeeper-framework-junit/src/main/java/nl/pim16aap2/lightkeeper/framework/internal/UdsAgentClient.java
[LightkeeperTabCompleteIT]: ../../lightkeeper-integration-tests/src/test/java/nl/pim16aap2/lightkeeper/maven/test/LightkeeperTabCompleteIT.java
[ProtocolPreconditions]: ../../lightkeeper-protocol/src/main/java/nl/pim16aap2/lightkeeper/protocol/ProtocolPreconditions.java
[AgentProtocolMapper]: ../../lightkeeper-protocol/src/main/java/nl/pim16aap2/lightkeeper/protocol/AgentProtocolMapper.java
[AgentResponses]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/AgentResponses.java
[AgentRequestParsers]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/AgentRequestParsers.java
[AgentMaterials]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/AgentMaterials.java
[AgentItemSnapshots]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/AgentItemSnapshots.java
[ProtocolValueEncoder]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/ProtocolValueEncoder.java
[ServerCompatibility]: ../../lightkeeper-nms-parent/lightkeeper-nms-api/src/main/java/nl/pim16aap2/lightkeeper/nms/api/ServerCompatibility.java
[ServerVersionSelector]: ../../lightkeeper-provisioning/src/main/java/nl/pim16aap2/lightkeeper/provisioning/ServerVersionSelector.java
[ReflectiveBotPlayerNmsAdapter]: ../../lightkeeper-nms-parent/lightkeeper-nms-common/src/main/java/nl/pim16aap2/lightkeeper/nms/common/ReflectiveBotPlayerNmsAdapter.java
[TeleportAcknowledgementV26_3]: ../../lightkeeper-nms-parent/lightkeeper-nms-v26_3/src/main/java/nl/pim16aap2/lightkeeper/nms/v263/TeleportAcknowledgementV26_3.java
[SpigotLightkeeperAgentPlugin]: ../../lightkeeper-agent-spigot/src/main/java/nl/pim16aap2/lightkeeper/agent/spigot/SpigotLightkeeperAgentPlugin.java
