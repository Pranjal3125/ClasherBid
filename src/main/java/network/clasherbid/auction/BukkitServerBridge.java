package network.clasherbid.auction;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Paper runtime implementation of {@link ServerBridge}.
 */
public final class BukkitServerBridge implements ServerBridge {
    private final Plugin plugin;
    private final Logger logger;

    public BukkitServerBridge(Plugin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.logger = plugin.getLogger();
    }

    @Override
    public long nowMillis() {
        return System.currentTimeMillis();
    }

    @Override
    public UUID resolveKnownPlayerId(String name) {
        if (name == null || name.isBlank()) return null;
        Player exact = Bukkit.getPlayerExact(name);
        if (exact != null) return exact.getUniqueId();
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached == null) return null;
        if (!cached.isOnline() && !cached.hasPlayedBefore()) return null;
        return cached.getUniqueId();
    }

    @Override
    public String resolvePlayerName(UUID playerId) {
        if (playerId == null) return "Unknown";
        Player online = Bukkit.getPlayer(playerId);
        if (online != null) return online.getName();
        OfflinePlayer offline = Bukkit.getOfflinePlayer(playerId);
        String name = offline.getName();
        return (name != null && !name.isBlank()) ? name : playerId.toString().substring(0, 8);
    }

    @Override
    public boolean isOnline(UUID playerId) {
        return playerId != null && Bukkit.getPlayer(playerId) != null;
    }

    @Override
    public boolean isAlive(UUID playerId) {
        if (playerId == null) return false;
        Player player = Bukkit.getPlayer(playerId);
        return player != null && !player.isDead();
    }

    @Override
    public void sendMessage(UUID playerId, Component message) {
        if (playerId == null || message == null) return;
        Player player = Bukkit.getPlayer(playerId);
        if (player != null) {
            player.sendMessage(message);
        }
    }

    @Override
    public void sendSound(UUID playerId, Sound sound, float volume, float pitch) {
        if (playerId == null || sound == null) return;
        Player player = Bukkit.getPlayer(playerId);
        if (player != null) {
            player.playSound(player.getLocation(), sound, volume, pitch);
        }
    }

    @Override
    public void broadcastMessage(Component message) {
        if (message == null) return;
        Bukkit.broadcast(message);
    }

    @Override
    public void broadcastSound(Sound sound, float volume, float pitch) {
        if (sound == null) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.playSound(player.getLocation(), sound, volume, pitch);
        }
    }

    @Override
    public TaskHandle scheduleRepeatingTicks(long delayTicks, long periodTicks, Runnable task) {
        BukkitTask bukkitTask = Bukkit.getScheduler().runTaskTimer(plugin, task, delayTicks, periodTicks);
        return bukkitTask::cancel;
    }

    @Override
    public TaskHandle scheduleLaterTicks(long delayTicks, Runnable task) {
        BukkitTask bukkitTask = Bukkit.getScheduler().runTaskLater(plugin, task, delayTicks);
        return bukkitTask::cancel;
    }

    @Override
    public void runNextTick(Runnable task) {
        Bukkit.getScheduler().runTask(plugin, task);
    }

    @Override
    public void logSevere(String msg, Throwable ex) {
        if (ex != null) {
            logger.log(Level.SEVERE, msg, ex);
        } else {
            logger.severe(msg);
        }
    }

    @Override
    public void logWarning(String msg) {
        logger.warning(msg);
    }

    @Override
    public Inventory createInventory(InventoryHolder holder, int size, Component title) {
        return Bukkit.createInventory(holder, size, title);
    }

    @Override
    public Collection<Player> onlinePlayers() {
        return List.copyOf(Bukkit.getOnlinePlayers());
    }

    @Override
    public ItemDeliveryOutcome deliverItems(UUID playerId, List<ItemStack> items) {
        if (playerId == null) {
            return new ItemDeliveryOutcome(false, false, false, 0L, 0L, List.of());
        }
        Player player = Bukkit.getPlayer(playerId);
        if (player == null) {
            return new ItemDeliveryOutcome(false, false, false, 0L, 0L, items);
        }
        if (player.isDead()) {
            return new ItemDeliveryOutcome(true, true, false, 0L, 0L, items);
        }

        List<ItemStack> deliverable = new ArrayList<>();
        for (ItemStack stack : items) {
            if (stack != null && !stack.getType().isAir() && stack.getAmount() > 0) {
                deliverable.add(stack.clone());
            }
        }
        if (deliverable.isEmpty()) {
            return new ItemDeliveryOutcome(true, false, false, 0L, 0L, List.of());
        }

        int emptySlots = 0;
        for (ItemStack content : player.getInventory().getStorageContents()) {
            if (content == null || content.getType().isAir()) {
                emptySlots++;
            }
        }
        long requiredSlots = 0L;
        int invMaxStack = Math.max(1, player.getInventory().getMaxStackSize());
        for (ItemStack stack : deliverable) {
            int maxStack = Math.max(1, Math.min(stack.getMaxStackSize(), invMaxStack));
            requiredSlots += (stack.getAmount() + (long) maxStack - 1L) / maxStack;
        }
        if (emptySlots < requiredSlots) {
            return new ItemDeliveryOutcome(true, false, true, requiredSlots - emptySlots, 0L, deliverable);
        }

        List<ItemStack> remaining = new ArrayList<>();
        long deliveredAmount = 0L;
        for (ItemStack stack : deliverable) {
            Map<Integer, ItemStack> overflow = player.getInventory().addItem(stack.clone());
            long overflowAmount = overflow.values().stream()
                    .filter(Objects::nonNull)
                    .mapToLong(ItemStack::getAmount)
                    .sum();
            deliveredAmount += Math.max(0L, stack.getAmount() - overflowAmount);
            for (ItemStack left : overflow.values()) {
                if (left != null && !left.getType().isAir() && left.getAmount() > 0) {
                    remaining.add(left.clone());
                }
            }
        }

        return new ItemDeliveryOutcome(true, false, !remaining.isEmpty(), 0L, deliveredAmount, remaining);
    }
}
