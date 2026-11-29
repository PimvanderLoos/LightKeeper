package nl.pim16aap2.lightkeeper.agent.spigot;

import tools.jackson.databind.ObjectMapper;
import nl.pim16aap2.lightkeeper.nms.api.IBotPlayerNmsAdapter;
import nl.pim16aap2.lightkeeper.nms.api.ServerCompatibility;
import nl.pim16aap2.lightkeeper.nms.common.ReflectiveBotPlayerNmsAdapter;
import nl.pim16aap2.lightkeeper.nms.v121r7.TeleportAcknowledgementV1_21_R7;
import nl.pim16aap2.lightkeeper.nms.v263.TeleportAcknowledgementV26_3;
import nl.pim16aap2.lightkeeper.protocol.AgentProtocolMapper;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Spigot/Paper plugin entry point for the LightKeeper runtime agent.
 *
 * <p>The plugin opens a Unix domain socket server, receives JSON protocol requests, routes them to
 * action handlers, and returns JSON responses. It is the composition root for all agent components in this package and
 * owns startup/shutdown lifecycle behavior.
 */
public final class SpigotLightkeeperAgentPlugin extends JavaPlugin
{
    private static final System.Logger LOG = System.getLogger(SpigotLightkeeperAgentPlugin.class.getName());

    /** Prefix used to extract CraftBukkit package revision identifiers. */
    static final String CRAFTBUKKIT_PACKAGE_PREFIX = "org.bukkit.craftbukkit.";

    /**
     * Shared object mapper for request/response serialization.
     */
    private final ObjectMapper objectMapper = AgentProtocolMapper.create();

    /**
     * Single-thread executor that accepts incoming socket connections.
     */
    private final ExecutorService acceptExecutor = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().name("lightkeeper-agent-accept-", 0).factory()
    );
    /**
     * Per-connection request handling executor.
     */
    private final ExecutorService requestExecutor = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * Indicates whether the socket server should keep accepting connections.
     */
    private volatile boolean running;
    /**
     * Active filesystem path for the Unix domain socket.
     */
    private Path socketPath = Path.of("lightkeeper-agent.sock");
    /**
     * Bound server socket channel, initialized during startup.
     */
    private @Nullable ServerSocketChannel serverSocketChannel;
    /**
     * Request dispatcher wired during startup.
     */
    private @Nullable AgentRequestDispatcher requestDispatcher;
    /**
     * Structured server-error capture, installed during {@link #onLoad()}.
     */
    private @Nullable AgentServerErrorCapture serverErrorCapture;

    /**
     * Installs the structured server-error capture appender.
     *
     * <p>This runs in {@code onLoad} — before any plugin's {@code onEnable} — so enable-time errors of the
     * plugins under test are already captured. Install failures leave capture inactive but never break agent
     * startup.
     */
    @Override
    public void onLoad()
    {
        final AgentServerErrorCapture capture = new AgentServerErrorCapture(getLogger());
        serverErrorCapture = capture;
        capture.install();
    }

    /**
     * Initializes agent configuration and socket server.
     */
    @Override
    public void onEnable()
    {
        try
        {
            final AgentConfiguration configuration = AgentConfiguration.fromSystemProperties();
            socketPath = configuration.socketPath();

            final ServerCompatibility release = resolveNmsCompatibility(
                Bukkit.getName(), Bukkit.getBukkitVersion(), getServer().getClass().getPackageName()
            );
            final IBotPlayerNmsAdapter botPlayerNmsAdapter = switch (release)
            {
                case V1_21_R7 -> new ReflectiveBotPlayerNmsAdapter(TeleportAcknowledgementV1_21_R7::resolve);
                case V26_3 -> new ReflectiveBotPlayerNmsAdapter(TeleportAcknowledgementV26_3::resolve);
            };

            final AgentMainThreadExecutor mainThreadExecutor = new AgentMainThreadExecutor(this);
            final AgentSyntheticPlayerStore playerStore = new AgentSyntheticPlayerStore();
            getServer().getPluginManager().registerEvents(
                new AgentSyntheticPlayerLifecycleListener(playerStore, getLogger()), this);
            final AgentMenuActions menuActions = new AgentMenuActions(
                mainThreadExecutor,
                playerStore
            );
            final AtomicLong tickCounter = new AtomicLong(0L);
            final AgentWorldActions worldActions = new AgentWorldActions(
                this,
                mainThreadExecutor,
                tickCounter
            );
            final AgentPlayerActions playerActions = new AgentPlayerActions(
                this,
                mainThreadExecutor,
                playerStore,
                botPlayerNmsAdapter
            );
            final AgentPlayerStateActions playerStateActions = new AgentPlayerStateActions(
                mainThreadExecutor,
                playerStore,
                objectMapper,
                botPlayerNmsAdapter
            );
            final AgentEventCapture eventCapture = new AgentEventCapture(this, mainThreadExecutor, tickCounter);
            final AgentEventActions eventActions = new AgentEventActions(eventCapture);

            final AgentServerErrorCapture errorCapture = serverErrorCapture;
            if (errorCapture == null)
                throw new IllegalStateException("Server-error capture is not initialized; onLoad did not run.");
            final AgentServerErrorActions serverErrorActions = new AgentServerErrorActions(errorCapture);

            requestDispatcher = new AgentRequestDispatcher(
                objectMapper,
                worldActions,
                playerActions,
                playerStateActions,
                menuActions,
                eventActions,
                serverErrorActions,
                new AgentRequestDispatcher.Config(
                    configuration.authToken(),
                    configuration.protocolVersion(),
                    configuration.expectedAgentSha256(),
                    getLogger()
                )
            );

            startTickLoop(worldActions);
            startServer(socketPath);
        }
        catch (Exception exception)
        {
            getLogger().log(Level.SEVERE, "Failed to start LightKeeper Spigot agent.", exception);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    /**
     * Stops the socket server and cleans up synthetic player state.
     */
    @Override
    public void onDisable()
    {
        running = false;
        closeQuietly(serverSocketChannel);

        final AgentServerErrorCapture errorCapture = serverErrorCapture;
        if (errorCapture != null)
            errorCapture.uninstall();

        requestExecutor.shutdownNow();
        acceptExecutor.shutdownNow();

        final AgentRequestDispatcher dispatcher = requestDispatcher;
        if (dispatcher != null)
            dispatcher.cleanupSyntheticPlayers();

        try
        {
            Files.deleteIfExists(socketPath);
        }
        catch (IOException exception)
        {
            getLogger().warning("Failed to delete agent socket path '" + socketPath + "'.");
        }
    }

    /** Resolves the adapter release from Bukkit runtime metadata before loading NMS bindings. */
    static ServerCompatibility resolveNmsCompatibility(String backend, String bukkitVersion, String packageName)
    {
        if (!"Paper".equals(backend) && !"Spigot".equals(backend) && !"CraftBukkit".equals(backend))
        {
            throw new IllegalStateException(
                "Unsupported Bukkit backend '%s'. Supported backends: Paper and Spigot.".formatted(backend)
            );
        }

        final ServerCompatibility release = ServerCompatibility.findBukkitRelease(bukkitVersion)
            .orElseThrow(() -> new IllegalStateException(
                "Unsupported Bukkit version '%s'. Supported Minecraft versions: %s."
                    .formatted(bukkitVersion, ServerCompatibility.supportedVersions())
            ));
        final String revision = extractCraftBukkitRevision(packageName);
        if (!release.acceptsCraftBukkitRevision(revision))
        {
            throw new IllegalStateException(
                "Unsupported CraftBukkit revision '%s' for %s %s.".formatted(revision, backend, bukkitVersion)
            );
        }
        return release;
    }

    /**
     * Extracts the CraftBukkit revision segment from a server package name.
     *
     * @param packageName
     *     Fully-qualified server package name.
     * @return Revision value such as {@code v1_21_R7}, or {@code null} when no explicit revision suffix exists.
     *
     * @throws IllegalStateException
     *     When the package name does not match expected CraftBukkit structure.
     */
    static @Nullable String extractCraftBukkitRevision(String packageName)
    {
        final String normalizedPackageName = packageName.trim();
        if ("org.bukkit.craftbukkit".equals(normalizedPackageName))
            return null;
        if (!normalizedPackageName.startsWith(CRAFTBUKKIT_PACKAGE_PREFIX))
        {
            throw new IllegalStateException(
                "Unexpected CraftBukkit package '%s'. Expected prefix '%s'."
                    .formatted(normalizedPackageName, CRAFTBUKKIT_PACKAGE_PREFIX)
            );
        }

        final int separatorIndex = normalizedPackageName.lastIndexOf('.');
        if (separatorIndex < 0 || separatorIndex == normalizedPackageName.length() - 1)
        {
            throw new IllegalStateException(
                "Unable to resolve CraftBukkit NMS revision from package '%s'."
                    .formatted(normalizedPackageName)
            );
        }

        final String revision = normalizedPackageName.substring(separatorIndex + 1);
        if (revision.equals("craftbukkit"))
            return null;
        return revision;
    }

    /**
     * Starts the scheduler task that increments the shared world action tick counter.
     *
     * @param worldActions
     *     World action handler that owns the tick counter.
     */
    private void startTickLoop(AgentWorldActions worldActions)
    {
        Bukkit.getScheduler().runTaskTimer(this, worldActions::incrementTick, 1L, 1L);
    }

    /**
     * Initializes and binds the Unix domain socket server.
     *
     * @param resolvedSocketPath
     *     Absolute socket path to bind.
     * @throws IOException
     *     When directory creation, socket cleanup, or binding fails.
     */
    private void startServer(Path resolvedSocketPath)
        throws IOException
    {
        if (resolvedSocketPath.getParent() != null)
            Files.createDirectories(resolvedSocketPath.getParent());
        Files.deleteIfExists(resolvedSocketPath);

        serverSocketChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        serverSocketChannel.bind(UnixDomainSocketAddress.of(resolvedSocketPath));

        running = true;
        acceptExecutor.execute(this::acceptLoop);
        getLogger().info("LightKeeper agent started at socket path: " + resolvedSocketPath);
    }

    /**
     * Accept loop for incoming UDS connections.
     *
     * <p>Each accepted connection is handed to the request executor for independent processing.
     */
    private void acceptLoop()
    {
        while (running)
        {
            try
            {
                final ServerSocketChannel localServerSocketChannel = serverSocketChannel;
                if (localServerSocketChannel == null)
                {
                    if (running)
                    {
                        getLogger().warning(
                            "Agent accept loop is running without an initialized server socket channel."
                        );
                    }
                    return;
                }

                final SocketChannel socketChannel = localServerSocketChannel.accept();
                try
                {
                    requestExecutor.execute(() -> handleConnection(socketChannel));
                }
                catch (RejectedExecutionException exception)
                {
                    closeQuietly(socketChannel);
                    if (running)
                        getLogger().log(Level.WARNING, "Agent request executor rejected a connection.", exception);
                }
            }
            catch (IOException exception)
            {
                if (running)
                    getLogger().log(Level.WARNING, "Agent accept loop failed.", exception);
            }
        }
    }

    /**
     * Processes a single request/response stream over a connected socket channel.
     *
     * @param socketChannel
     *     Accepted socket channel.
     */
    private void handleConnection(SocketChannel socketChannel)
    {
        final AgentRequestDispatcher dispatcher = requestDispatcher;
        if (dispatcher == null)
        {
            getLogger().warning("Request dispatcher is not initialized; closing incoming connection.");
            closeQuietly(socketChannel);
            return;
        }

        try (
            socketChannel;
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(Channels.newInputStream(socketChannel), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(Channels.newOutputStream(socketChannel), StandardCharsets.UTF_8))
        )
        {
            boolean handshakeCompleted = false;
            String line;
            while (running && (line = reader.readLine()) != null && running)
            {
                final AgentRequestDispatcher.RequestDispatchResult dispatchResult =
                    dispatcher.handleRequestLine(line, handshakeCompleted);
                handshakeCompleted = dispatchResult.handshakeCompleted();
                writer.write(dispatchResult.responseJson());
                writer.newLine();
                writer.flush();
            }
        }
        catch (IOException exception)
        {
            if (running)
                getLogger().log(Level.WARNING, "Agent connection failed.", exception);
        }
    }

    /**
     * Closes a socket channel while suppressing close failures.
     *
     * @param channel
     *     Channel to close; may be {@code null}.
     */
    private static void closeQuietly(@Nullable SocketChannel channel)
    {
        if (channel == null)
            return;

        try
        {
            channel.close();
        }
        catch (IOException exception)
        {
            LOG.log(
                System.Logger.Level.WARNING,
                "Failed to close socket channel cleanly.",
                exception
            );
        }
    }

    /**
     * Closes a server socket channel while suppressing close failures.
     *
     * @param channel
     *     Channel to close; may be {@code null}.
     */
    private static void closeQuietly(@Nullable ServerSocketChannel channel)
    {
        if (channel == null)
            return;

        try
        {
            channel.close();
        }
        catch (IOException exception)
        {
            LOG.log(
                System.Logger.Level.WARNING,
                "Failed to close server socket channel cleanly.",
                exception
            );
        }
    }

}
