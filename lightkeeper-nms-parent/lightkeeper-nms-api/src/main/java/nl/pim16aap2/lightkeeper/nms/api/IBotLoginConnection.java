package nl.pim16aap2.lightkeeper.nms.api;

import java.util.concurrent.CompletionStage;

/** The client-side connection that LightKeeper owns for a full-login bot. */
@FunctionalInterface
public interface IBotLoginConnection
{
    /**
     * Requests a client-side disconnect without waiting on the caller's thread.
     *
     * @return Completion after the transport closes, or failure if the close could not be initiated.
     */
    CompletionStage<Void> close();
}
