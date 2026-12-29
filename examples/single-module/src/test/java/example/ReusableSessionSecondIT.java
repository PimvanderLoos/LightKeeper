package example;

import nl.pim16aap2.lightkeeper.framework.ILightkeeperFramework;
import nl.pim16aap2.lightkeeper.framework.LightkeeperExtension;
import nl.pim16aap2.lightkeeper.framework.ReusableServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Second opt-in {@link ReusableServer} class proving reuse of the launch-scoped server process. */
@ReusableServer
@ExtendWith(LightkeeperExtension.class)
class ReusableSessionSecondIT
{
    @Test
    void reusableServer_shouldReuseServerStartedByCompatibleClass(ILightkeeperFramework framework)
    {
        // execute + verify
        ReusableSessionFirstIT.verifySharedReusableServer(framework);
    }
}
