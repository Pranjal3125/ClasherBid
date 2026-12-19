package network.clasherbid;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import network.clasherbid.auction.EconomyGateway;
import network.clasherbid.auction.ServerBridge;
import network.clasherbid.config.MessageService;
import network.clasherbid.config.PluginConfig;
import network.clasherbid.gui.GuiKeys;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import java.nio.file.Path;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared test doubles (FakeEconomyGateway, FakeServerBridge) for ClasherBid M2/M3 tests.
 */
public final class TestAuctionSupport {
    public static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private TestAuctionSupport() {}

    public static GuiKeys guiKeys() {
        return new GuiKeys(PaperTestHarness.key("gui-action"), PaperTestHarness.key("gui-amount"));
    }

    public static MessageService messageService(Path dir, PluginConfig config, FakeServerBridge server) {
        return new MessageService(
                dir.toFile(),
                () -> MessageService.class.getResourceAsStream("/messages.yml"),
                () -> {},
                config,
                server::broadcastMessage,
                (sound, vol, pitch) -> server.broadcastSound(sound, vol, pitch)
        );
    }

    public static final class FakeEconomyGateway implements EconomyGateway {
        private final Map<UUID, Double> balances = new ConcurrentHashMap<>();
        private final List<String> operations = new ArrayList<>();
        private int withdrawCalls;
        private int depositCalls;
        private boolean nextWithdrawFail;
        private boolean nextWithdrawUncertain;
        private String withdrawError = "Insufficient funds";
        private boolean nextDepositFail;
        private boolean nextDepositUncertain;
        private boolean failAllDeposits;
        private String depositError = "Vault deposit error";
        private Runnable onWithdrawSuccess;
        private Runnable onDepositSuccess;

        public void setBalance(UUID playerId, double amount) {
            balances.put(playerId, amount);
        }

        public int withdrawCalls() { return withdrawCalls; }
        public int depositCalls() { return depositCalls; }
        public List<String> operations() { return List.copyOf(operations); }

        public void failNextWithdraw(String err) {
            this.nextWithdrawFail = true;
            this.withdrawError = err;
        }

        public void uncertainNextWithdraw(String err) {
            this.nextWithdrawUncertain = true;
            this.withdrawError = err;
        }

        public void failNextDeposit(String err) {
            this.nextDepositFail = true;
            this.depositError = err;
        }

        public void uncertainNextDeposit(String err) {
            this.nextDepositUncertain = true;
            this.depositError = err;
        }

        public void failAllDeposits(boolean fail) {
            this.failAllDeposits = fail;
        }

        public void onNextWithdrawSuccess(Runnable hook) {
            this.onWithdrawSuccess = hook;
        }

        public void onNextDepositSuccess(Runnable hook) {
            this.onDepositSuccess = hook;
        }

        @Override
        public String providerName() {
            return "FakeVault";
        }

        @Override
        public String format(double amount) {
            DecimalFormatSymbols symbols = DecimalFormatSymbols.getInstance(Locale.US);
            if (Math.abs(amount - Math.rint(amount)) < 1e-6) {
                return "$" + new DecimalFormat("#,##0", symbols).format(amount);
            }
            return "$" + new DecimalFormat("#,##0.00", symbols).format(amount);
        }

        @Override
        public double balance(UUID playerId) {
            return balances.getOrDefault(playerId, 0.0);
        }

        @Override
        public boolean has(UUID playerId, double amount) {
            return balance(playerId) >= amount;
        }

        @Override
        public EconomyResult withdraw(UUID playerId, double amount) {
            withdrawCalls++;
            operations.add("withdraw:" + playerId + ":" + amount);
            if (nextWithdrawUncertain) {
                nextWithdrawUncertain = false;
                return EconomyResult.uncertainResult(withdrawError);
            }
            if (nextWithdrawFail) {
                nextWithdrawFail = false;
                return EconomyResult.failure(withdrawError, balance(playerId));
            }
            double current = balance(playerId);
            if (current < amount) {
                return EconomyResult.failure("Insufficient funds", current);
            }
            double next = current - amount;
            balances.put(playerId, next);
            if (onWithdrawSuccess != null) {
                Runnable hook = onWithdrawSuccess;
                onWithdrawSuccess = null;
                hook.run();
            }
            return EconomyResult.ok(next);
        }

        @Override
        public EconomyResult deposit(UUID playerId, double amount) {
            depositCalls++;
            operations.add("deposit:" + playerId + ":" + amount);
            if (nextDepositUncertain) {
                nextDepositUncertain = false;
                return EconomyResult.uncertainResult(depositError);
            }
            if (nextDepositFail || failAllDeposits) {
                nextDepositFail = false;
                return EconomyResult.failure(depositError, balance(playerId));
            }
            double next = balance(playerId) + amount;
            balances.put(playerId, next);
            if (onDepositSuccess != null) {
                Runnable hook = onDepositSuccess;
                onDepositSuccess = null;
                hook.run();
            }
            return EconomyResult.ok(next);
        }
    }

    public static final class FakeServerBridge implements ServerBridge {
        private static final class ScheduledTask implements TaskHandle {
            final Runnable runnable;
            final long runAtMillis;
            final boolean repeating;
            boolean cancelled;

            ScheduledTask(Runnable runnable, long runAtMillis, boolean repeating) {
                this.runnable = runnable;
                this.runAtMillis = runAtMillis;
                this.repeating = repeating;
            }

            @Override
            public void cancel() {
                this.cancelled = true;
            }
        }

        private long nowMillis = 1_700_000_000_000L;
        private final Map<UUID, PaperTestHarness.TestPlayer> players = new LinkedHashMap<>();
        private final Map<String, UUID> cachedNames = new LinkedHashMap<>();
        private final Map<UUID, List<Component>> sentMessages = new LinkedHashMap<>();
        private final Map<UUID, List<PaperTestHarness.SoundCall>> sentSounds = new LinkedHashMap<>();
        private final List<Component> broadcasts = new ArrayList<>();
        private final List<PaperTestHarness.SoundCall> broadcastSounds = new ArrayList<>();
        private final List<String> severeLogs = new ArrayList<>();
        private final List<String> warningLogs = new ArrayList<>();
        private final List<ScheduledTask> repeatingTasks = new ArrayList<>();
        private final List<ScheduledTask> laterTasks = new ArrayList<>();
        private final Deque<Runnable> nextTickQueue = new ArrayDeque<>();

        public void setNowMillis(long nowMillis) {
            this.nowMillis = nowMillis;
        }

        public void advanceMillis(long deltaMillis) {
            this.nowMillis += deltaMillis;
        }

        public void advanceSeconds(long seconds) {
            this.nowMillis += seconds * 1000L;
        }

        public PaperTestHarness.TestPlayer registerPlayer(UUID uuid, String name) {
            PaperTestHarness.TestPlayer tp = PaperTestHarness.player(uuid, name);
            players.put(uuid, tp);
            cachedNames.put(name.toLowerCase(Locale.ROOT), uuid);
            return tp;
        }

        public void registerKnownOfflinePlayer(UUID uuid, String name) {
            cachedNames.put(name.toLowerCase(Locale.ROOT), uuid);
        }

        public void runRepeatingTicks() {
            for (ScheduledTask task : List.copyOf(repeatingTasks)) {
                if (!task.cancelled) {
                    task.runnable.run();
                }
            }
            repeatingTasks.removeIf(t -> t.cancelled);
        }

        public void runDueLaterTasks() {
            List<ScheduledTask> snapshot = new ArrayList<>(laterTasks);
            for (ScheduledTask task : snapshot) {
                if (!task.cancelled && nowMillis >= task.runAtMillis) {
                    task.cancelled = true;
                    laterTasks.remove(task);
                    task.runnable.run();
                }
            }
            laterTasks.removeIf(t -> t.cancelled);
        }

        public void runNextTickQueue() {
            while (!nextTickQueue.isEmpty()) {
                nextTickQueue.poll().run();
            }
        }

        public int activeRepeatingTaskCount() {
            return (int) repeatingTasks.stream().filter(t -> !t.cancelled).count();
        }

        public int activeLaterTaskCount() {
            return (int) laterTasks.stream().filter(t -> !t.cancelled).count();
        }

        public List<String> sentPlainMessages(UUID playerId) {
            return sentMessages.getOrDefault(playerId, List.of()).stream()
                    .map(PLAIN::serialize)
                    .toList();
        }

        public List<String> broadcastPlainMessages() {
            return broadcasts.stream().map(PLAIN::serialize).toList();
        }

        public List<PaperTestHarness.SoundCall> sentSounds(UUID playerId) {
            return List.copyOf(sentSounds.getOrDefault(playerId, List.of()));
        }

        public List<PaperTestHarness.SoundCall> broadcastSounds() {
            return List.copyOf(broadcastSounds);
        }

        public List<String> severeLogs() { return List.copyOf(severeLogs); }
        public List<String> warningLogs() { return List.copyOf(warningLogs); }

        public void clearMessagesAndBroadcasts() {
            sentMessages.clear();
            sentSounds.clear();
            broadcasts.clear();
            broadcastSounds.clear();
        }

        @Override
        public long nowMillis() {
            return nowMillis;
        }

        @Override
        public UUID resolveKnownPlayerId(String name) {
            if (name == null || name.isBlank()) return null;
            for (PaperTestHarness.TestPlayer tp : players.values()) {
                if (tp.player().isOnline() && tp.name().equalsIgnoreCase(name)) {
                    return tp.uuid();
                }
            }
            return cachedNames.get(name.toLowerCase(Locale.ROOT));
        }

        @Override
        public String resolvePlayerName(UUID playerId) {
            if (playerId == null) return "Unknown";
            PaperTestHarness.TestPlayer tp = players.get(playerId);
            if (tp != null) return tp.name();
            for (Map.Entry<String, UUID> e : cachedNames.entrySet()) {
                if (playerId.equals(e.getValue())) return e.getKey();
            }
            return playerId.toString().substring(0, 8);
        }

        @Override
        public boolean isOnline(UUID playerId) {
            PaperTestHarness.TestPlayer tp = players.get(playerId);
            return tp != null && tp.player().isOnline();
        }

        @Override
        public boolean isAlive(UUID playerId) {
            PaperTestHarness.TestPlayer tp = players.get(playerId);
            return tp != null && tp.player().isOnline() && !tp.player().isDead();
        }

        @Override
        public void sendMessage(UUID playerId, Component message) {
            if (playerId == null || message == null) return;
            sentMessages.computeIfAbsent(playerId, k -> new ArrayList<>()).add(message);
            PaperTestHarness.TestPlayer tp = players.get(playerId);
            if (tp != null) {
                tp.player().sendMessage(message);
            }
        }

        @Override
        public void sendSound(UUID playerId, Sound sound, float volume, float pitch) {
            if (playerId == null || sound == null) return;
            sentSounds.computeIfAbsent(playerId, k -> new ArrayList<>())
                    .add(new PaperTestHarness.SoundCall(sound, volume, pitch));
        }

        @Override
        public void broadcastMessage(Component message) {
            if (message != null) {
                broadcasts.add(message);
            }
        }

        @Override
        public void broadcastSound(Sound sound, float volume, float pitch) {
            if (sound != null) {
                broadcastSounds.add(new PaperTestHarness.SoundCall(sound, volume, pitch));
            }
        }

        @Override
        public TaskHandle scheduleRepeatingTicks(long delayTicks, long periodTicks, Runnable task) {
            ScheduledTask st = new ScheduledTask(task, nowMillis + delayTicks * 50L, true);
            repeatingTasks.add(st);
            return st;
        }

        @Override
        public TaskHandle scheduleLaterTicks(long delayTicks, Runnable task) {
            ScheduledTask st = new ScheduledTask(task, nowMillis + delayTicks * 50L, false);
            laterTasks.add(st);
            return st;
        }

        @Override
        public void runNextTick(Runnable task) {
            if (task != null) {
                nextTickQueue.add(task);
            }
        }

        @Override
        public void logSevere(String msg, Throwable ex) {
            severeLogs.add(msg);
        }

        @Override
        public void logWarning(String msg) {
            warningLogs.add(msg);
        }

        @Override
        public Inventory createInventory(InventoryHolder holder, int size, Component title) {
            return PaperTestHarness.inventory(holder, size, title);
        }

        @Override
        public Collection<Player> onlinePlayers() {
            return players.values().stream()
                    .filter(tp -> tp.player().isOnline())
                    .map(PaperTestHarness.TestPlayer::player)
                    .toList();
        }

        @Override
        public ItemDeliveryOutcome deliverItems(UUID playerId, List<ItemStack> items) {
            if (playerId == null) {
                return new ItemDeliveryOutcome(false, false, false, 0L, 0L, List.of());
            }
            PaperTestHarness.TestPlayer tp = players.get(playerId);
            if (tp == null || !tp.player().isOnline()) {
                return new ItemDeliveryOutcome(false, false, false, 0L, 0L, items);
            }
            if (tp.player().isDead()) {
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
            for (ItemStack content : tp.inventory().getStorageContents()) {
                if (content == null || content.getType().isAir()) {
                    emptySlots++;
                }
            }
            long requiredSlots = 0L;
            int invMaxStack = Math.max(1, tp.inventory().getMaxStackSize());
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
                Map<Integer, ItemStack> overflow = tp.inventory().addItem(stack.clone());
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
}
