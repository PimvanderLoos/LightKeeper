# LightKeeper

LightKeeper is a Maven and JUnit integration testing SDK for Minecraft plugins. A test controls a real
Paper or Spigot server through an embedded agent and typed requests over a Unix domain socket.

## Before changing code

- Identify the owner of the behavior. Read the relevant `package-info.java` and the closest comparable
  implementation and test. Check callers before introducing a helper or changing a contract.
- Use the references below as an index. Read the section for the current task. Verify assumptions against
  the implementation, especially when two modules contain similarly named classes.
- Check [the root POM](pom.xml) for the module list, compiler release and dependency versions. The server
  JVM can differ from the build JVM. Use the [CI workflow](.github/workflows/build.yml) for exact flags.

## Where to start

| Task | Read first |
| --- | --- |
| Find the owning module | [Module overview](docs/usage-reference.md#what-this-project-contains) |
| Maven artifacts, caches, sessions or process leaks | [Server startup and ownership](docs/development/architecture.md#server-startup-and-ownership) |
| An IDE run differs from Maven | [Launch paths](docs/ide-testing.md#what-runs-at-launch) and [consumer scenarios](docs/consumer-validation.md) |
| Add a handle, RPC action or wire conversion | [Framework and RPC](docs/development/architecture.md#framework-and-rpc) |
| Support a server release | [Minecraft releases](docs/development/architecture.md#minecraft-releases) |
| Write or review Java | [Java conventions](docs/development/java-conventions.md) |
| Write, review or debug a test | [Testing guide](docs/development/testing.md) and the [lightkeeper-testing skill](.agents/skills/lightkeeper-testing/SKILL.md) |
| Change a consumer API or assertion | Relevant feature row and [maintenance steps](docs/assertion-coverage.md#keeping-this-document-current) |

## Boundaries that affect correctness

- Maven selects and packages artifacts. Shared preparation, caching and immutable snapshots belong in
  `lightkeeper-provisioning`. Keep Maven project types out of that module.
- The framework owns the live test process. Provisioning has its own short-lived `MinecraftServerProcess`.
  Unannotated classes stay isolated per class; opt-in `@ReusableServer` shares a launch-scoped server process across
  compatible classes. Method-only `@FreshServer` restarts within the class session for unannotated classes, or starts
  an isolated server without stopping the shared server inside `@ReusableServer` classes.
- Keep the consumer API in `framework` and runtime implementation in `framework.internal`.
  The JUnit starter supplies dependencies. Preserve handle visibility and player scope cleanup.
- Keep wire types in `lightkeeper-protocol`, runtime metadata and shared constants in `lightkeeper-runtime-core`,
  and Bukkit actions in `lightkeeper-agent-spigot`. Preserve structured RPC errors.
- Use `ServerCompatibility` for supported releases and server JVM requirements. Share NMS behavior across
  Paper and Spigot and isolate release-specific bindings.

## Validation

Follow [validation and review](CONTRIBUTING.md#validation-and-review) at every stage. Run the relevant checks
before committing and opening a PR. Broaden for scope or failures. Use documentation checks alone for
instruction-only work unless the change warrants more.

- [Focused commands](docs/development/testing.md#focused-commands) use `-Dtest` for unit tests and `-Dit.test`
  for Failsafe. With `-am`, add `-Dsurefire.failIfNoSpecifiedTests=false` for modules without matches.
  Confirm the selected tests actually ran.
- Check both Paper and Spigot results for live tests. The SDK integration module sets explicit manifests,
  so it cannot establish that automatic consumer JUnit preparation works.
- When the JDK, Maven properties or plugin resolution affect reproduction, record exact versions, required
  environment names and flags. Confirm the result in a clean focused run. Never paste credentials or manifests.
- For changes to these instructions, guides or the skill, check the references and package summaries with
  `python3 -m unittest discover -s .github/scripts -p 'test_development_docs.py' -v`.

## Documentation and Git

- Follow [the documentation policy](CONTRIBUTING.md) and [PR template](.github/pull_request_template.md).
  Public API changes require an assertion coverage decision even when ordinary AssertJ suffices.
- User-facing changes require relevant Javadocs and a linked website PR targeting `gh_pages`. Name affected
  pages and coordinate merges. Explain when documentation is unaffected. Keep website assets exclusively
  on `gh_pages`. The publisher owns its generated `javadoc/` subtree.
- When ownership, shared helpers, lifecycle rules or verification change, update affected references in
  the same change. Link authoritative sources and representative tests. Keep version lists in their owners.
- Create new repository files empty and stage them before writing so content appears in `git diff`.
  Stage completed files again before committing. Keep `.codex/` and personal instructions out of Git.
  Change this tracked guide only when the task calls for it.
