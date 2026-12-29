package nl.pim16aap2.lightkeeper.maven.test;

import nl.pim16aap2.lightkeeper.framework.FreshServer;
import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.LightkeeperExtension;
import nl.pim16aap2.lightkeeper.protocol.CommandSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;

import static nl.pim16aap2.lightkeeper.framework.assertions.LightkeeperAssertions.eventually;
import static org.assertj.core.api.Assertions.*;

/** Exercises teardown while the Minecraft server keeps ticking after disabling the runtime agent. */
@ExtendWith(LightkeeperExtension.class)
class LightkeeperAgentDisableIT
{
    @Test
    @FreshServer
    void disableAgent_shouldCloseFullLoginConnectionEvenWhenKicksAreVetoed(ILightkeeperFramework framework)
    {
        // setup
        final String name = "lkdisable";
        framework.bots().builder().withName(name).atSpawn(framework.worlds().main()).fullLogin().build();

        // execute
        final var result = framework.server().executeCommand(CommandSource.CONSOLE, "lktestdisableagent " + name);

        // verify
        assertThat(result.success()).isTrue();
        eventually(Duration.ofSeconds(15), () ->
            assertThat(framework.server().output())
                .anyMatch(line -> line.contains("LK_AGENT_DISABLED_BOT_QUIT " + name)));
    }
}
