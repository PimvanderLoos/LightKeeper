# LightKeeper

**Test your Minecraft plugin on a real Paper server, directly from JUnit.**

LightKeeper builds your actual plugin JAR, starts Minecraft with it installed, and lets tests control players,
commands, worlds and menus. It stops the server when the tests finish. Use it for behavior that needs the real
server, alongside your ordinary unit tests.

[Run the example project](#run-the-example-project) · [Add LightKeeper to your plugin](#quick-start) ·
[Website](https://lightkeeper.pim16aap2.nl/) · [API reference](https://lightkeeper.pim16aap2.nl/javadoc/)

## Run the example project

Use Java 21+, Maven 3.9+ and an internet connection. We recommend Linux or macOS. Native Windows is untested.
The example builds its own plugin and runs two tests on Paper 1.21.11. You can run it without building LightKeeper.

```sh
git clone https://github.com/PimvanderLoos/LightKeeper.git
cd LightKeeper
mvn -f examples/single-module/pom.xml -Dit.test=GettingStartedIT verify
```

Look for `Tests run: 2, Failures: 0, Errors: 0` for `GettingStartedIT` and `BUILD SUCCESS`.
The first run downloads server files. Later runs reuse the cache.

## Quick start

These steps put tests in the same Maven module as your plugin. Keep your existing API dependencies and packaging.
Your JAR must include `plugin.yml` or `paper-plugin.yml`. For a separate test module, follow the
[multi-module example](examples/reactor/README.md) or use the [setup configurator](https://lightkeeper.pim16aap2.nl/setup.html).

### 1. Add LightKeeper to your project

Merge these sections into your plugin's `pom.xml` under `<project>`. If a section already exists, add only its
contents. The starter provides JUnit, the LightKeeper test API and assertions.

```xml
<properties>
    <lightkeeper.version>1.2.0-SNAPSHOT</lightkeeper.version>
</properties>
<repositories>
    <repository>
        <id>eldonexus-snapshots</id>
        <url>https://eldonexus.de/repository/maven-snapshots/</url>
    </repository>
</repositories>
<pluginRepositories>
    <pluginRepository>
        <id>eldonexus-snapshots</id>
        <url>https://eldonexus.de/repository/maven-snapshots/</url>
    </pluginRepository>
</pluginRepositories>
<dependencies>
    <dependency>
        <groupId>nl.pim16aap2.lightkeeper</groupId>
        <artifactId>lightkeeper-junit-starter</artifactId>
        <version>${lightkeeper.version}</version>
        <scope>test</scope>
    </dependency>
</dependencies>
```

### 2. Add the LightKeeper Maven plugin

**Upgrading?** Remove the retired `lock-build` goal from your POMs. Delete any execution or parent plugin
entry that only ran that goal. Keep `prepare-server` in the test module and update the starter and plugin together.

Add this plugin inside `<build><plugins>` in the same POM. It prepares a Paper server with your packaged plugin.

```xml
<plugin>
    <groupId>nl.pim16aap2.lightkeeper</groupId>
    <artifactId>lightkeeper-maven-plugin</artifactId>
    <version>${lightkeeper.version}</version>
    <configuration>
        <!-- Optional settings from step 3 go here -->
    </configuration>
    <executions>
        <execution>
            <goals>
                <goal>prepare-server</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

**Tests in a separate module?** Run `prepare-server` and Failsafe in the test module. Add a test dependency
on the module that packages your plugin and select that dependency with `<pluginUnderTest>`. See the
[multi-module example](examples/reactor/README.md).

### 3. Configure LightKeeper (optional)

If Paper 1.21.11 and your plugin are enough, skip to step 4. Otherwise, add settings inside the
`<configuration>` block from step 2. For example, to run Minecraft 26.3, use Java 25 and add this line.

```xml
<serverVersion>26.3</serverVersion>
```

LightKeeper does not download dependencies listed in `plugin.yml`. Put extra JARs in
`src/test/lightkeeper/plugins/` and server files in `src/test/lightkeeper/config/`, or
[download a plugin such as Vault by URL and SHA-256](docs/usage-reference.md#example-testing-with-vault-on-paper).
LightKeeper installs entries in `<plugins>` alongside your own plugin.

### 4. Configure Maven Failsafe

Add Failsafe alongside the LightKeeper plugin under `<build><plugins>`. It runs your integration tests after
Maven packages your plugin and LightKeeper prepares the server.

```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-failsafe-plugin</artifactId>
    <version>3.6.1</version>
    <configuration>
        <failIfNoTests>true</failIfNoTests>
    </configuration>
    <executions>
        <execution>
            <goals>
                <goal>integration-test</goal>
                <goal>verify</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

### 5. Write and run your first test

Save this class as `src/test/java/example/GettingStartedIT.java`. Replace `ConsumerPlugin` with the
`name` from your `plugin.yml` or `paper-plugin.yml`. The first test checks that the server enabled your plugin.
The second checks that a simulated player can place a block.

<!-- lightkeeper:first-test -->
```java
package example;

import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.LightkeeperExtension;
import nl.pim16aap2.lightkeeper.framework.PlayerHandle;
import nl.pim16aap2.lightkeeper.framework.WorldHandle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static nl.pim16aap2.lightkeeper.framework.assertions.LightkeeperAssertions.assertThat;

/** Check the plugin and a player interaction on a real server. */
@ExtendWith(LightkeeperExtension.class)
class GettingStartedIT
{
    @Test
    void plugin_shouldBeEnabled(ILightkeeperFramework framework)
    {
        assertThat(framework).server()
            .plugin("ConsumerPlugin")
            .isEnabled();
    }

    @Test
    void placeBlock_shouldUpdateWorld(ILightkeeperFramework framework)
    {
        // setup
        final WorldHandle world = framework.worlds().main();
        final PlayerHandle player = framework.bots().builder()
            .withName("lk_tester")
            .atSpawn(world)
            .build();

        // execute
        player.placeBlock("minecraft:stone", 1, 100, 0).andWaitTicks(1);

        // verify
        assertThat(world).hasBlockAt(1, 100, 0).ofType("minecraft:stone");
    }
}
```
<!-- /lightkeeper:first-test -->

Run the tests from your plugin module.

```sh
mvn verify
```

Look for two passing tests in `GettingStartedIT` and `BUILD SUCCESS`. You can now save changes and
[run a test directly from your IDE](docs/ide-testing.md). If setup fails, open the report linked in the build
output or run `mvn lightkeeper:doctor` in the test module to check your configuration without starting Minecraft.

## Guides and reference

- [Getting Started](https://lightkeeper.pim16aap2.nl/getting-started.html) and [configuration options](docs/usage-reference.md#world-and-plugin-provisioning).
- [GitHub Actions workflow, caching and failure reports](https://lightkeeper.pim16aap2.nl/github-actions.html).
- [Separate test modules, Shade and Assembly](examples/reactor/README.md).
- [IDE runs, common setup failures and build settings](docs/ide-testing.md).
- [Assertions, fixtures, configuration and module architecture](docs/usage-reference.md).
- [Test evidence and platform limits](docs/consumer-validation.md).

## Project background

LightKeeper was developed largely with Codex CLI, with human planning and review. Its automated consumer tests
exercise actual Paper/Spigot runtimes and real Maven packaging; the evidence and remaining platform limits are
listed above. Contributor build instructions are in the [usage reference](docs/usage-reference.md#running-locally).
