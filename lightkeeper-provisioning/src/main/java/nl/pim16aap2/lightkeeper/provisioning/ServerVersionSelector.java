package nl.pim16aap2.lightkeeper.provisioning;

import nl.pim16aap2.lightkeeper.nms.api.ServerCompatibility;

import java.util.Objects;
import java.util.OptionalLong;
import java.util.regex.Pattern;

/**
 * A supported server release and its optional Paper build pin. Parsing requires no network access.
 *
 * @param release
 *     The supported Minecraft release.
 * @param buildId
 *     The exact Paper build ID, if requested.
 */
public record ServerVersionSelector(ServerCompatibility release, OptionalLong buildId)
{
    /** A numeric Minecraft release with an optional positive build ID. */
    private static final Pattern VERSION_SELECTOR =
        Pattern.compile("(?<version>[0-9]+(?:\\.[0-9]+)+)(?:-(?<build>[1-9][0-9]*))?");

    /** Supported download backends. */
    public enum Backend
    {
        /** Paper Downloads API. */
        PAPER("Paper", true),

        /** Spigot BuildTools. */
        SPIGOT("Spigot", false);

        /** Backend name used in diagnostics. */
        private final String displayName;

        /** Whether this backend accepts a build ID in addition to a release. */
        private final boolean acceptsBuildPin;

        Backend(String displayName, boolean acceptsBuildPin)
        {
            this.displayName = displayName;
            this.acceptsBuildPin = acceptsBuildPin;
        }
    }

    /**
     * Resolves a supported release selector for a backend.
     *
     * @param backend
     *     The requested server backend.
     * @param requestedVersion
     *     A Minecraft release, the default alias, or a Paper version and build ID.
     * @return The validated selection.
     * @throws IllegalArgumentException
     *     If the selector is blank.
     * @throws ProvisioningException
     *     If the version or build ID is unsupported.
     */
    public static ServerVersionSelector parse(Backend backend, String requestedVersion)
        throws ProvisioningException
    {
        Objects.requireNonNull(backend, "backend");
        final String normalized = Objects.requireNonNull(requestedVersion, "requestedVersion").trim();
        if (normalized.isEmpty())
        {
            throw new IllegalArgumentException("requestedVersion may not be blank.");
        }
        if (normalized.equalsIgnoreCase(ServerCompatibility.LATEST_SUPPORTED))
        {
            return new ServerVersionSelector(ServerCompatibility.defaultRelease(), OptionalLong.empty());
        }

        final var matcher = VERSION_SELECTOR.matcher(normalized);
        if (matcher.matches())
        {
            final var release = ServerCompatibility.findRelease(matcher.group("version"));
            final String build = matcher.group("build");
            if (release.isPresent() && (build == null || backend.acceptsBuildPin))
            {
                try
                {
                    return new ServerVersionSelector(
                        release.get(), build == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(build))
                    );
                }
                catch (NumberFormatException exception)
                {
                    throw new ProvisioningException("Invalid Paper build ID in '%s'.".formatted(normalized), exception);
                }
            }
        }

        throw new ProvisioningException(
            "Unsupported %s version '%s'. Supported Minecraft versions: %s."
                .formatted(backend.displayName, normalized, ServerCompatibility.supportedVersions())
        );
    }
}
