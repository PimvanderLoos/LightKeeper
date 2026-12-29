package example;

import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.LightkeeperExtension;
import nl.pim16aap2.lightkeeper.framework.ReusableServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

/** First opt-in {@link ReusableServer} class sharing one launch-scoped server process with compatible classes. */
@ReusableServer
@ExtendWith(LightkeeperExtension.class)
class ReusableSessionFirstIT
{
    static final AtomicReference<ILightkeeperFramework> SHARED_FRAMEWORK = new AtomicReference<>();

    @Test
    void reusableServer_shouldShareRunningServerAcrossAnnotatedClasses(ILightkeeperFramework framework)
    {
        // execute + verify
        verifySharedReusableServer(framework);
    }

    static void verifySharedReusableServer(ILightkeeperFramework framework)
    {
        try (var ignored = ParallelOverlapProbe.enter(framework))
        {
            assertThat(framework.worlds().main().name()).isNotBlank();
            final ILightkeeperFramework previous = SHARED_FRAMEWORK.compareAndExchange(null, framework);
            if (previous != null)
            {
                assertThat(framework).isSameAs(previous);
                System.out.println("SESSION_PROOF reusable-classes-shared-server=true");
            }
        }
    }
}
