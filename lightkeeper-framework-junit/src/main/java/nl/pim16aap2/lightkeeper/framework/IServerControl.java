package nl.pim16aap2.lightkeeper.framework;

import nl.pim16aap2.lightkeeper.protocol.CommandSource;
import nl.pim16aap2.lightkeeper.protocol.ServerPluginSnapshot;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Server-control facet of the framework: command execution, console output, platform, filesystem access, process
 * lifecycle, tick counter, and captured server errors.
 *
 * <p>Obtained from {@link ILightkeeperFramework#server()}.
 */
public interface IServerControl
{
    /**
     * Executes a command from the requested source.
     *
     * @param source
     *     The command source.
     * @param command
     *     The command text.
     * @return Command result.
     */
    CommandResult executeCommand(CommandSource source, String command);

    /**
     * Gets a snapshot of captured Minecraft server output lines.
     *
     * @return Captured server output lines ordered oldest-to-newest.
     */
    List<String> output();

    /**
     * Gets the server platform (e.g. PAPER, SPIGOT).
     *
     * @return Server platform.
     */
    Platform platform();

    /**
     * Gets the Minecraft server's working directory.
     *
     * <p>Filesystem contract: reading is safe at any time; writing (e.g. seeding database files or patching
     * plugin configurations) is only safe while the server is stopped — between {@link #stop()} and {@link #start()} —
     * because the server reads most files once at boot and may overwrite them on shutdown.
     *
     * @return The server directory.
     */
    Path directory();

    /**
     * Gets the data directory of a plugin inside the server's {@code plugins} directory.
     *
     * <p>The directory may not exist yet, e.g. before the plugin's first boot. The filesystem contract of
     * {@link #directory()} applies.
     *
     * @param pluginName
     *     The plugin's name, as used for its data directory (usually the {@code name} from its {@code plugin.yml}).
     * @return The plugin data directory.
     */
    Path pluginDataDirectory(String pluginName);

    /**
     * Gets the data of the plugin with the given name.
     *
     * @param pluginName
     *     The plugin's name from its {@code plugin.yml}).
     * @return The plugin snapshot if the plugin exists on the server.
     */
    Optional<ServerPluginSnapshot> plugin(String pluginName);

    /**
     * Crashes the Minecraft server immediately by force-killing the process.
     *
     * <p>All fixtures created before the crash are invalidated: player and world handles obtained earlier no
     * longer refer to live server state. In shared-server mode the server must be started again via {@link #start()} or
     * {@link #restart()} before the next test method runs, otherwise that method fails fast; annotate the test method
     * with {@code @FreshServer} to receive a fresh server process instead, and avoid {@link ReusableServer} on classes
     * that stop or crash the server.
     */
    void crash();

    /**
     * Stops the Minecraft server gracefully via the console {@code stop} command, force-killing it only when it does
     * not exit within the shutdown timeout.
     *
     * <p>Synthetic players are removed before the server shuts down so they quit cleanly. All fixtures created
     * before the stop are invalidated, exactly as documented on {@link #crash()}. While the server is stopped, the
     * server directory may be modified freely — see {@link #directory()}.
     *
     * @throws IllegalStateException
     *     If the server is not running.
     */
    void stop();

    /**
     * Starts the Minecraft server after a {@link #stop()} or {@link #crash()} call.
     *
     * <p>Only worlds configured in the runtime manifest are preloaded again. Players and worlds created at runtime
     * before the server went down are <strong>not</strong> recreated; tests must re-establish their own fixtures after
     * starting.
     *
     * @throws IllegalStateException
     *     If the server is already running.
     */
    void start();

    /**
     * Restarts the Minecraft server: a graceful {@link #stop()} when it is running, followed by {@link #start()}.
     *
     * <p>Also valid when the server is already down (after {@link #stop()} or {@link #crash()}), in which case it
     * only starts the server. See {@link #start()} for what is — and is not — restored.
     */
    void restart();

    /**
     * Gets the agent's monotonic tick counter, for correlating against {@link CapturedEventSnapshot#tick()} stamps.
     *
     * <p>This is an agent-relative counter (ticks since the agent enabled), not the server's absolute game tick:
     * it resets on every server start, so values are only comparable within one server session.
     *
     * @return The monotonic, session-relative server tick.
     */
    long currentTick();

    /**
     * Gets a handle over the always-on server-error capture.
     *
     * <p>The agent captures every WARN-or-worse log event inside the server as a structured snapshot — with the
     * real throwable class, message, and cause chain — from the moment the agent plugin loads (before any plugin's
     * {@code onEnable}). Failures inside the logging system itself (reported via Log4j's status logger) and stack
     * traces written to the server process's raw stderr file descriptor are captured as well.
     *
     * <p>In shared-server mode the capture buffer is cleared automatically at the end of every test method (and at the
     * end of every {@link ReusableServer} class), so each test observes only the errors of its own window; the first
     * test's window also covers server boot. Known gaps: exceptions that are caught and never logged are invisible, as
     * are log events emitted before the agent plugin loads (use {@link #output()} for pre-boot inspection).
     *
     * @return A handle exposing the captured server errors.
     */
    ServerErrorsHandle errors();
}
