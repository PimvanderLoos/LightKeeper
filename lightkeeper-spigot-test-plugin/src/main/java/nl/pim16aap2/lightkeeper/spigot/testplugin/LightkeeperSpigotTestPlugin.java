package nl.pim16aap2.lightkeeper.spigot.testplugin;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * Entrypoint for the standalone Spigot test plugin used by integration tests.
 *
 * <p>The plugin exposes the {@code /lktestgui} command and opens InventoryGUI-based menus that can be controlled
 * by a player and through the LightKeeper runtime protocol.</p>
 */
public final class LightkeeperSpigotTestPlugin extends JavaPlugin implements Listener
{
    /**
     * Canonical command name provided by this plugin.
     */
    private static final String COMMAND_NAME = "lktestgui";
    /**
     * Command name used to provoke log events for error-capture integration tests.
     */
    private static final String ERROR_COMMAND_NAME = "lktesterror";
    /**
     * Command name used to log the invoking player's client locale for full-login locale integration tests.
     */
    private static final String LOCALE_COMMAND_NAME = "lktestlocale";
    /**
     * Command name used to emit a clickable {@code run_command} chat component for chat-click integration tests.
     */
    private static final String CLICK_COMMAND_NAME = "lktestclick";
    /**
     * Player-name prefix that enables post-join invulnerability reporting for lifecycle integration tests.
     */
    private static final String JOIN_INVULNERABILITY_PLAYER_PREFIX = "lkjoin";
    /**
     * Prefix for the post-join invulnerability state recorded by the lifecycle integration test.
     */
    private static final String JOIN_INVULNERABILITY_MESSAGE_PREFIX = "LK_POST_JOIN_INVULNERABILITY";
    /**
     * Prefix used for deterministic block interaction messages.
     */
    static final String BLOCK_CLICK_MESSAGE_PREFIX = "LK_BLOCK_CLICK";
    /**
     * Menu service that owns deterministic test GUI construction and transitions.
     */
    private final GuiMenuService guiMenuService = new GuiMenuService();

    /** Bot whose kicks are vetoed while the disable test is active. */
    private @Nullable UUID disableTestBot;

    /**
     * Wires command handling and event listeners.
     */
    @Override
    public void onEnable()
    {
        final PluginCommand pluginCommand = getCommand(COMMAND_NAME);
        if (pluginCommand == null)
            throw new IllegalStateException(
                "Required command '/%s' is not declared in plugin metadata.".formatted(COMMAND_NAME));

        final PluginCommand errorCommand = getCommand(ERROR_COMMAND_NAME);
        if (errorCommand == null)
            throw new IllegalStateException(
                "Required command '/%s' is not declared in plugin metadata.".formatted(ERROR_COMMAND_NAME));

        final PluginCommand localeCommand = getCommand(LOCALE_COMMAND_NAME);
        if (localeCommand == null)
            throw new IllegalStateException(
                "Required command '/%s' is not declared in plugin metadata.".formatted(LOCALE_COMMAND_NAME));

        final PluginCommand clickCommand = getCommand(CLICK_COMMAND_NAME);
        if (clickCommand == null)
            throw new IllegalStateException(
                "Required command '/%s' is not declared in plugin metadata.".formatted(CLICK_COMMAND_NAME));

        pluginCommand.setExecutor(new LkTestGuiCommandExecutor(guiMenuService));
        errorCommand.setExecutor(new LkTestErrorCommandExecutor(getLogger()));
        localeCommand.setExecutor(new LkTestLocaleCommandExecutor(getLogger()));
        clickCommand.setExecutor(new LkTestClickCommandExecutor());
        Objects.requireNonNull(getCommand("lktestdisableagent")).setExecutor((sender, command, label, args) ->
            sender instanceof ConsoleCommandSender && args.length == 1 && disableAgentForBot(args[0]));
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    /**
     * Handles clicks in managed menus deterministically so RPC-simulated clicks match direct player interactions.
     *
     * @param event
     *     Inventory click event fired by Bukkit.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInventoryClick(InventoryClickEvent event)
    {
        final String title = event.getView().getTitle();
        if (!GuiMenuService.isManagedMenuTitle(title))
            return;

        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player))
            return;

        if (GuiMenuService.MAIN_MENU_TITLE.equals(title) && event.getRawSlot() == 0)
        {
            player.sendMessage(GuiMenuService.BUTTON_CLICK_MESSAGE);
            guiMenuService.openSubMenu(player);
            return;
        }

        if (GuiMenuService.SUB_MENU_TITLE.equals(title) && event.getRawSlot() == 0)
        {
            guiMenuService.openMainMenu(player);
            return;
        }

        if (GuiMenuService.SUB_MENU_TITLE.equals(title) && event.getRawSlot() == 2)
            player.closeInventory();
    }

    /**
     * Ensures drag interactions inside test menus remain writable for functional tests.
     *
     * @param event
     *     Inventory drag event fired by Bukkit.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onInventoryDrag(InventoryDragEvent event)
    {
        if (GuiMenuService.isManagedMenuTitle(event.getView().getTitle()))
            event.setCancelled(false);
    }

    /**
     * Records block click interactions so integration tests can prove synthetic block clicks fire real Bukkit events.
     *
     * @param event
     *     Player interaction event fired by Bukkit.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onPlayerInteract(PlayerInteractEvent event)
    {
        if (event.getAction() != Action.LEFT_CLICK_BLOCK && event.getAction() != Action.RIGHT_CLICK_BLOCK)
            return;

        final Block clickedBlock = event.getClickedBlock();
        if (clickedBlock == null)
            return;

        event.getPlayer().sendMessage(
            "%s action=%s block=%s x=%d y=%d z=%d face=%s item=%s"
                .formatted(
                    BLOCK_CLICK_MESSAGE_PREFIX,
                    event.getAction(),
                    clickedBlock.getType().getKey(),
                    clickedBlock.getX(),
                    clickedBlock.getY(),
                    clickedBlock.getZ(),
                    event.getBlockFace(),
                    itemKey(event.getItem())
                )
        );
    }

    /**
     * Schedules damage after Minecraft's spawn-protection window and records the invulnerability state then.
     *
     * @param event
     *     Player join event fired after the player is exposed to plugin handlers.
     */
    @EventHandler(priority = EventPriority.NORMAL)
    public void onPlayerJoin(PlayerJoinEvent event)
    {
        final Player player = event.getPlayer();
        if (!player.getName().startsWith(JOIN_INVULNERABILITY_PLAYER_PREFIX))
            return;
        Bukkit.getScheduler().runTaskLater(this, () ->
        {
            getLogger().info(
                "%s name=%s invulnerable=%s"
                    .formatted(JOIN_INVULNERABILITY_MESSAGE_PREFIX, player.getName(), player.isInvulnerable()));
            player.damage(1_000.0D);
        }, 100L);
    }

    private boolean disableAgentForBot(String name)
    {
        final Player bot = Bukkit.getPlayerExact(name);
        final var agent = Bukkit.getPluginManager().getPlugin("LightkeeperAgentSpigot");
        if (bot == null || agent == null)
        {
            return false;
        }

        disableTestBot = bot.getUniqueId();
        Bukkit.getScheduler().runTaskLater(this, () -> Bukkit.getPluginManager().disablePlugin(agent), 5L);
        return true;
    }

    /**
     * Vetoes kicks of the bot used by the agent-disable test.
     *
     * @param event
     *     The attempted kick.
     */
    @EventHandler
    public void onPlayerKick(PlayerKickEvent event)
    {
        if (event.getPlayer().getUniqueId().equals(disableTestBot))
        {
            event.setCancelled(true);
        }
    }

    /**
     * Confirms the bot quit and the server is still ticking after the agent was disabled.
     *
     * @param event
     *     The player's quit event.
     */
    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event)
    {
        final Player player = event.getPlayer();
        if (player.getUniqueId().equals(disableTestBot))
        {
            disableTestBot = null;
            Bukkit.getScheduler().runTask(this, () ->
            {
                final var agent = Bukkit.getPluginManager().getPlugin("LightkeeperAgentSpigot");
                if (!player.isOnline() && (agent == null || !agent.isEnabled()))
                {
                    getLogger().info("LK_AGENT_DISABLED_BOT_QUIT " + player.getName());
                }
            });
        }
    }

    private static NamespacedKey itemKey(ItemStack itemStack)
    {
        if (itemStack == null)
            return Material.AIR.getKey();
        return itemStack.getType().getKey();
    }
}
