package nl.pim16aap2.lightkeeper.provisioning;

import org.jspecify.annotations.Nullable;

import java.net.URI;

/**
 * Metadata used to build a Spigot server jar with BuildTools.
 *
 * @param minecraftVersion
 *     The resolved Minecraft version/revision to build.
 * @param buildToolsUri
 *     The URI of the BuildTools jar to execute.
 * @param buildToolsIdentity
 *     A stable identifier included in the cache key for BuildTools-based builds.
 * @param buildToolsSha256
 *     The expected lowercase hexadecimal SHA-256 digest of the BuildTools jar, or {@code null} when unavailable.
 */
public record SpigotBuildMetadata(
    String minecraftVersion,
    URI buildToolsUri,
    String buildToolsIdentity,
    @Nullable String buildToolsSha256
)
{
    /**
     * Creates metadata without an expected BuildTools SHA-256 digest.
     *
     * @param minecraftVersion
     *     The resolved Minecraft version/revision to build.
     * @param buildToolsUri
     *     The URI of the BuildTools jar to execute.
     * @param buildToolsIdentity
     *     A stable identifier included in the cache key for BuildTools-based builds.
     */
    public SpigotBuildMetadata(
        String minecraftVersion,
        URI buildToolsUri,
        String buildToolsIdentity)
    {
        this(minecraftVersion, buildToolsUri, buildToolsIdentity, null);
    }
}
