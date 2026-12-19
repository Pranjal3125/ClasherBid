package network.clasherbid.auction;

import net.kyori.adventure.text.Component;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Abstraction over Paper/Bukkit runtime services (clock, non-blocking player lookup,
 * messaging, sounds, scheduler tasks, inventory creation, and item delivery).
 */
public interface ServerBridge {
    @FunctionalInterface
    interface TaskHandle {
        void cancel();
    }

    record ItemDeliveryOutcome(
            boolean online,
            boolean dead,
            boolean insufficientSpace,
            long missingSlots,
            long deliveredAmount,
            List<ItemStack> remaining
    ) {
        public ItemDeliveryOutcome {
            remaining = remaining == null ? List.of() : List.copyOf(remaining);
        }
    }

    long nowMillis();

    UUID resolveKnownPlayerId(String name);

    String resolvePlayerName(UUID playerId);

    boolean isOnline(UUID playerId);

    boolean isAlive(UUID playerId);

    void sendMessage(UUID playerId, Component message);

    void sendSound(UUID playerId, Sound sound, float volume, float pitch);

    void broadcastMessage(Component message);

    void broadcastSound(Sound sound, float volume, float pitch);

    TaskHandle scheduleRepeatingTicks(long delayTicks, long periodTicks, Runnable task);

    TaskHandle scheduleLaterTicks(long delayTicks, Runnable task);

    void runNextTick(Runnable task);

    void logSevere(String msg, Throwable ex);

    void logWarning(String msg);

    Inventory createInventory(InventoryHolder holder, int size, Component title);

    Collection<Player> onlinePlayers();

    ItemDeliveryOutcome deliverItems(UUID playerId, List<ItemStack> items);
}
