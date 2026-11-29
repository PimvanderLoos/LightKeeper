package nl.pim16aap2.lightkeeper.nms.api;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Supported Minecraft releases. Paper and Spigot share every entry and its NMS adapter.
 */
public enum ServerCompatibility
{
    /** The default Paper and Spigot release. */
    V1_21_R7("1.21.11", 21, "v1_21_R7"),

    /** The Paper and Spigot 26.3 release. */
    V26_3("26.3", 25, null);

    /** Selector for the default supported release. */
    public static final String LATEST_SUPPORTED = "latest-supported";

    /** Bukkit release with either a legacy API suffix or a Paper build suffix. */
    private static final Pattern BUKKIT_VERSION =
        Pattern.compile("(?<version>[0-9]+(?:\\.[0-9]+)+)(?:\\.build\\.[0-9]+-[\\w.-]+|-[\\w.-]+)?");

    /** Minecraft release used by both the download and runtime compatibility checks. */
    private final String minecraftVersion;
    /** Minimum JDK feature version required by the server. */
    private final int minimumJavaFeature;
    /** Expected suffix if the runtime reports a versioned CraftBukkit package. */
    private final @Nullable String craftBukkitRevision;

    ServerCompatibility(String minecraftVersion, int minimumJavaFeature, @Nullable String craftBukkitRevision)
    {
        this.minecraftVersion = minecraftVersion;
        this.minimumJavaFeature = minimumJavaFeature;
        this.craftBukkitRevision = craftBukkitRevision;
    }

    /**
     * {@return the release selected by {@link #LATEST_SUPPORTED}}
     */
    public static ServerCompatibility defaultRelease()
    {
        return V1_21_R7;
    }

    /**
     * Finds a release by its exact Minecraft version.
     *
     * @param version
     *     Exact Minecraft release.
     * @return The registered release, if supported.
     */
    public static Optional<ServerCompatibility> findRelease(String version)
    {
        return Arrays.stream(values()).filter(release -> release.minecraftVersion.equals(version)).findFirst();
    }

    /**
     * Extracts the Minecraft release from the Bukkit API version.
     *
     * @param bukkitVersion
     *     Version reported by Bukkit, including its optional API or build suffix.
     * @return The registered release, if supported.
     */
    public static Optional<ServerCompatibility> findBukkitRelease(String bukkitVersion)
    {
        final var matcher = BUKKIT_VERSION.matcher(bukkitVersion);
        return matcher.matches() ? findRelease(matcher.group("version")) : Optional.empty();
    }

    /**
     * {@return the supported releases in registration order, for diagnostics}
     */
    public static String supportedVersions()
    {
        return Arrays.stream(values()).map(ServerCompatibility::minecraftVersion).collect(Collectors.joining(", "));
    }

    /**
     * {@return the exact Minecraft release}
     */
    public String minecraftVersion()
    {
        return minecraftVersion;
    }

    /**
     * {@return the minimum Java feature version for this release}
     */
    public int minimumJavaFeature()
    {
        return minimumJavaFeature;
    }

    /**
     * Checks the runtime CraftBukkit package against the registered layout.
     *
     * @param revision
     *     The CraftBukkit package revision, or null for an unversioned package.
     * @return Whether the package is compatible with this release.
     */
    public boolean acceptsCraftBukkitRevision(@Nullable String revision)
    {
        return revision == null || revision.equals(craftBukkitRevision);
    }
}
