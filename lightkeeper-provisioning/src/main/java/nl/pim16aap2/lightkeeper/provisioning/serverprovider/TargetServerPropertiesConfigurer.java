package nl.pim16aap2.lightkeeper.provisioning.serverprovider;

import nl.pim16aap2.lightkeeper.provisioning.ProvisioningException;
import nl.pim16aap2.lightkeeper.runtime.RuntimeProtocol;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Rewrites target-server {@code server.properties} with runtime-specific networking values.
 */
public final class TargetServerPropertiesConfigurer
{
    /** Whitelist setting for generated offline test servers. */
    static final String DEFAULT_WHITELIST = "false";

    private TargetServerPropertiesConfigurer()
    {
    }

    /**
     * Reserves an available local TCP port.
     *
     * @return A currently available local TCP port.
     *
     * @throws ProvisioningException
     *     If no local TCP port could be reserved.
     */
    public static int reserveAvailableTcpPort()
        throws ProvisioningException
    {
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getByName(RuntimeProtocol.LOOPBACK_HOST)))
        {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
        catch (IOException exception)
        {
            throw new ProvisioningException("Failed to reserve an available TCP port for server startup.", exception);
        }
    }

    /**
     * Updates only the runtime ports, preserving configuration from the prepared snapshot.
     *
     * @param log
     *     Logger for lifecycle messages.
     * @param targetServerPropertiesFile
     *     Path to target {@code server.properties}.
     * @param port
     *     Runtime port to apply.
     * @throws ProvisioningException
     *     If reading or writing properties fails.
     */
    public static void rewriteWithRuntimePort(System.Logger log, Path targetServerPropertiesFile, int port)
        throws ProvisioningException
    {
        rewriteProperties(log, targetServerPropertiesFile, port, Map.of(
            "server-port", Integer.toString(port),
            "query.port", Integer.toString(port)
        ));
    }

    /** Updates a generated target before user configuration overlays are installed. */
    static void applyPreparationDefaults(System.Logger log, Path targetServerPropertiesFile, int port)
        throws ProvisioningException
    {
        rewriteProperties(log, targetServerPropertiesFile, port, Map.of(
            "server-port", Integer.toString(port),
            "query.port", Integer.toString(port),
            "server-ip", RuntimeProtocol.LOOPBACK_HOST,
            "white-list", DEFAULT_WHITELIST
        ));
    }

    private static void rewriteProperties(
        System.Logger log,
        Path targetServerPropertiesFile,
        int port,
        Map<String, String> settings)
        throws ProvisioningException
    {
        final List<String> lines;
        try
        {
            lines = Files.readAllLines(targetServerPropertiesFile, StandardCharsets.UTF_8);
        }
        catch (IOException exception)
        {
            throw new ProvisioningException(
                "Failed to read target server properties '%s'."
                    .formatted(targetServerPropertiesFile),
                exception
            );
        }

        final List<String> updatedLines = new ArrayList<>(lines.size() + settings.size());
        for (final String line : lines)
        {
            final int separator = line.indexOf('=');
            if (separator < 0 || !settings.containsKey(line.substring(0, separator).trim()))
            {
                updatedLines.add(line);
            }
        }
        settings.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> updatedLines.add(entry.getKey() + "=" + entry.getValue()));

        try
        {
            Files.write(targetServerPropertiesFile, updatedLines, StandardCharsets.UTF_8);
        }
        catch (IOException exception)
        {
            throw new ProvisioningException(
                "Failed to write updated target server properties '%s'."
                    .formatted(targetServerPropertiesFile),
                exception
            );
        }

        log.log(
            System.Logger.Level.INFO,
            "Assigned target server port %d in '%s'.".formatted(port, targetServerPropertiesFile)
        );
    }
}
