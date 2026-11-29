package nl.pim16aap2.lightkeeper.agent.spigot;

import nl.pim16aap2.lightkeeper.nms.api.BotLoginRequest;
import nl.pim16aap2.lightkeeper.nms.api.IBotLoginConnection;
import nl.pim16aap2.lightkeeper.nms.api.IBotLoginOutcome;
import nl.pim16aap2.lightkeeper.nms.api.IBotPlayerNmsAdapter;
import nl.pim16aap2.lightkeeper.protocol.AgentErrorCode;
import nl.pim16aap2.lightkeeper.protocol.AgentProtocolException;
import nl.pim16aap2.lightkeeper.protocol.CreatePlayer;
import nl.pim16aap2.lightkeeper.protocol.ExecutePlayerCommand;
import nl.pim16aap2.lightkeeper.protocol.HasPlayerPermission;
import nl.pim16aap2.lightkeeper.protocol.LeftClickBlock;
import nl.pim16aap2.lightkeeper.protocol.MutatePlayerPermission;
import nl.pim16aap2.lightkeeper.protocol.PlacePlayerBlock;
import nl.pim16aap2.lightkeeper.protocol.PlayerChat;
import nl.pim16aap2.lightkeeper.protocol.RemovePlayer;
import nl.pim16aap2.lightkeeper.protocol.RightClickBlock;
import nl.pim16aap2.lightkeeper.protocol.TabCompletePlayer;
import nl.pim16aap2.lightkeeper.protocol.TeleportPlayer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.CommandMap;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

/**
 * Protocol action handler for synthetic player lifecycle, movement, and world interactions.
 *
 * <p>This class is responsible for creating/removing synthetic players, executing commands as those players,
 * placing blocks through player context, and teleporting players.
 */
final class AgentPlayerActions
{
    /** Reason sent to full-login bots when LightKeeper closes their connection. */
    private static final String BOT_REMOVAL_REASON = "LightKeeper bot removed.";

    /**
     * Owning plugin used for logging and permission attachment scope.
     */
    private final JavaPlugin plugin;
    /**
     * Scheduler bridge to execute Bukkit mutations on the main server thread.
     */
    private final AgentMainThreadExecutor mainThreadExecutor;
    /**
     * Synthetic player state and message registry.
     */
    private final AgentSyntheticPlayerStore playerStore;
    /**
     * NMS-backed synthetic player implementation.
     */
    private final IBotPlayerNmsAdapter botPlayerNmsAdapter;
    /** Prevents queued login work from transferring ownership after shutdown begins. */
    private volatile boolean stopping;

    /**
     * The server's {@link CommandMap}, resolved lazily and cached on first tab-complete.
     *
     * <p>{@code CraftServer#getCommandMap()} is not declared on the {@code org.bukkit.Server} interface on either
     * distribution (Spigot returns a versioned {@code SimpleCommandMap}, Paper an unversioned {@code CommandMap}),
     * so it can only be reached reflectively off the live server instance; the {@code CommandMap} interface it
     * returns is regular spigot-api, so no per-version NMS module is required.
     */
    private @Nullable CommandMap cachedCommandMap;

    /**
     * @param plugin
     *     Plugin context for logger and permission attachment scope.
     * @param mainThreadExecutor
     *     Main-thread execution bridge for Bukkit-safe operations.
     * @param playerStore
     *     Registry containing synthetic players and related state.
     * @param botPlayerNmsAdapter
     *     NMS adapter used to spawn/remove synthetic players and drain received messages.
     */
    AgentPlayerActions(
        JavaPlugin plugin,
        AgentMainThreadExecutor mainThreadExecutor,
        AgentSyntheticPlayerStore playerStore,
        IBotPlayerNmsAdapter botPlayerNmsAdapter)
    {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.mainThreadExecutor = Objects.requireNonNull(mainThreadExecutor, "mainThreadExecutor");
        this.playerStore = Objects.requireNonNull(playerStore, "playerStore");
        this.botPlayerNmsAdapter = Objects.requireNonNull(botPlayerNmsAdapter, "botPlayerNmsAdapter");
    }

    /**
     * Handles {@code CREATE_PLAYER} by routing to the full-login pipeline or the legacy spawn path.
     *
     * @param command
     *     Typed command carrying player name, UUID, world, spawn coordinates, health, permissions,
     *     invulnerability, join mode, and locale.
     * @return Response containing the created player's UUID and name.
     *
     * @throws Exception
     *     Propagates validation, login, and main-thread execution failures.
     */
    CreatePlayer.Response handleCreatePlayer(CreatePlayer.Command command)
        throws Exception
    {
        return switch (command.joinMode())
        {
            case FULL_LOGIN -> handleFullLoginPlayer(command);
            case LEGACY_SPAWN -> handleLegacySpawnPlayer(command);
        };
    }

    /**
     * Spawns a synthetic player through the internal legacy spawn path (main thread).
     *
     * @param command
     *     Typed create-player command in {@code LEGACY_SPAWN} mode (a non-null UUID is guaranteed by validation).
     * @return Response containing the created player's UUID and name.
     *
     * @throws Exception
     *     Propagates validation and main-thread execution failures.
     */
    private CreatePlayer.Response handleLegacySpawnPlayer(CreatePlayer.Command command)
        throws Exception
    {
        final String name = command.name();
        final UUID uuid = Objects.requireNonNull(command.uuid(), "uuid may not be null under LEGACY_SPAWN.");
        final String worldName = command.worldName();
        final Double x = command.x();
        final Double y = command.y();
        final Double z = command.z();
        final Double health = command.health();
        final String permissionsCsv = command.permissionsCsv();

        final Player player = mainThreadExecutor.callOnMainThread(() ->
        {
            requireAcceptingPlayers();
            final World world = Bukkit.getWorld(worldName);
            if (world == null)
                throw new IllegalArgumentException("World '%s' does not exist.".formatted(worldName));

            final Location spawnLocation = x == null || y == null || z == null
                ? world.getSpawnLocation()
                : new Location(world, x, y, z);
            final Player spawnedPlayer;
            try
            {
                spawnedPlayer = botPlayerNmsAdapter.spawnPlayer(
                    uuid,
                    name,
                    world,
                    spawnLocation,
                    command.invulnerable(),
                    preparedPlayer -> playerStore.registerSyntheticPlayer(uuid, preparedPlayer));
            }
            catch (RuntimeException exception)
            {
                playerStore.removeSyntheticPlayer(uuid);
                throw exception;
            }
            spawnedPlayer.setInvulnerable(command.invulnerable());
            if (health != null)
                spawnedPlayer.setHealth(Math.min(spawnedPlayer.getMaxHealth(), health));

            if (permissionsCsv != null && !permissionsCsv.isBlank())
                playerStore.setPermissions(plugin, uuid, spawnedPlayer, permissionsCsv);

            return spawnedPlayer;
        });

        plugin.getLogger().info(
            "LK_AGENT: Spawned synthetic player '%s' (%s) in world '%s'."
                .formatted(player.getName(), player.getUniqueId(), worldName)
        );
        return new CreatePlayer.Response(player.getUniqueId(), player.getName());
    }

    /**
     * Joins a synthetic player through the full vanilla login pipeline.
     *
     * <p>The driver runs off the main thread (it fires {@code AsyncPlayerPreLoginEvent} on the connection
     * thread; the join completes on the main thread), so this method blocks the calling connection thread — not
     * the server main thread — while awaiting the {@code PlayerJoinEvent} for the bot's name. Whitelist/ban/full/
     * plugin denials and timeouts are surfaced as typed {@link AgentProtocolException}s.
     *
     * <p>The driver wait and the join-event wait share ONE deadline bounded by the agent's sync-operation
     * timeout, preserving the {@code RuntimeProtocol} invariant that the agent reports its own detailed
     * {@code TIMEOUT} before the client watchdog (timeout + margin) gives up.
     *
     * @param command
     *     Typed create-player command in {@code FULL_LOGIN} mode.
     * @return Response containing the server-assigned offline UUID and name.
     *
     * @throws Exception
     *     Propagates login failures and main-thread execution failures.
     */
    private CreatePlayer.Response handleFullLoginPlayer(CreatePlayer.Command command)
        throws Exception
    {
        if (Bukkit.isPrimaryThread())
            throw new IllegalStateException(
                "FULL_LOGIN joins must not run on the server main thread: the join blocks on PlayerJoinEvent, "
                    + "which fires on the main thread, so this would deadlock.");

        final String name = command.name();
        final @Nullable String locale = command.locale();
        final long timeoutSeconds = mainThreadExecutor.syncOperationTimeoutSeconds();
        // One shared deadline for the whole FULL_LOGIN join: listener registration (first, so it naturally has
        // the full budget), the driver, the join-event wait, and the post-join placement all draw from it.
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);

        final CountDownLatch joinLatch = new CountDownLatch(1);
        final AtomicReference<Player> joinedPlayer = new AtomicReference<>();
        final AtomicReference<Player> preRegisteredPlayer = new AtomicReference<>();
        final Listener listener = new Listener()
        {
        };
        final EventExecutor executor = (ignoredListener, event) ->
        {
            if (stopping)
            {
                return;
            }
            if (event instanceof PlayerLoginEvent loginEvent && loginEvent.getPlayer().getName().equals(name)
                && loginEvent.getResult() == PlayerLoginEvent.Result.ALLOWED)
            {
                final Player player = loginEvent.getPlayer();
                player.setInvulnerable(command.invulnerable());
                playerStore.registerJoiningPlayer(player.getUniqueId(), player);
                preRegisteredPlayer.set(player);
            }
            else if (event instanceof PlayerJoinEvent joinEvent && joinEvent.getPlayer().getName().equals(name))
            {
                final Player player = joinEvent.getPlayer();
                // Reassert the requested final state in case a join handler deliberately changed it.
                player.setInvulnerable(command.invulnerable());
                joinedPlayer.set(player);
                joinLatch.countDown();
            }
        };
        mainThreadExecutor.callOnMainThread(() ->
        {
            requireAcceptingPlayers();
            // Fail fast on an unknown world before opening any connection.
            if (Bukkit.getWorld(command.worldName()) == null)
                throw new IllegalArgumentException("World '%s' does not exist.".formatted(command.worldName()));
            Bukkit.getPluginManager().registerEvent(
                PlayerLoginEvent.class, listener, EventPriority.HIGHEST, executor, plugin);
            Bukkit.getPluginManager().registerEvent(
                PlayerJoinEvent.class, listener, EventPriority.MONITOR, executor, plugin);
            return Boolean.TRUE;
        });

        Exception primaryFailure = null;
        boolean creationCompleted = false;
        IBotLoginConnection connection = null;
        try
        {
            requireAcceptingPlayers();
            final int port = Bukkit.getServer().getPort();
            final IBotLoginOutcome outcome = botPlayerNmsAdapter.loginDriver().login(
                new BotLoginRequest(name, port, locale, Duration.ofSeconds(timeoutSeconds)));

            if (outcome instanceof IBotLoginOutcome.Denied denied)
                throw new AgentProtocolException(
                    AgentErrorCode.PLAYER_JOIN_DENIED,
                    "Bot '%s' was denied during %s: %s".formatted(name, denied.phase(), denied.reason()));
            if (outcome instanceof IBotLoginOutcome.TimedOut timedOut)
                throw new AgentProtocolException(
                    AgentErrorCode.PLAYER_JOIN_TIMEOUT,
                    "Bot '%s' did not complete the login pipeline within %d seconds (stalled in the %s phase)."
                        .formatted(name, timeoutSeconds, timedOut.phase()));

            connection = ((IBotLoginOutcome.Joined) outcome).connection();
            awaitJoinEvent(joinLatch, deadlineNanos, name, timeoutSeconds);

            final Player player = Objects.requireNonNull(joinedPlayer.get(), "joined player");
            registerJoinedPlayer(player, command, connection);
            creationCompleted = true;

            plugin.getLogger().info(
                "LK_AGENT: Full-login player '%s' (%s) joined.".formatted(player.getName(), player.getUniqueId()));
            return new CreatePlayer.Response(player.getUniqueId(), player.getName());
        }
        catch (Exception exception)
        {
            primaryFailure = exception;
            throw exception;
        }
        finally
        {
            if (!creationCompleted)
            {
                final Player registered = preRegisteredPlayer.get();
                if (connection != null)
                {
                    closeFullLoginConnection(name, registered, connection);
                }
                else if (registered != null)
                {
                    playerStore.removeSyntheticPlayer(registered.getUniqueId(), registered);
                }
            }
            unregisterJoinListener(listener, deadlineNanos, primaryFailure);
        }
    }

    /**
     * Awaits the join event on the residual of the shared deadline.
     *
     * <p>The join event gets only the time remaining, never a fresh budget: the driver has already reached the
     * play phase, so this wait is normally near-instant.
     *
     * @param joinLatch
     *     Latch tripped by the one-shot {@code PlayerJoinEvent} listener.
     * @param deadlineNanos
     *     The shared join deadline ({@link System#nanoTime()} based).
     * @param name
     *     Bot name, for error messages.
     * @param timeoutSeconds
     *     Total join budget, for error messages.
     * @throws AgentProtocolException
     *     With {@code PLAYER_JOIN_TIMEOUT} when the deadline expires, or {@code INTERRUPTED} when the waiting
     *     thread is interrupted (matching {@link AgentMainThreadExecutor}'s contract).
     */
    private static void awaitJoinEvent(CountDownLatch joinLatch, long deadlineNanos, String name, long timeoutSeconds)
        throws AgentProtocolException
    {
        final long remainingNanos = deadlineNanos - System.nanoTime();
        try
        {
            if (remainingNanos <= 0L || !joinLatch.await(remainingNanos, TimeUnit.NANOSECONDS))
                throw new AgentProtocolException(
                    AgentErrorCode.PLAYER_JOIN_TIMEOUT,
                    "Bot '%s' completed login but no PlayerJoinEvent fired within the %d-second join budget."
                        .formatted(name, timeoutSeconds));
        }
        catch (InterruptedException exception)
        {
            Thread.currentThread().interrupt();
            throw new AgentProtocolException(
                AgentErrorCode.INTERRUPTED,
                "Interrupted while awaiting PlayerJoinEvent for bot '%s'.".formatted(name),
                exception);
        }
    }

    /**
     * Unregisters the one-shot join listener without masking a primary failure or blowing the shared deadline.
     *
     * <p>The cleanup gets {@code min(remaining, 10s)} of the deadline with a 2-second floor: enough to run a
     * trivial main-thread task even when the budget is exhausted, but never a fresh full budget. A cleanup
     * failure is suppressed onto the primary failure when one exists, and logged otherwise.
     *
     * @param listener
     *     The listener to unregister.
     * @param deadlineNanos
     *     The shared join deadline ({@link System#nanoTime()} based).
     * @param primaryFailure
     *     The failure currently propagating out of the join, or {@code null} when the join succeeded.
     */
    private void unregisterJoinListener(Listener listener, long deadlineNanos, @Nullable Exception primaryFailure)
    {
        final long remainingSeconds = TimeUnit.NANOSECONDS.toSeconds(deadlineNanos - System.nanoTime());
        final long cleanupBudgetSeconds = Math.max(2L, Math.min(10L, remainingSeconds));
        try
        {
            mainThreadExecutor.callOnMainThread(() ->
            {
                HandlerList.unregisterAll(listener);
                return Boolean.TRUE;
            }, cleanupBudgetSeconds);
        }
        catch (Exception cleanupFailure)
        {
            if (primaryFailure != null)
                primaryFailure.addSuppressed(cleanupFailure);
            else
                plugin.getLogger().log(
                    Level.WARNING, "Failed to unregister the full-login join listener.", cleanupFailure);
        }
    }

    /**
     * Registers a freshly joined full-login player in the store and applies the requested placement, health,
     * and permissions on the main thread.
     *
     * <p>Placement honors the command's world and, when present, its explicit coordinates; a command that only
     * names a world places the bot at that world's spawn. This mirrors the legacy-spawn semantics for both the
     * {@code join(name, world)} wire shape (world only) and the builder's {@code atLocation} shape (world +
     * coordinates).
     *
     * @param player
     *     The joined Bukkit player.
     * @param command
     *     The originating create-player command carrying world, coordinates, health, and permissions.
     *
     * @param connection
     *     The client transport to transfer to the bot registration.
     *
     * @throws Exception
     *     Propagates main-thread execution failures.
     */
    private void registerJoinedPlayer(Player player, CreatePlayer.Command command, IBotLoginConnection connection)
        throws Exception
    {
        final UUID uuid = player.getUniqueId();
        final Double health = command.health();
        final String permissionsCsv = command.permissionsCsv();
        mainThreadExecutor.callOnMainThread(() ->
        {
            requireAcceptingPlayers();
            final World world = Bukkit.getWorld(command.worldName());
            if (world == null)
                throw new IllegalArgumentException("World '%s' does not exist.".formatted(command.worldName()));

            final Location target = command.x() == null || command.y() == null || command.z() == null
                ? world.getSpawnLocation()
                : new Location(world, command.x(), command.y(), command.z());
            player.teleport(target);

            if (!player.equals(playerStore.getRequiredPlayer(uuid)))
                throw new IllegalStateException(
                    "Full-login player '%s' (%s) changed between login and join events."
                        .formatted(player.getName(), uuid));
            player.setInvulnerable(command.invulnerable());
            if (health != null)
                player.setHealth(Math.min(player.getMaxHealth(), health));
            if (permissionsCsv != null && !permissionsCsv.isBlank())
                playerStore.setPermissions(plugin, uuid, player, permissionsCsv);
            playerStore.attachLoginConnection(uuid, player, connection);
            return Boolean.TRUE;
        });
    }

    /**
     * Handles {@code REMOVE_PLAYER} by removing permissions, despawning the synthetic player, and cleaning state.
     *
     * @param command
     *     Typed command carrying the player UUID.
     * @return Response when cleanup completes.
     *
     * @throws Exception
     *     Propagates main-thread execution failures.
     */
    RemovePlayer.Response handleRemovePlayer(RemovePlayer.Command command)
        throws Exception
    {
        final UUID uuid = command.uuid();
        final var disconnect = new CompletableFuture<Boolean>();
        final Player player = playerStore.beginRemoval(uuid, disconnect);
        final long timeoutSeconds = mainThreadExecutor.syncOperationTimeoutSeconds();
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        try
        {
            final boolean fullLogin = mainThreadExecutor.callOnMainThread(() ->
            {
                playerStore.requireCurrentRemoval(uuid, disconnect);
                if (playerStore.isFullLogin(uuid))
                {
                    // Kick through the real connection so the server owns player-list removal.
                    if (player.isOnline())
                    {
                        playerStore.observeRemovalKick(uuid, disconnect, () -> player.kickPlayer(BOT_REMOVAL_REASON));
                    }
                    if (!player.isOnline())
                    {
                        disconnect.complete(true);
                    }
                    return true;
                }
                removeLegacyPlayer(uuid, player);
                return false;
            });
            if (fullLogin)
            {
                awaitDisconnect(disconnect, player, uuid, deadlineNanos);
                final long remainingSeconds = TimeUnit.NANOSECONDS.toSeconds(deadlineNanos - System.nanoTime());
                mainThreadExecutor.callOnMainThread(() ->
                {
                    playerStore.requireCurrentRemoval(uuid, disconnect);
                    finishFullLoginRemoval(uuid, player);
                    return Boolean.TRUE;
                }, Math.max(1L, remainingSeconds));
            }
        }
        finally
        {
            playerStore.endRemoval(uuid, disconnect);
        }

        plugin.getLogger().info("LK_AGENT: Removed synthetic player '%s' (%s).".formatted(player.getName(), uuid));
        return new RemovePlayer.Response();
    }

    private static void awaitDisconnect(
        CompletableFuture<Boolean> disconnect,
        Player player,
        UUID uuid,
        long deadlineNanos)
        throws Exception
    {
        try
        {
            // Quit may be delivered on a later tick. Keep the main thread free to process it.
            if (!disconnect.isDone() && Bukkit.isPrimaryThread())
            {
                throw new IllegalStateException("Cannot await the bot disconnect on the Bukkit main thread.");
            }
            if (!disconnect.get(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS))
            {
                throw new AgentProtocolException(
                    AgentErrorCode.REQUEST_FAILED,
                    "PlayerKickEvent was cancelled by a plugin: full-login bot '%s' (%s) is still online."
                        .formatted(player.getName(), uuid)
                );
            }
        }
        catch (TimeoutException exception)
        {
            throw new AgentProtocolException(
                AgentErrorCode.TIMEOUT,
                "Full-login bot '%s' (%s) did not disconnect within the removal deadline."
                    .formatted(player.getName(), uuid),
                exception
            );
        }
        catch (InterruptedException exception)
        {
            Thread.currentThread().interrupt();
            throw new AgentProtocolException(AgentErrorCode.INTERRUPTED, "Interrupted while removing bot.", exception);
        }
    }

    private void finishFullLoginRemoval(UUID uuid, Player player)
    {
        playerStore.removePermissionAttachment(uuid, player);
        playerStore.removeSyntheticPlayer(uuid);
    }

    private void removeLegacyPlayer(UUID uuid, Player player)
    {
        playerStore.removePermissionAttachment(uuid, player);
        botPlayerNmsAdapter.removePlayer(player);
        playerStore.removeSyntheticPlayer(uuid);
    }

    /**
     * Handles {@code EXECUTE_PLAYER_COMMAND} by dispatching the command in the player's execution context.
     *
     * @param req
     *     Typed command carrying the player UUID and command string.
     * @return Response containing whether dispatch succeeded.
     *
     * @throws Exception
     *     Propagates main-thread execution failures.
     */
    ExecutePlayerCommand.Response handleExecutePlayerCommand(ExecutePlayerCommand.Command req)
        throws Exception
    {
        final UUID uuid = req.uuid();
        final String rawCommand = req.command();
        final String command = rawCommand.startsWith("/") ? rawCommand.substring(1) : rawCommand;
        final Boolean dispatched = mainThreadExecutor.callOnMainThread(() ->
        {
            final Player player = playerStore.getRequiredActivePlayer(uuid, "EXECUTE_PLAYER_COMMAND");
            // performCommand only runs commands the player context knows; fall back to the server dispatcher so
            // commands reachable only through Bukkit.dispatchCommand still execute (parity with the flat branch).
            if (player.performCommand(command))
                return Boolean.TRUE;
            return Bukkit.dispatchCommand(player, command);
        });

        return new ExecutePlayerCommand.Response(dispatched);
    }

    /**
     * Handles {@code TAB_COMPLETE_PLAYER} by computing command tab-completions in the player's context.
     *
     * <p>Any single leading slash is stripped before the buffer reaches {@code CommandMap#tabComplete}, mirroring
     * {@link #handleExecutePlayerCommand}: the map matches command names without a slash, and its args-completion
     * branch does a raw {@code knownCommands.get} lookup that a leading slash would defeat. The remaining
     * whitespace of the buffer is preserved verbatim, since a trailing space selects argument completion rather
     * than command-name completion. A {@code null} result (unknown command, or a plugin {@code TabCompleter}
     * returning {@code null}) is normalized to an empty list. Completions are permission-filtered for the
     * synthetic player exactly as they would be for a real client.
     *
     * <p>No {@code TabCompleteEvent}/{@code AsyncTabCompleteEvent} is fired: this path exercises registered
     * commands and {@code TabCompleter}s, not plugins that customize completions purely through those events.
     *
     * @param command
     *     Typed command carrying the player UUID and the raw command-line buffer.
     * @return Response containing the ordered tab-completion suggestions.
     *
     * @throws Exception
     *     Propagates main-thread execution failures, and {@link IllegalStateException} when the server
     *     {@code CommandMap} cannot be resolved.
     */
    TabCompletePlayer.Response handleTabCompletePlayer(TabCompletePlayer.Command command)
        throws Exception
    {
        final UUID uuid = command.uuid();
        final String rawCommandLine = command.commandLine();
        final String commandLine = rawCommandLine.startsWith("/") ? rawCommandLine.substring(1) : rawCommandLine;

        final List<String> completions = mainThreadExecutor.callOnMainThread(() ->
        {
            final Player player = playerStore.getRequiredActivePlayer(uuid, "TAB_COMPLETE_PLAYER");
            final CommandMap commandMap = resolveCommandMap();
            final List<String> result = commandMap.tabComplete(player, commandLine);
            return result == null ? List.<String>of() : List.copyOf(result);
        });

        return new TabCompletePlayer.Response(completions);
    }

    /**
     * Resolves the server's {@link CommandMap}, caching it after the first lookup.
     *
     * <p>The accessor lives on the concrete {@code CraftServer} (versioned on Spigot, unversioned on Paper) and
     * not on the {@code org.bukkit.Server} interface the agent compiles against, so it is reached reflectively.
     * A missing or renamed accessor on a future fork fails loudly here on first use instead of silently
     * returning empty completions forever.
     *
     * @return The live server command map.
     * @throws IllegalStateException
     *     When the accessor is absent, inaccessible, or returns something other than a {@link CommandMap}.
     */
    private CommandMap resolveCommandMap()
    {
        final CommandMap resolved = cachedCommandMap;
        if (resolved != null)
            return resolved;

        try
        {
            final Object server = Bukkit.getServer();
            final Object rawCommandMap = server.getClass().getMethod("getCommandMap").invoke(server);
            if (!(rawCommandMap instanceof CommandMap commandMap))
                throw new IllegalStateException(
                    "Server#getCommandMap() returned %s, which is not a CommandMap."
                        .formatted(rawCommandMap == null ? "null" : rawCommandMap.getClass().getName()));
            cachedCommandMap = commandMap;
            return commandMap;
        }
        catch (ReflectiveOperationException exception)
        {
            throw new IllegalStateException(
                "Failed to resolve the server CommandMap via reflection; tab-completion is unavailable on this "
                    + "server distribution.",
                exception);
        }
    }

    /**
     * Handles {@code PLACE_PLAYER_BLOCK} by setting the target block type in the player's current world.
     *
     * @param command
     *     Typed command carrying UUID, material key, and block coordinates.
     * @return Response containing the resulting block material key.
     *
     * @throws Exception
     *     Propagates validation and main-thread execution failures.
     */
    PlacePlayerBlock.Response handlePlacePlayerBlock(PlacePlayerBlock.Command command)
        throws Exception
    {
        final UUID uuid = command.uuid();
        final String materialKey = command.materialKey();
        final int x = command.x();
        final int y = command.y();
        final int z = command.z();
        final Material material = AgentRequestParsers.parseMaterial(materialKey);
        if (material == null)
            throw new IllegalArgumentException("Unknown material '%s'.".formatted(materialKey));

        final String finalMaterial = mainThreadExecutor.callOnMainThread(() ->
        {
            final Player player = playerStore.getRequiredActivePlayer(uuid, "PLACE_PLAYER_BLOCK");
            final World world = player.getWorld();
            world.getBlockAt(x, y, z).setType(material);
            return world.getBlockAt(x, y, z).getType().getKey().toString();
        });

        return new PlacePlayerBlock.Response(finalMaterial);
    }

    /**
     * Handles {@code LEFT_CLICK_BLOCK} by firing a synthetic left-click block interaction event.
     *
     * @param command
     *     Typed command carrying UUID, block coordinates, and block face.
     * @return Response containing whether the fired interaction event was cancelled.
     *
     * @throws Exception
     *     Propagates validation and main-thread execution failures.
     */
    LeftClickBlock.Response handleLeftClickBlock(LeftClickBlock.Command command)
        throws Exception
    {
        final boolean cancelled = handleClickBlock(
            command.uuid(), command.x(), command.y(), command.z(), command.blockFace(), Action.LEFT_CLICK_BLOCK
        );
        return new LeftClickBlock.Response(cancelled);
    }

    /**
     * Handles {@code RIGHT_CLICK_BLOCK} by firing a synthetic right-click block interaction event.
     *
     * @param command
     *     Typed command carrying UUID, block coordinates, and block face.
     * @return Response containing whether the fired interaction event was cancelled.
     *
     * @throws Exception
     *     Propagates validation and main-thread execution failures.
     */
    RightClickBlock.Response handleRightClickBlock(RightClickBlock.Command command)
        throws Exception
    {
        final boolean cancelled = handleClickBlock(
            command.uuid(), command.x(), command.y(), command.z(), command.blockFace(), Action.RIGHT_CLICK_BLOCK
        );
        return new RightClickBlock.Response(cancelled);
    }

    /**
     * Handles {@code TELEPORT_PLAYER} by teleporting a synthetic player to the given world coordinates.
     *
     * @param command
     *     Typed command carrying player UUID, world name, and target coordinates.
     * @return Response with {@code teleported} result.
     *
     * @throws Exception
     *     Propagates main-thread execution failures.
     */
    TeleportPlayer.Response handleTeleportPlayer(TeleportPlayer.Command command)
        throws Exception
    {
        final UUID uuid = command.uuid();
        final String worldName = command.worldName();
        final double x = command.x();
        final double y = command.y();
        final double z = command.z();

        if (worldName.isBlank())
            throw new IllegalArgumentException("Argument 'worldName' must not be blank.");

        final Boolean teleported = mainThreadExecutor.callOnMainThread(() ->
        {
            final Player player = playerStore.getRequiredActivePlayer(uuid, "TELEPORT_PLAYER");
            final World world = Bukkit.getWorld(worldName);
            if (world == null)
                throw new IllegalArgumentException("World '%s' does not exist.".formatted(worldName));
            final boolean result = player.teleport(new Location(world, x, y, z));
            if (!result)
                playerStore.getRequiredActivePlayer(uuid, "TELEPORT_PLAYER");
            return result;
        });

        return new TeleportPlayer.Response(teleported);
    }

    /**
     * Handles {@code MUTATE_PLAYER_PERMISSION} by granting, revoking, or unsetting a single permission node on
     * the player's LightKeeper-managed permission attachment.
     *
     * @param command
     *     Typed command carrying player UUID, permission node, and mutation mode.
     * @return Response when the mutation has been applied.
     *
     * @throws Exception
     *     Propagates validation and main-thread execution failures.
     */
    MutatePlayerPermission.Response handleMutatePlayerPermission(MutatePlayerPermission.Command command)
        throws Exception
    {
        final UUID uuid = command.uuid();
        final String permission = command.permission();
        final MutatePlayerPermission.Mode mode = command.mode();

        mainThreadExecutor.callOnMainThread(() ->
        {
            final Player player = playerStore.getRequiredActivePlayer(uuid, "MUTATE_PLAYER_PERMISSION");
            switch (mode)
            {
                case GRANT ->
                    playerStore.setPermission(plugin, uuid, player, permission, true);
                case REVOKE ->
                    playerStore.setPermission(plugin, uuid, player, permission, false);
                case UNSET -> playerStore.unsetPermission(uuid, permission);
            }
            return Boolean.TRUE;
        });

        return new MutatePlayerPermission.Response();
    }

    /**
     * Handles {@code HAS_PLAYER_PERMISSION} by querying the live permission value on the player.
     *
     * @param command
     *     Typed command carrying player UUID and permission node.
     * @return Response containing the live {@code hasPermission} result.
     *
     * @throws Exception
     *     Propagates validation and main-thread execution failures.
     */
    HasPlayerPermission.Response handleHasPlayerPermission(HasPlayerPermission.Command command)
        throws Exception
    {
        final UUID uuid = command.uuid();
        final String permission = command.permission();

        final Boolean value = mainThreadExecutor.callOnMainThread(
            () -> playerStore.getRequiredActivePlayer(uuid, "HAS_PLAYER_PERMISSION").hasPermission(permission)
        );

        return new HasPlayerPermission.Response(value);
    }

    /**
     * Handles {@code PLAYER_CHAT} by making the player say a chat message on the main thread.
     *
     * <p>A plugin-triggered {@code Player#chat} fires the chat event synchronously, so routing through the
     * main thread satisfies Bukkit's sync-event threading rule.
     *
     * @param command
     *     Typed command carrying player UUID and message.
     * @return Response when the chat has been dispatched.
     *
     * @throws Exception
     *     Propagates validation and main-thread execution failures.
     */
    PlayerChat.Response handlePlayerChat(PlayerChat.Command command)
        throws Exception
    {
        final UUID uuid = command.uuid();
        final String message = command.message();

        mainThreadExecutor.callOnMainThread(() ->
        {
            playerStore.getRequiredActivePlayer(uuid, "PLAYER_CHAT").chat(message);
            return Boolean.TRUE;
        });

        return new PlayerChat.Response();
    }

    private void requireAcceptingPlayers()
    {
        if (stopping)
        {
            throw new IllegalStateException("LightKeeper is shutting down.");
        }
    }

    private void closeFullLoginConnection(String name, @Nullable Player player, IBotLoginConnection connection)
    {
        final UUID uuid = player == null ? null : player.getUniqueId();
        final String description = uuid == null ? name : "%s (%s)".formatted(name, uuid);
        final var closed = connection.close().toCompletableFuture();
        final var cleanup = closed.thenRun(() ->
        {
            if (uuid != null && player != null)
            {
                // The server handles Bukkit permissions and player-list teardown after the TCP close.
                playerStore.removeSyntheticPlayer(uuid, player);
            }
        });
        cleanup.copy().orTimeout(mainThreadExecutor.syncOperationTimeoutSeconds(), TimeUnit.SECONDS)
            .exceptionally(failure ->
            {
                plugin.getLogger().log(Level.WARNING, "Failed to close full-login bot " + description, failure);
                return null;
            });
    }

    /**
     * Best-effort shutdown cleanup for all registered synthetic players.
     *
     * <p>Failures for individual players are logged and do not abort cleanup of other players.
     */
    void cleanupSyntheticPlayers()
    {
        stopping = true;
        for (final UUID uuid : playerStore.syntheticPlayerIds())
        {
            try
            {
                final Player player = playerStore.getRequiredPlayer(uuid);
                if (playerStore.isFullLogin(uuid))
                {
                    final IBotLoginConnection connection = playerStore.getLoginConnection(uuid);
                    if (connection != null)
                    {
                        closeFullLoginConnection(player.getName(), player, connection);
                    }
                    // An in-flight login still owns the transport and closes it on cancellation or rollback.
                }
                else
                {
                    removeLegacyPlayer(uuid, player);
                }
            }
            catch (Exception exception)
            {
                plugin.getLogger().warning(
                    "Failed to cleanup synthetic player '%s': %s"
                        .formatted(
                            uuid,
                            Objects.requireNonNullElse(exception.getMessage(), exception.getClass().getName())
                        )
                );
            }
        }
    }

    /**
     * Fires a synthetic block-click interaction event and returns whether it was cancelled.
     *
     * @param uuid
     *     Player performing the click.
     * @param x
     *     Target block X coordinate.
     * @param y
     *     Target block Y coordinate.
     * @param z
     *     Target block Z coordinate.
     * @param blockFaceName
     *     Bukkit {@code BlockFace} enum name.
     * @param action
     *     Bukkit {@code Action} for left or right click.
     * @return {@code true} if the event was cancelled.
     *
     * @throws Exception
     *     Propagates main-thread execution failures.
     */
    private boolean handleClickBlock(UUID uuid, int x, int y, int z, String blockFaceName, Action action)
        throws Exception
    {
        final BlockFace blockFace = AgentRequestParsers.parseBlockFace(blockFaceName);
        if (blockFace == null)
            throw new IllegalArgumentException("Unknown block face '%s'.".formatted(blockFaceName));

        return mainThreadExecutor.callOnMainThread(() ->
        {
            final Player player = playerStore.getRequiredActivePlayer(uuid, "CLICK_BLOCK");
            final Block block = player.getWorld().getBlockAt(x, y, z);
            final ItemStack item = player.getInventory().getItemInMainHand();
            final PlayerInteractEvent event = new PlayerInteractEvent(
                player,
                action,
                item,
                block,
                blockFace,
                EquipmentSlot.HAND
            );
            Bukkit.getPluginManager().callEvent(event);
            return event.isCancelled();
        });
    }
}
