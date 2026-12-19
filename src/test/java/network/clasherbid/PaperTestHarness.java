package network.clasherbid;

import io.papermc.paper.InternalAPIBridge;
import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.persistence.PersistentDataContainerView;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Registry;
import org.bukkit.Server;
import org.bukkit.Sound;
import org.bukkit.UnsafeValues;
import org.bukkit.block.BlockType;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.serialization.DelegateDeserialization;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.enchantments.EnchantmentTarget;
import org.bukkit.entity.EntityCategory;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemFactory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ItemType;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataAdapterContext;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Lightweight JDK-Proxy Paper 26.2 test harness (zero Mockito / MockBukkit).
 * Provides idempotent Bukkit.setServer bootstrap along with functional fakes for
 * ItemStack, ItemMeta, PersistentDataContainer, Inventory, PlayerInventory, and Player.
 */
public final class PaperTestHarness {
    private static final Logger HARNESS_LOGGER = Logger.getLogger("ClasherBidTestHarness");
    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private static final Map<UUID, TestPlayer> REGISTERED_PLAYERS = new ConcurrentHashMap<>();
    private static final Map<String, UUID> NAME_TO_UUID = new ConcurrentHashMap<>();
    private static final List<Component> BROADCASTS = Collections.synchronizedList(new ArrayList<>());

    private static final UnsafeValues UNSAFE_VALUES = createUnsafeValuesProxy();
    private static final ItemFactory ITEM_FACTORY = createItemFactoryProxy();
    private static final PluginManager PLUGIN_MANAGER = createPluginManagerProxy();
    private static final BukkitScheduler SCHEDULER = createSchedulerProxy();
    private static final Server SERVER_PROXY = createServerProxy();

    private PaperTestHarness() {}

    /**
     * Idempotently installs the lightweight Proxy-backed Server into {@link Bukkit}.
     */
    public static Server ensureServer() {
        Server existing = Bukkit.getServer();
        if (existing != null) {
            return existing;
        }
        try {
            Bukkit.setServer(SERVER_PROXY);
        } catch (NoSuchElementException ex) {
            // Paper 26.2 Bukkit.setServer assigns Bukkit.server before logging ServerBuildInfo.buildInfo().
            if (Bukkit.getServer() == null) {
                throw ex;
            }
        }
        return Bukkit.getServer();
    }

    public static Server bootstrap() {
        return ensureServer();
    }

    public static Server server() {
        return ensureServer();
    }

    public static ItemFactory itemFactory() {
        return ITEM_FACTORY;
    }

    public static UnsafeValues unsafeValues() {
        return UNSAFE_VALUES;
    }

    public static NamespacedKey key(String key) {
        return new NamespacedKey("clasherbid", key);
    }

    public static ItemStack itemStack(Material material) {
        return itemStack(material, 1);
    }

    private static boolean isAirMaterial(Material mat) {
        return mat == null || mat == Material.AIR || mat == Material.CAVE_AIR || mat == Material.VOID_AIR
                || "LEGACY_AIR".equals(mat.name());
    }

    public static ItemStack itemStack(Material material, int amount) {
        ensureServer();
        Material safe = material == null ? Material.AIR : material;
        int safeAmount = isAirMaterial(safe) ? 0 : Math.max(0, amount);
        return new FakeItemStack(safe, safeAmount, null);
    }

    public static ItemMeta itemMeta(Material material) {
        ensureServer();
        return ITEM_FACTORY.getItemMeta(material == null ? Material.STONE : material);
    }

    public static PersistentDataContainer persistentDataContainer() {
        return createPdcProxy(new LinkedHashMap<>());
    }

    public static Inventory inventory(InventoryHolder holder, int size) {
        return createInventoryProxy(holder, size, false, null);
    }

    public static Inventory inventory(InventoryHolder holder, InventoryType type) {
        int size = type == null ? 27 : type.getDefaultSize();
        return createInventoryProxy(holder, size, type == InventoryType.PLAYER, type);
    }

    public static Inventory inventory(InventoryHolder holder, int size, Component title) {
        return createInventoryProxy(holder, size, false, null);
    }

    public static PlayerInventory playerInventory(Player holder) {
        return createPlayerInventoryProxy(holder);
    }

    public static Sound sound(String keyName) {
        NamespacedKey key = NamespacedKey.minecraft(keyName);
        return (Sound) Proxy.newProxyInstance(
                Sound.class.getClassLoader(),
                new Class<?>[]{Sound.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getKey", "key" -> key;
                    case "translationKey" -> "sound." + key.getKey();
                    case "toString" -> key.asString();
                    case "hashCode" -> key.hashCode();
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    default -> defaultReturnValue(method.getReturnType());
                }
        );
    }

    public static Plugin plugin(File dataFolder) {
        return (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "ClasherBid";
                    case "getDataFolder" -> dataFolder;
                    case "getLogger" -> HARNESS_LOGGER;
                    case "getServer" -> ensureServer();
                    case "isEnabled" -> true;
                    case "toString" -> "ClasherBidTestPlugin";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    default -> defaultReturnValue(method.getReturnType());
                }
        );
    }

    public static TestPlayer player(UUID uuid, String name) {
        ensureServer();
        TestPlayer handle = new TestPlayer(uuid, name);
        REGISTERED_PLAYERS.put(uuid, handle);
        NAME_TO_UUID.put(name.toLowerCase(Locale.ROOT), uuid);
        return handle;
    }

    public static void resetPlayers() {
        REGISTERED_PLAYERS.clear();
        NAME_TO_UUID.clear();
        BROADCASTS.clear();
    }

    public static List<Component> broadcasts() {
        synchronized (BROADCASTS) {
            return List.copyOf(BROADCASTS);
        }
    }

    public record SoundCall(Sound sound, float volume, float pitch) {}

    /**
     * Mutable test player wrapper backed by a {@link Player} JDK proxy.
     */
    public static final class TestPlayer {
        private final UUID uuid;
        private final String name;
        private final Set<String> permissions = ConcurrentHashMap.newKeySet();
        private final List<Component> sentMessages = Collections.synchronizedList(new ArrayList<>());
        private final List<SoundCall> playedSounds = Collections.synchronizedList(new ArrayList<>());
        private final Player proxy;
        private final PlayerInventory inventory;
        private volatile boolean online = true;
        private volatile boolean dead = false;
        private volatile boolean op = false;
        private volatile InventoryView openView;

        private TestPlayer(UUID uuid, String name) {
            this.uuid = uuid;
            this.name = name;
            this.proxy = createPlayerProxy(this);
            this.inventory = createPlayerInventoryProxy(this.proxy);
        }

        public Player player() {
            return proxy;
        }

        public UUID uuid() {
            return uuid;
        }

        public String name() {
            return name;
        }

        public PlayerInventory inventory() {
            return inventory;
        }

        public TestPlayer setOnline(boolean online) {
            this.online = online;
            return this;
        }

        public TestPlayer setDead(boolean dead) {
            this.dead = dead;
            return this;
        }

        public TestPlayer setOp(boolean op) {
            this.op = op;
            return this;
        }

        public TestPlayer setPermission(String perm, boolean granted) {
            if (granted) {
                permissions.add(perm);
            } else {
                permissions.remove(perm);
            }
            return this;
        }

        public List<Component> sentMessages() {
            synchronized (sentMessages) {
                return List.copyOf(sentMessages);
            }
        }

        public List<String> sentPlainMessages() {
            synchronized (sentMessages) {
                return sentMessages.stream().map(PLAIN::serialize).toList();
            }
        }

        public void clearMessages() {
            sentMessages.clear();
        }

        public List<SoundCall> playedSounds() {
            synchronized (playedSounds) {
                return List.copyOf(playedSounds);
            }
        }

        public Inventory openTopInventory() {
            InventoryView view = openView;
            return view != null ? view.getTopInventory() : null;
        }

        public InventoryView openView() {
            return openView;
        }
    }

    public static Command command(String name) {
        return new Command(name) {
            @Override
            public boolean execute(CommandSender sender, String commandLabel, String[] args) {
                return true;
            }
        };
    }

    public static TestConsole consoleSender() {
        return new TestConsole();
    }

    public static final class TestConsole {
        private final List<Component> sentMessages = Collections.synchronizedList(new ArrayList<>());
        private final Set<String> permissions = ConcurrentHashMap.newKeySet();
        private volatile boolean op = true;
        private final CommandSender proxy;

        private TestConsole() {
            this.proxy = (CommandSender) Proxy.newProxyInstance(
                    CommandSender.class.getClassLoader(),
                    new Class<?>[]{CommandSender.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getName" -> "CONSOLE";
                        case "isOp" -> op;
                        case "setOp" -> {
                            if (args != null && args.length == 1 && args[0] instanceof Boolean b) op = b;
                            yield null;
                        }
                        case "hasPermission" -> {
                            if (op) yield true;
                            yield args != null && args.length == 1 && args[0] instanceof String s && permissions.contains(s);
                        }
                        case "sendMessage" -> {
                            if (args != null && args.length >= 1) {
                                if (args[0] instanceof Component c) sentMessages.add(c);
                                else if (args[0] instanceof net.kyori.adventure.text.ComponentLike cl) sentMessages.add(cl.asComponent());
                                else if (args[0] instanceof String s) sentMessages.add(Component.text(s));
                            }
                            yield null;
                        }
                        case "getServer" -> ensureServer();
                        case "toString" -> "TestConsole";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> args != null && args.length == 1 && p == args[0];
                        default -> defaultReturnValue(method.getReturnType());
                    }
            );
        }

        public CommandSender sender() { return proxy; }
        public TestConsole setOp(boolean op) { this.op = op; return this; }
        public TestConsole setPermission(String perm, boolean granted) {
            if (granted) permissions.add(perm);
            else permissions.remove(perm);
            return this;
        }
        public List<String> sentPlainMessages() {
            synchronized (sentMessages) {
                return sentMessages.stream().map(PLAIN::serialize).toList();
            }
        }
        public void clearMessages() { sentMessages.clear(); }
    }

    // -------------------------------------------------------------------------
    // Proxy factories
    // -------------------------------------------------------------------------

    private static Server createServerProxy() {
        return (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "ClasherBidTestPaper";
                    case "getVersion" -> "26.2.build.135-stable";
                    case "getBukkitVersion" -> "26.2-R0.1-SNAPSHOT";
                    case "getMinecraftVersion" -> "26.2";
                    case "getLogger" -> HARNESS_LOGGER;
                    case "getItemFactory" -> ITEM_FACTORY;
                    case "getUnsafe" -> UNSAFE_VALUES;
                    case "getPluginManager" -> PLUGIN_MANAGER;
                    case "getScheduler" -> SCHEDULER;
                    case "isPrimaryThread" -> true;
                    case "getPluginsFolder" -> new File("plugins");
                    case "getOnlinePlayers" -> REGISTERED_PLAYERS.values().stream()
                            .filter(tp -> tp.online)
                            .map(TestPlayer::player)
                            .toList();
                    case "getPlayer" -> {
                        if (args != null && args.length == 1) {
                            if (args[0] instanceof UUID id) {
                                TestPlayer tp = REGISTERED_PLAYERS.get(id);
                                yield (tp != null && tp.online) ? tp.player() : null;
                            }
                            if (args[0] instanceof String s) {
                                UUID id = NAME_TO_UUID.get(s.toLowerCase(Locale.ROOT));
                                TestPlayer tp = id != null ? REGISTERED_PLAYERS.get(id) : null;
                                yield (tp != null && tp.online) ? tp.player() : null;
                            }
                        }
                        yield null;
                    }
                    case "getPlayerExact" -> {
                        String s = args != null && args.length == 1 && args[0] instanceof String str ? str : null;
                        if (s == null) yield null;
                        for (TestPlayer tp : REGISTERED_PLAYERS.values()) {
                            if (tp.online && tp.name.equalsIgnoreCase(s)) {
                                yield tp.player();
                            }
                        }
                        yield null;
                    }
                    case "getOfflinePlayerIfCached" -> {
                        String s = args != null && args.length == 1 && args[0] instanceof String str ? str : null;
                        if (s == null) yield null;
                        UUID id = NAME_TO_UUID.get(s.toLowerCase(Locale.ROOT));
                        if (id == null) yield null;
                        TestPlayer tp = REGISTERED_PLAYERS.get(id);
                        yield tp != null ? tp.player() : createOfflinePlayerProxy(id, s);
                    }
                    case "getOfflinePlayer" -> {
                        if (args != null && args.length == 1) {
                            if (args[0] instanceof UUID id) {
                                TestPlayer tp = REGISTERED_PLAYERS.get(id);
                                yield tp != null ? tp.player() : createOfflinePlayerProxy(id, null);
                            }
                            if (args[0] instanceof String s) {
                                UUID id = NAME_TO_UUID.computeIfAbsent(
                                        s.toLowerCase(Locale.ROOT),
                                        k -> UUID.nameUUIDFromBytes(("OfflinePlayer:" + s).getBytes())
                                );
                                TestPlayer tp = REGISTERED_PLAYERS.get(id);
                                yield tp != null ? tp.player() : createOfflinePlayerProxy(id, s);
                            }
                        }
                        yield null;
                    }
                    case "getOfflinePlayers" -> REGISTERED_PLAYERS.values().stream()
                            .map(tp -> (OfflinePlayer) tp.player())
                            .toArray(OfflinePlayer[]::new);
                    case "createInventory" -> {
                        InventoryHolder holder = args != null && args.length >= 1 ? (InventoryHolder) args[0] : null;
                        if (args != null && args.length >= 2 && args[1] instanceof Integer size) {
                            yield createInventoryProxy(holder, size, false, null);
                        }
                        if (args != null && args.length >= 2 && args[1] instanceof InventoryType type) {
                            yield createInventoryProxy(holder, type.getDefaultSize(), type == InventoryType.PLAYER, type);
                        }
                        yield createInventoryProxy(holder, 27, false, null);
                    }
                    case "broadcast" -> {
                        if (args != null && args.length >= 1 && args[0] instanceof Component c) {
                            BROADCASTS.add(c);
                            yield REGISTERED_PLAYERS.size();
                        }
                        yield 0;
                    }
                    case "toString" -> "PaperTestHarnessServer";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    default -> defaultReturnValue(method.getReturnType());
                }
        );
    }

    private static OfflinePlayer createOfflinePlayerProxy(UUID uuid, String name) {
        return (OfflinePlayer) Proxy.newProxyInstance(
                OfflinePlayer.class.getClassLoader(),
                new Class<?>[]{OfflinePlayer.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "getName" -> name;
                    case "isOnline" -> false;
                    case "hasPlayedBefore" -> name != null;
                    case "getPlayer" -> null;
                    case "toString" -> "OfflinePlayer[" + uuid + "," + name + "]";
                    case "hashCode" -> uuid.hashCode();
                    case "equals" -> args != null && args.length == 1
                            && args[0] instanceof OfflinePlayer other && uuid.equals(other.getUniqueId());
                    default -> defaultReturnValue(method.getReturnType());
                }
        );
    }

    private static Player createPlayerProxy(TestPlayer state) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> state.uuid;
                    case "getName" -> state.name;
                    case "isOnline" -> state.online;
                    case "isDead" -> state.dead;
                    case "isOp" -> state.op;
                    case "setOp" -> {
                        if (args != null && args.length == 1 && args[0] instanceof Boolean b) {
                            state.op = b;
                        }
                        yield null;
                    }
                    case "hasPermission" -> {
                        if (state.op) yield true;
                        if (args != null && args.length == 1 && args[0] instanceof String perm) {
                            yield state.permissions.contains(perm) || "clasherbid.bid".equals(perm);
                        }
                        yield false;
                    }
                    case "getInventory" -> state.inventory;
                    case "getOpenInventory" -> {
                        if (state.openView == null) {
                                state.openView = createInventoryViewProxy(
                                        (Player) proxy,
                                        createInventoryProxy(null, 27, false, null),
                                        state.inventory,
                                        Component.empty()
                                );
                        }
                        yield state.openView;
                    }
                    case "openInventory" -> {
                        if (args != null && args.length == 1) {
                            if (args[0] instanceof Inventory inv) {
                                InventoryView view = createInventoryViewProxy((Player) proxy, inv, state.inventory, Component.empty());
                                state.openView = view;
                                yield view;
                            }
                            if (args[0] instanceof InventoryView view) {
                                state.openView = view;
                                yield view;
                            }
                        }
                        yield null;
                    }
                    case "closeInventory" -> {
                        state.openView = null;
                        yield null;
                    }
                    case "sendMessage" -> {
                        if (args != null && args.length >= 1) {
                            if (args[0] instanceof Component c) {
                                state.sentMessages.add(c);
                            } else if (args[0] instanceof net.kyori.adventure.text.ComponentLike cl) {
                                state.sentMessages.add(cl.asComponent());
                            } else if (args[0] instanceof String s) {
                                state.sentMessages.add(Component.text(s));
                            }
                        }
                        yield null;
                    }
                    case "playSound" -> {
                        if (args != null && args.length >= 4 && args[1] instanceof Sound s) {
                            float vol = ((Number) args[args.length - 2]).floatValue();
                            float pitch = ((Number) args[args.length - 1]).floatValue();
                            state.playedSounds.add(new SoundCall(s, vol, pitch));
                        }
                        yield null;
                    }
                    case "getLocation" -> new Location(null, 0.0, 64.0, 0.0);
                    case "toString" -> "TestPlayer[" + state.name + "]";
                    case "hashCode" -> state.uuid.hashCode();
                    case "equals" -> args != null && args.length == 1
                            && args[0] instanceof OfflinePlayer other && state.uuid.equals(other.getUniqueId());
                    default -> defaultReturnValue(method.getReturnType());
                }
        );
    }

    private static InventoryView createInventoryViewProxy(
            HumanEntity player,
            Inventory top,
            Inventory bottom,
            Component title
    ) {
        return (InventoryView) Proxy.newProxyInstance(
                InventoryView.class.getClassLoader(),
                new Class<?>[]{InventoryView.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getTopInventory" -> top;
                    case "getBottomInventory" -> bottom;
                    case "getPlayer" -> player;
                    case "getType" -> top.getType();
                    case "title" -> title != null ? title : Component.empty();
                    case "getTitle", "getOriginalTitle" -> title != null ? PLAIN.serialize(title) : "";
                    case "getInventory" -> {
                        int rawSlot = ((Number) args[0]).intValue();
                        if (rawSlot < 0 || rawSlot >= top.getSize() + bottom.getSize()) yield null;
                        yield rawSlot < top.getSize() ? top : bottom;
                    }
                    case "convertSlot" -> {
                        int rawSlot = ((Number) args[0]).intValue();
                        yield rawSlot < top.getSize() ? rawSlot : rawSlot - top.getSize();
                    }
                    case "getItem" -> {
                        int rawSlot = ((Number) args[0]).intValue();
                        if (rawSlot < 0 || rawSlot >= top.getSize() + bottom.getSize()) yield null;
                        yield rawSlot < top.getSize()
                                ? top.getItem(rawSlot)
                                : bottom.getItem(rawSlot - top.getSize());
                    }
                    case "setItem" -> {
                        int rawSlot = ((Number) args[0]).intValue();
                        ItemStack stack = (ItemStack) args[1];
                        if (rawSlot >= 0 && rawSlot < top.getSize()) {
                            top.setItem(rawSlot, stack);
                        } else if (rawSlot >= top.getSize() && rawSlot < top.getSize() + bottom.getSize()) {
                            bottom.setItem(rawSlot - top.getSize(), stack);
                        }
                        yield null;
                    }
                    case "countSlots" -> top.getSize() + bottom.getSize();
                    case "close" -> {
                        player.closeInventory();
                        yield null;
                    }
                    case "toString" -> "TestInventoryView";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    default -> defaultReturnValue(method.getReturnType());
                }
        );
    }

    private static Inventory createInventoryProxy(InventoryHolder holder, int size, boolean playerInv, InventoryType explicitType) {
        InventoryState state = new InventoryState(holder, size, playerInv, explicitType);
        return (Inventory) Proxy.newProxyInstance(
                Inventory.class.getClassLoader(),
                new Class<?>[]{Inventory.class},
                new InventoryInvocationHandler(state)
        );
    }

    private static PlayerInventory createPlayerInventoryProxy(Player holder) {
        InventoryState state = new InventoryState(holder, 41, true, null);
        return (PlayerInventory) Proxy.newProxyInstance(
                PlayerInventory.class.getClassLoader(),
                new Class<?>[]{PlayerInventory.class},
                new InventoryInvocationHandler(state)
        );
    }

    private static final class InventoryState {
        final InventoryHolder holder;
        final ItemStack[] contents;
        final boolean playerInv;
        final InventoryType explicitType;
        int maxStackSize = 64;
        int heldSlot = 0;

        InventoryState(InventoryHolder holder, int size, boolean playerInv, InventoryType explicitType) {
            this.holder = holder;
            this.contents = new ItemStack[Math.max(0, size)];
            this.playerInv = playerInv;
            this.explicitType = explicitType;
        }

        InventoryType resolvedType() {
            if (explicitType != null) return explicitType;
            return playerInv ? InventoryType.PLAYER : InventoryType.CHEST;
        }
    }

    private static final class InventoryInvocationHandler implements InvocationHandler {
        private final InventoryState state;

        InventoryInvocationHandler(InventoryState state) {
            this.state = state;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            return switch (method.getName()) {
                case "getSize" -> state.contents.length;
                case "getMaxStackSize" -> state.maxStackSize;
                case "setMaxStackSize" -> {
                    state.maxStackSize = ((Number) args[0]).intValue();
                    yield null;
                }
                case "getType" -> state.resolvedType();
                case "getHolder" -> state.holder;
                case "getItem" -> {
                    if (args != null && args.length == 1 && args[0] instanceof Integer slot) {
                        yield (slot >= 0 && slot < state.contents.length) ? state.contents[slot] : null;
                    }
                    yield null;
                }
                case "setItem" -> {
                    if (args != null && args.length == 2 && args[0] instanceof Integer slot) {
                        if (slot >= 0 && slot < state.contents.length) {
                            ItemStack item = (ItemStack) args[1];
                            state.contents[slot] = (item == null || isAirMaterial(item.getType()) || item.getAmount() <= 0)
                                    ? null
                                    : item.clone();
                        }
                    }
                    yield null;
                }
                case "getContents" -> cloneArray(state.contents, 0, state.contents.length);
                case "setContents" -> {
                    ItemStack[] incoming = (ItemStack[]) args[0];
                    Arrays.fill(state.contents, null);
                    if (incoming != null) {
                        for (int i = 0; i < Math.min(state.contents.length, incoming.length); i++) {
                            ItemStack item = incoming[i];
                            state.contents[i] = (item == null || isAirMaterial(item.getType()) || item.getAmount() <= 0)
                                    ? null
                                    : item.clone();
                        }
                    }
                    yield null;
                }
                case "getStorageContents" -> {
                    int storageLen = state.playerInv
                            ? Math.min(36, state.contents.length)
                            : state.contents.length;
                    yield cloneArray(state.contents, 0, storageLen);
                }
                case "setStorageContents" -> {
                    int storageLen = state.playerInv
                            ? Math.min(36, state.contents.length)
                            : state.contents.length;
                    ItemStack[] incoming = (ItemStack[]) args[0];
                    for (int i = 0; i < storageLen; i++) {
                        ItemStack item = (incoming != null && i < incoming.length) ? incoming[i] : null;
                        state.contents[i] = (item == null || isAirMaterial(item.getType()) || item.getAmount() <= 0)
                                ? null
                                : item.clone();
                    }
                    yield null;
                }
                case "clear" -> {
                    if (args != null && args.length == 1 && args[0] instanceof Integer slot) {
                        if (slot >= 0 && slot < state.contents.length) {
                            state.contents[slot] = null;
                        }
                    } else {
                        Arrays.fill(state.contents, null);
                    }
                    yield null;
                }
                case "firstEmpty" -> {
                    int limit = state.playerInv
                            ? Math.min(36, state.contents.length)
                            : state.contents.length;
                    for (int i = 0; i < limit; i++) {
                        if (state.contents[i] == null || isAirMaterial(state.contents[i].getType())) {
                            yield i;
                        }
                    }
                    yield -1;
                }
                case "isEmpty" -> {
                    for (ItemStack item : state.contents) {
                        if (item != null && !isAirMaterial(item.getType()) && item.getAmount() > 0) {
                            yield false;
                        }
                    }
                    yield true;
                }
                case "addItem" -> addItems((ItemStack[]) args[0]);
                case "contains" -> containsItem(args);
                case "getViewers" -> List.of();
                case "iterator" -> Arrays.asList(cloneArray(state.contents, 0, state.contents.length)).listIterator();
                // PlayerInventory methods:
                case "getHeldItemSlot" -> state.heldSlot;
                case "setHeldItemSlot" -> {
                    state.heldSlot = Math.max(0, Math.min(8, ((Number) args[0]).intValue()));
                    yield null;
                }
                case "getItemInMainHand", "getItemInHand" -> state.contents[state.heldSlot] != null
                        ? state.contents[state.heldSlot]
                        : itemStack(Material.AIR, 0);
                case "setItemInMainHand", "setItemInHand" -> {
                    ItemStack item = (ItemStack) args[0];
                    state.contents[state.heldSlot] = (item == null || isAirMaterial(item.getType()) || item.getAmount() <= 0)
                            ? null
                            : item.clone();
                    yield null;
                }
                case "getItemInOffHand" -> (state.contents.length > 40 && state.contents[40] != null)
                        ? state.contents[40]
                        : itemStack(Material.AIR, 0);
                case "setItemInOffHand" -> {
                    if (state.contents.length > 40) {
                        ItemStack item = (ItemStack) args[0];
                        state.contents[40] = (item == null || isAirMaterial(item.getType()) || item.getAmount() <= 0)
                                ? null
                                : item.clone();
                    }
                    yield null;
                }
                case "getArmorContents" -> state.contents.length >= 40
                        ? cloneArray(state.contents, 36, 40)
                        : new ItemStack[4];
                case "getExtraContents" -> state.contents.length >= 41
                        ? cloneArray(state.contents, 40, 41)
                        : new ItemStack[1];
                case "toString" -> "TestInventory[" + state.playerInv + "," + state.contents.length + "]";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                default -> defaultReturnValue(method.getReturnType());
            };
        }

        private HashMap<Integer, ItemStack> addItems(ItemStack... items) {
            HashMap<Integer, ItemStack> leftovers = new HashMap<>();
            if (items == null) return leftovers;
            int limit = state.playerInv
                    ? Math.min(36, state.contents.length)
                    : state.contents.length;

            for (int idx = 0; idx < items.length; idx++) {
                ItemStack raw = items[idx];
                if (raw == null || isAirMaterial(raw.getType()) || raw.getAmount() <= 0) continue;
                ItemStack remaining = raw.clone();
                int maxStack = Math.min(state.maxStackSize, Math.max(1, remaining.getMaxStackSize()));

                // Stack into existing partial stacks first.
                for (int slot = 0; slot < limit && remaining.getAmount() > 0; slot++) {
                    ItemStack existing = state.contents[slot];
                    if (existing != null && existing.isSimilar(remaining) && existing.getAmount() < maxStack) {
                        int canAdd = Math.min(remaining.getAmount(), maxStack - existing.getAmount());
                        existing.setAmount(existing.getAmount() + canAdd);
                        remaining.setAmount(remaining.getAmount() - canAdd);
                    }
                }
                // Fill empty slots next.
                for (int slot = 0; slot < limit && remaining.getAmount() > 0; slot++) {
                    if (state.contents[slot] == null || isAirMaterial(state.contents[slot].getType())) {
                        int put = Math.min(remaining.getAmount(), maxStack);
                        ItemStack placed = remaining.clone();
                        placed.setAmount(put);
                        state.contents[slot] = placed;
                        remaining.setAmount(remaining.getAmount() - put);
                    }
                }
                if (remaining.getAmount() > 0) {
                    leftovers.put(idx, remaining);
                }
            }
            return leftovers;
        }

        private boolean containsItem(Object[] args) {
            if (args == null || args.length == 0) return false;
            if (args[0] instanceof Material mat) {
                int needed = args.length >= 2 && args[1] instanceof Integer n ? n : 1;
                int found = 0;
                for (ItemStack item : state.contents) {
                    if (item != null && item.getType() == mat) {
                        found += item.getAmount();
                    }
                }
                return found >= needed;
            }
            if (args[0] instanceof ItemStack target) {
                int needed = args.length >= 2 && args[1] instanceof Integer n ? n : 1;
                int found = 0;
                for (ItemStack item : state.contents) {
                    if (item != null && item.isSimilar(target)) {
                        found += item.getAmount();
                    }
                }
                return found >= needed;
            }
            return false;
        }

        private static ItemStack[] cloneArray(ItemStack[] src, int from, int to) {
            ItemStack[] out = new ItemStack[Math.max(0, to - from)];
            for (int i = from; i < to; i++) {
                out[i - from] = src[i] == null ? null : src[i].clone();
            }
            return out;
        }
    }

    // -------------------------------------------------------------------------
    // ItemFactory, UnsafeValues, ItemMeta, PersistentDataContainer, ItemStack
    // -------------------------------------------------------------------------

    private static ItemFactory createItemFactoryProxy() {
        return (ItemFactory) Proxy.newProxyInstance(
                ItemFactory.class.getClassLoader(),
                new Class<?>[]{ItemFactory.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getItemMeta" -> {
                        Material mat = args != null && args.length == 1 && args[0] instanceof Material m ? m : Material.STONE;
                        if (isAirMaterial(mat)) yield null;
                        yield createItemMetaProxy(new MetaState());
                    }
                    case "isApplicable" -> args != null && args.length >= 1 && args[0] != null;
                    case "equals" -> {
                        if (args != null && args.length == 1) yield proxy == args[0];
                        if (args == null || args.length != 2) yield false;
                        ItemMeta m1 = (ItemMeta) args[0];
                        ItemMeta m2 = (ItemMeta) args[1];
                        if (m1 == m2) yield true;
                        if (m1 == null || m2 == null) yield false;
                        yield m1.equals(m2);
                    }
                    case "asMetaFor" -> args != null && args.length >= 1 && args[0] instanceof ItemMeta m ? m.clone() : null;
                    case "displayName" -> {
                        if (args != null && args.length == 1 && args[0] instanceof ItemStack stack) {
                            yield stack.displayName();
                        }
                        yield Component.empty();
                    }
                    case "ensureServerConversions" -> args != null && args.length == 1 ? args[0] : null;
                    case "toString" -> "PaperTestHarnessItemFactory";
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> defaultReturnValue(method.getReturnType());
                }
        );
    }

    @SuppressWarnings("unchecked")
    private static UnsafeValues createUnsafeValuesProxy() {
        return (UnsafeValues) Proxy.newProxyInstance(
                UnsafeValues.class.getClassLoader(),
                new Class<?>[]{UnsafeValues.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDataVersion" -> 4325;
                    case "getProtocolVersion" -> 770;
                    case "isSupportedApiVersion" -> true;
                    case "fromLegacy" -> {
                        if (args != null && args.length >= 1 && args[0] instanceof Material m) yield m;
                        yield Material.STONE;
                    }
                    case "getMaterial" -> {
                        String name = args != null && args.length >= 1 && args[0] instanceof String s ? s : "STONE";
                        Material m = Material.matchMaterial(name);
                        yield m != null ? m : Material.STONE;
                    }
                    case "deserializeStack" -> {
                        Map<String, Object> map = (Map<String, Object>) args[0];
                        yield deserializeFakeStack(map);
                    }
                    case "toString" -> "PaperTestHarnessUnsafeValues";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    default -> defaultReturnValue(method.getReturnType());
                }
        );
    }

    private static final class MetaState {
        Component displayName;
        List<Component> lore;
        final Map<Enchantment, Integer> enchants = new LinkedHashMap<>();
        final EnumSet<ItemFlag> flags = EnumSet.noneOf(ItemFlag.class);
        boolean hideTooltip;
        final Map<NamespacedKey, Object> pdcEntries = new LinkedHashMap<>();

        MetaState copy() {
            MetaState copy = new MetaState();
            copy.displayName = this.displayName;
            copy.lore = this.lore == null ? null : new ArrayList<>(this.lore);
            copy.enchants.putAll(this.enchants);
            copy.flags.addAll(this.flags);
            copy.hideTooltip = this.hideTooltip;
            copy.pdcEntries.putAll(this.pdcEntries);
            return copy;
        }

        boolean isEmpty() {
            return displayName == null
                    && (lore == null || lore.isEmpty())
                    && enchants.isEmpty()
                    && flags.isEmpty()
                    && !hideTooltip
                    && pdcEntries.isEmpty();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof MetaState other)) return false;
            return hideTooltip == other.hideTooltip
                    && Objects.equals(displayName, other.displayName)
                    && Objects.equals(lore, other.lore)
                    && Objects.equals(enchants, other.enchants)
                    && Objects.equals(flags, other.flags)
                    && Objects.equals(pdcEntries, other.pdcEntries);
        }

        @Override
        public int hashCode() {
            return Objects.hash(displayName, lore, enchants, flags, hideTooltip, pdcEntries);
        }
    }

    private static ItemMeta createItemMetaProxy(MetaState state) {
        PersistentDataContainer pdcProxy = createPdcProxy(state.pdcEntries);
        return (ItemMeta) Proxy.newProxyInstance(
                ItemMeta.class.getClassLoader(),
                new Class<?>[]{ItemMeta.class},
                new InvocationHandler() {
                    @Override
                    @SuppressWarnings("unchecked")
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        return switch (method.getName()) {
                            case "hasDisplayName", "hasCustomName" -> state.displayName != null;
                            case "displayName", "customName" -> {
                                if (args != null && args.length == 1) {
                                    state.displayName = (Component) args[0];
                                    yield null;
                                }
                                yield state.displayName;
                            }
                            case "getDisplayName", "getItemName" -> state.displayName != null
                                    ? PLAIN.serialize(state.displayName)
                                    : "";
                            case "setDisplayName", "setItemName" -> {
                                String text = args != null && args.length == 1 ? (String) args[0] : null;
                                state.displayName = text == null ? null : Component.text(text);
                                yield null;
                            }
                            case "hasItemName" -> state.displayName != null;
                            case "itemName" -> {
                                if (args != null && args.length == 1) {
                                    state.displayName = (Component) args[0];
                                    yield null;
                                }
                                yield state.displayName;
                            }
                            case "hasLore" -> state.lore != null && !state.lore.isEmpty();
                            case "lore" -> {
                                if (args != null && args.length == 1) {
                                    List<? extends Component> incoming = (List<? extends Component>) args[0];
                                    state.lore = incoming == null ? null : new ArrayList<>(incoming);
                                    yield null;
                                }
                                yield state.lore == null ? null : new ArrayList<>(state.lore);
                            }
                            case "getLore" -> state.lore == null
                                    ? null
                                    : state.lore.stream().map(PLAIN::serialize).toList();
                            case "setLore" -> {
                                List<String> incoming = (List<String>) args[0];
                                state.lore = incoming == null
                                        ? null
                                        : incoming.stream().map(Component::text).map(c -> (Component) c).toList();
                                yield null;
                            }
                            case "hasEnchants" -> !state.enchants.isEmpty();
                            case "hasEnchant" -> args != null && args.length == 1
                                    && state.enchants.containsKey((Enchantment) args[0]);
                            case "getEnchantLevel" -> args != null && args.length == 1
                                    ? state.enchants.getOrDefault((Enchantment) args[0], 0)
                                    : 0;
                            case "getEnchants" -> Map.copyOf(state.enchants);
                            case "addEnchant" -> {
                                Enchantment ench = (Enchantment) args[0];
                                int level = ((Number) args[1]).intValue();
                                if (ench != null) {
                                    state.enchants.put(ench, level);
                                    yield true;
                                }
                                yield false;
                            }
                            case "removeEnchant" -> state.enchants.remove((Enchantment) args[0]) != null;
                            case "removeEnchantments" -> {
                                state.enchants.clear();
                                yield null;
                            }
                            case "addItemFlags" -> {
                                if (args != null && args.length == 1 && args[0] instanceof ItemFlag[] arr) {
                                    for (ItemFlag flag : arr) {
                                        if (flag != null) state.flags.add(flag);
                                    }
                                }
                                yield null;
                            }
                            case "removeItemFlags" -> {
                                if (args != null && args.length == 1 && args[0] instanceof ItemFlag[] arr) {
                                    for (ItemFlag flag : arr) {
                                        if (flag != null) state.flags.remove(flag);
                                    }
                                }
                                yield null;
                            }
                            case "getItemFlags" -> state.flags.isEmpty() ? Set.of() : EnumSet.copyOf(state.flags);
                            case "hasItemFlag" -> args != null && args.length == 1 && args[0] instanceof ItemFlag f
                                    && state.flags.contains(f);
                            case "isHideTooltip" -> state.hideTooltip;
                            case "setHideTooltip" -> {
                                state.hideTooltip = Boolean.TRUE.equals(args[0]);
                                yield null;
                            }
                            case "getPersistentDataContainer" -> pdcProxy;
                            case "clone" -> createItemMetaProxy(state.copy());
                            case "serialize" -> serializeMeta(state);
                            case "equals" -> {
                                if (args == null || args.length != 1) yield false;
                                if (proxy == args[0]) yield true;
                                if (!(args[0] instanceof ItemMeta other)) yield false;
                                yield Objects.equals(state.displayName, other.displayName())
                                        && Objects.equals(state.lore, other.lore())
                                        && Objects.equals(state.enchants, other.getEnchants())
                                        && Objects.equals(state.flags, other.getItemFlags())
                                        && state.hideTooltip == other.isHideTooltip()
                                        && pdcEquals(pdcProxy, other.getPersistentDataContainer());
                            }
                            case "hashCode" -> state.hashCode();
                            case "toString" -> "TestItemMeta[" + state.displayName + "]";
                            default -> defaultReturnValue(method.getReturnType());
                        };
                    }
                }
        );
    }

    private static boolean pdcEquals(PersistentDataContainer a, PersistentDataContainer b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (!Objects.equals(a.getKeys(), b.getKeys())) return false;
        for (NamespacedKey key : a.getKeys()) {
            Object va = readAnyPdcValue(a, key);
            Object vb = readAnyPdcValue(b, key);
            if (!Objects.deepEquals(va, vb)) return false;
        }
        return true;
    }

    private static Object readAnyPdcValue(PersistentDataContainerView pdc, NamespacedKey key) {
        for (PersistentDataType<?, ?> type : List.of(
                PersistentDataType.STRING,
                PersistentDataType.DOUBLE,
                PersistentDataType.LONG,
                PersistentDataType.INTEGER,
                PersistentDataType.FLOAT,
                PersistentDataType.SHORT,
                PersistentDataType.BYTE,
                PersistentDataType.BOOLEAN,
                PersistentDataType.BYTE_ARRAY,
                PersistentDataType.INTEGER_ARRAY,
                PersistentDataType.LONG_ARRAY
        )) {
            if (pdc.has(key, type)) {
                return pdc.get(key, type);
            }
        }
        return null;
    }

    private static PersistentDataContainer createPdcProxy(Map<NamespacedKey, Object> backing) {
        PersistentDataAdapterContext ctx = (PersistentDataAdapterContext) Proxy.newProxyInstance(
                PersistentDataAdapterContext.class.getClassLoader(),
                new Class<?>[]{PersistentDataAdapterContext.class},
                (proxy, method, args) -> {
                    if ("newPersistentDataContainer".equals(method.getName())) {
                        return createPdcProxy(new LinkedHashMap<>());
                    }
                    return defaultReturnValue(method.getReturnType());
                }
        );
        return (PersistentDataContainer) Proxy.newProxyInstance(
                PersistentDataContainer.class.getClassLoader(),
                new Class<?>[]{PersistentDataContainer.class},
                new InvocationHandler() {
                    @Override
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        return switch (method.getName()) {
                            case "set" -> {
                                NamespacedKey k = (NamespacedKey) args[0];
                                PersistentDataType type = (PersistentDataType) args[1];
                                Object value = args[2];
                                if (k != null && type != null && value != null) {
                                    backing.put(k, type.toPrimitive(value, ctx));
                                }
                                yield null;
                            }
                            case "remove" -> {
                                if (args != null && args.length == 1 && args[0] instanceof NamespacedKey k) {
                                    backing.remove(k);
                                }
                                yield null;
                            }
                            case "has" -> {
                                NamespacedKey k = (NamespacedKey) args[0];
                                if (k == null) yield false;
                                if (args.length == 1) yield backing.containsKey(k);
                                PersistentDataType type = (PersistentDataType) args[1];
                                Object raw = backing.get(k);
                                yield raw != null && type != null && type.getPrimitiveType().isInstance(raw);
                            }
                            case "get" -> {
                                NamespacedKey k = (NamespacedKey) args[0];
                                PersistentDataType type = (PersistentDataType) args[1];
                                Object raw = backing.get(k);
                                if (raw == null || type == null || !type.getPrimitiveType().isInstance(raw)) {
                                    yield null;
                                }
                                yield type.fromPrimitive(type.getPrimitiveType().cast(raw), ctx);
                            }
                            case "getOrDefault" -> {
                                NamespacedKey k = (NamespacedKey) args[0];
                                PersistentDataType type = (PersistentDataType) args[1];
                                Object def = args[2];
                                Object raw = backing.get(k);
                                if (raw == null || type == null || !type.getPrimitiveType().isInstance(raw)) {
                                    yield def;
                                }
                                yield type.fromPrimitive(type.getPrimitiveType().cast(raw), ctx);
                            }
                            case "getKeys" -> Set.copyOf(backing.keySet());
                            case "isEmpty" -> backing.isEmpty();
                            case "getSize" -> backing.size();
                            case "getAdapterContext" -> ctx;
                            case "copyTo" -> {
                                PersistentDataContainer target = (PersistentDataContainer) args[0];
                                boolean replace = Boolean.TRUE.equals(args[1]);
                                for (Map.Entry<NamespacedKey, Object> e : backing.entrySet()) {
                                    if (!replace && target.has(e.getKey())) continue;
                                    copyRawPdcEntry(target, e.getKey(), e.getValue());
                                }
                                yield null;
                            }
                            case "equals" -> args != null && args.length == 1
                                    && args[0] instanceof PersistentDataContainer other
                                    && pdcEquals((PersistentDataContainer) proxy, other);
                            case "hashCode" -> backing.hashCode();
                            case "toString" -> "TestPDC" + backing;
                            default -> defaultReturnValue(method.getReturnType());
                        };
                    }
                }
        );
    }

    private static void copyRawPdcEntry(PersistentDataContainer target, NamespacedKey key, Object raw) {
        switch (raw) {
            case String s -> target.set(key, PersistentDataType.STRING, s);
            case Double d -> target.set(key, PersistentDataType.DOUBLE, d);
            case Long l -> target.set(key, PersistentDataType.LONG, l);
            case Integer i -> target.set(key, PersistentDataType.INTEGER, i);
            case Float f -> target.set(key, PersistentDataType.FLOAT, f);
            case Short sh -> target.set(key, PersistentDataType.SHORT, sh);
            case Byte b -> target.set(key, PersistentDataType.BYTE, b);
            case byte[] ba -> target.set(key, PersistentDataType.BYTE_ARRAY, ba);
            case int[] ia -> target.set(key, PersistentDataType.INTEGER_ARRAY, ia);
            case long[] la -> target.set(key, PersistentDataType.LONG_ARRAY, la);
            default -> {
                // Ignore unsupported custom types in lightweight test harness.
            }
        }
    }

    private static Map<String, Object> serializeMeta(MetaState state) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (state.displayName != null) {
            out.put("displayName", MINI.serialize(state.displayName));
        }
        if (state.lore != null) {
            out.put("lore", state.lore.stream().map(MINI::serialize).toList());
        }
        if (state.hideTooltip) {
            out.put("hideTooltip", true);
        }
        if (!state.flags.isEmpty()) {
            out.put("flags", state.flags.stream().map(ItemFlag::name).toList());
        }
        if (!state.pdcEntries.isEmpty()) {
            Map<String, Object> pdc = new LinkedHashMap<>();
            for (Map.Entry<NamespacedKey, Object> e : state.pdcEntries.entrySet()) {
                pdc.put(e.getKey().asString(), e.getValue());
            }
            out.put("pdc", pdc);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static ItemStack deserializeFakeStack(Map<String, Object> map) {
        String typeName = map.get("type") instanceof String s ? s : "STONE";
        Material mat = Material.matchMaterial(typeName);
        if (mat == null) mat = Material.STONE;
        int amount = map.get("amount") instanceof Number n ? n.intValue() : 1;
        FakeItemStack stack = new FakeItemStack(mat, amount, null);
        if (map.get("meta") instanceof Map<?, ?> rawMeta) {
            ItemMeta meta = createItemMetaProxy(new MetaState());
            Object display = rawMeta.get("displayName");
            if (display instanceof String ds) {
                meta.displayName(MINI.deserialize(ds));
            }
            Object loreObj = rawMeta.get("lore");
            if (loreObj instanceof List<?> rawLore) {
                List<Component> lore = new ArrayList<>();
                for (Object line : rawLore) {
                    if (line instanceof String ls) {
                        lore.add(MINI.deserialize(ls));
                    }
                }
                meta.lore(lore);
            }
            if (Boolean.TRUE.equals(rawMeta.get("hideTooltip"))) {
                meta.setHideTooltip(true);
            }
            Object flagsObj = rawMeta.get("flags");
            if (flagsObj instanceof List<?> rawFlags) {
                for (Object f : rawFlags) {
                    if (f instanceof String fs) {
                        try {
                            meta.addItemFlags(ItemFlag.valueOf(fs));
                        } catch (IllegalArgumentException ignored) {
                            // Ignore unknown flags.
                        }
                    }
                }
            }
            Object pdcObj = rawMeta.get("pdc");
            if (pdcObj instanceof Map<?, ?> rawPdc) {
                PersistentDataContainer pdc = meta.getPersistentDataContainer();
                for (Map.Entry<?, ?> entry : rawPdc.entrySet()) {
                    if (entry.getKey() instanceof String ks) {
                        NamespacedKey nk = NamespacedKey.fromString(ks);
                        if (nk != null) {
                            copyRawPdcEntry(pdc, nk, entry.getValue());
                        }
                    }
                }
            }
            stack.setItemMeta(meta);
        }
        return stack;
    }

    /**
     * Standalone {@link ItemStack} subclass that operates without CraftBukkit internals
     * and delegates YAML deserialization to {@link ItemStack#deserialize(Map)}.
     */
    @DelegateDeserialization(ItemStack.class)
    public static final class FakeItemStack extends ItemStack {
        private Material type;
        private int amount;
        private ItemMeta meta;

        public FakeItemStack(Material type, int amount, ItemMeta meta) {
            super();
            this.type = type == null ? Material.AIR : type;
            this.amount = isAirMaterial(this.type) ? 0 : Math.max(0, amount);
            this.meta = meta == null ? null : meta.clone();
        }

        @Override
        public Material getType() {
            return type;
        }

        @Override
        public void setType(Material type) {
            this.type = type == null ? Material.AIR : type;
            if (isAirMaterial(this.type)) {
                this.amount = 0;
                this.meta = null;
            }
        }

        @Override
        public ItemStack withType(Material type) {
            return new FakeItemStack(type, amount, meta);
        }

        @Override
        public int getAmount() {
            return amount;
        }

        @Override
        public void setAmount(int amount) {
            this.amount = Math.max(0, amount);
        }

        @Override
        public int getMaxStackSize() {
            return defaultMaxStackSize(type);
        }

        @Override
        public boolean isEmpty() {
            return isAirMaterial(type) || amount <= 0;
        }

        @Override
        public boolean hasItemMeta() {
            if (meta == null) return false;
            return !meta.equals(createItemMetaProxy(new MetaState()));
        }

        @Override
        public ItemMeta getItemMeta() {
            if (isAirMaterial(type)) return null;
            return meta == null ? ITEM_FACTORY.getItemMeta(type) : meta.clone();
        }

        @Override
        public boolean setItemMeta(ItemMeta itemMeta) {
            if (isAirMaterial(type)) return false;
            this.meta = itemMeta == null ? null : itemMeta.clone();
            return true;
        }

        @Override
        public boolean editMeta(java.util.function.Consumer<? super ItemMeta> consumer) {
            if (isAirMaterial(type) || consumer == null) return false;
            ItemMeta m = getItemMeta();
            consumer.accept(m);
            return setItemMeta(m);
        }

        @Override
        public <M extends ItemMeta> boolean editMeta(Class<M> metaClass, java.util.function.Consumer<? super M> consumer) {
            if (isAirMaterial(type) || metaClass == null || consumer == null) return false;
            ItemMeta m = getItemMeta();
            if (!metaClass.isInstance(m)) return false;
            consumer.accept(metaClass.cast(m));
            return setItemMeta(m);
        }

        @Override
        public ItemStack clone() {
            return new FakeItemStack(type, amount, meta);
        }

        @Override
        public boolean isSimilar(ItemStack stack) {
            if (stack == null) return false;
            if (stack == this) return true;
            if (type != stack.getType()) return false;
            boolean hasMine = hasItemMeta();
            boolean hasTheirs = stack.hasItemMeta();
            if (!hasMine && !hasTheirs) return true;
            if (hasMine != hasTheirs) return false;
            return ITEM_FACTORY.equals(getItemMeta(), stack.getItemMeta());
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof ItemStack other)) return false;
            return amount == other.getAmount() && isSimilar(other);
        }

        @Override
        public int hashCode() {
            return Objects.hash(type, amount, hasItemMeta() ? meta : null);
        }

        @Override
        public Component displayName() {
            if (meta != null && meta.hasDisplayName()) {
                Component dn = meta.displayName();
                if (dn != null) return dn;
            }
            return Component.text(type.name());
        }

        @Override
        public Component effectiveName() {
            return displayName();
        }

        @Override
        public List<Component> lore() {
            return meta != null ? meta.lore() : null;
        }

        @Override
        public void lore(List<? extends Component> lore) {
            editMeta(m -> m.lore(lore));
        }

        @Override
        public List<String> getLore() {
            return meta != null ? meta.getLore() : null;
        }

        @Override
        public void setLore(List<String> lore) {
            editMeta(m -> m.setLore(lore));
        }

        @Override
        public void addEnchantment(Enchantment ench, int level) {
            editMeta(m -> m.addEnchant(ench, level, false));
        }

        @Override
        public void addUnsafeEnchantment(Enchantment ench, int level) {
            editMeta(m -> m.addEnchant(ench, level, true));
        }

        @Override
        public void addEnchantments(Map<Enchantment, Integer> enchantments) {
            if (enchantments == null) return;
            editMeta(m -> enchantments.forEach((e, l) -> m.addEnchant(e, l, false)));
        }

        @Override
        public void addUnsafeEnchantments(Map<Enchantment, Integer> enchantments) {
            if (enchantments == null) return;
            editMeta(m -> enchantments.forEach((e, l) -> m.addEnchant(e, l, true)));
        }

        @Override
        public boolean containsEnchantment(Enchantment ench) {
            return meta != null && meta.hasEnchant(ench);
        }

        @Override
        public int getEnchantmentLevel(Enchantment ench) {
            return meta != null ? meta.getEnchantLevel(ench) : 0;
        }

        @Override
        public Map<Enchantment, Integer> getEnchantments() {
            return meta != null ? meta.getEnchants() : Map.of();
        }

        @Override
        public int removeEnchantment(Enchantment ench) {
            if (meta == null) return 0;
            int prev = meta.getEnchantLevel(ench);
            meta.removeEnchant(ench);
            return prev;
        }

        @Override
        public void removeEnchantments() {
            if (meta != null) meta.removeEnchantments();
        }

        @Override
        public void addItemFlags(ItemFlag... itemFlags) {
            editMeta(m -> m.addItemFlags(itemFlags));
        }

        @Override
        public void removeItemFlags(ItemFlag... itemFlags) {
            editMeta(m -> m.removeItemFlags(itemFlags));
        }

        @Override
        public Set<ItemFlag> getItemFlags() {
            return meta != null ? meta.getItemFlags() : Set.of();
        }

        @Override
        public boolean hasItemFlag(ItemFlag flag) {
            return meta != null && meta.hasItemFlag(flag);
        }

        @Override
        public PersistentDataContainerView getPersistentDataContainer() {
            return meta != null ? meta.getPersistentDataContainer() : createPdcProxy(Map.of());
        }

        @Override
        public boolean editPersistentDataContainer(java.util.function.Consumer<PersistentDataContainer> consumer) {
            if (consumer == null || isAirMaterial(type)) return false;
            return editMeta(m -> consumer.accept(m.getPersistentDataContainer()));
        }

        @Override
        public ItemStack asOne() {
            return asQuantity(1);
        }

        @Override
        public ItemStack asQuantity(int qty) {
            return new FakeItemStack(type, qty, meta);
        }

        @Override
        public ItemStack add() {
            return add(1);
        }

        @Override
        public ItemStack add(int qty) {
            setAmount(amount + qty);
            return this;
        }

        @Override
        public ItemStack subtract() {
            return subtract(1);
        }

        @Override
        public ItemStack subtract(int qty) {
            setAmount(Math.max(0, amount - qty));
            return this;
        }

        @Override
        public Map<String, Object> serialize() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schema_version", 1);
            out.put("type", type.name());
            out.put("amount", amount);
            if (hasItemMeta()) {
                out.put("meta", meta.serialize());
            }
            return out;
        }

        @Override
        public String toString() {
            return "FakeItemStack{" + type + " x " + amount + "}";
        }
    }

    private static PluginManager createPluginManagerProxy() {
        return (PluginManager) Proxy.newProxyInstance(
                PluginManager.class.getClassLoader(),
                new Class<?>[]{PluginManager.class},
                (proxy, method, args) -> defaultReturnValue(method.getReturnType())
        );
    }

    private static BukkitScheduler createSchedulerProxy() {
        return (BukkitScheduler) Proxy.newProxyInstance(
                BukkitScheduler.class.getClassLoader(),
                new Class<?>[]{BukkitScheduler.class},
                (proxy, method, args) -> defaultReturnValue(method.getReturnType())
        );
    }

    // -------------------------------------------------------------------------
    // Paper 26.2 ServiceLoader providers (activated if META-INF/services present)
    // -------------------------------------------------------------------------

    public static final class TestServerBuildInfo implements ServerBuildInfo {
        @Override
        public Key brandId() {
            return BRAND_PAPER_ID;
        }

        @Override
        public boolean isBrandCompatible(Key brandId) {
            return BRAND_PAPER_ID.equals(brandId);
        }

        @Override
        public String brandName() {
            return "Paper";
        }

        @Override
        public String minecraftVersionId() {
            return "26.2";
        }

        @Override
        public String minecraftVersionName() {
            return "26.2";
        }

        @Override
        public OptionalInt buildNumber() {
            return OptionalInt.of(135);
        }

        @Override
        public Instant buildTime() {
            return Instant.EPOCH;
        }

        @Override
        public Optional<String> gitBranch() {
            return Optional.of("main");
        }

        @Override
        public Optional<String> gitCommit() {
            return Optional.of("test");
        }

        @Override
        public String asString(StringRepresentation representation) {
            return "26.2.build.135-stable";
        }
    }

    public static final class TestRegistryAccess implements RegistryAccess {
        private final Map<RegistryKey<?>, Registry<?>> registries = new ConcurrentHashMap<>();

        @Override
        @SuppressWarnings({"deprecation", "removal", "unchecked"})
        public <T extends Keyed> Registry<T> getRegistry(Class<T> type) {
            if (ItemType.class.isAssignableFrom(type)) {
                return (Registry<T>) getRegistry(RegistryKey.ITEM);
            }
            if (BlockType.class.isAssignableFrom(type)) {
                return (Registry<T>) getRegistry(RegistryKey.BLOCK);
            }
            if (Enchantment.class.isAssignableFrom(type)) {
                return (Registry<T>) getRegistry(RegistryKey.ENCHANTMENT);
            }
            if (Sound.class.isAssignableFrom(type)) {
                return (Registry<T>) getRegistry(RegistryKey.SOUND_EVENT);
            }
            return createEmptyRegistryProxy();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T extends Keyed> Registry<T> getRegistry(RegistryKey<T> registryKey) {
            return (Registry<T>) registries.computeIfAbsent(registryKey, key -> {
                if (RegistryKey.ITEM.equals(key)) {
                    return createItemTypeRegistry();
                }
                if (RegistryKey.BLOCK.equals(key)) {
                    return createBlockTypeRegistry();
                }
                if (RegistryKey.ENCHANTMENT.equals(key)) {
                    return createEnchantmentRegistry();
                }
                if (RegistryKey.SOUND_EVENT.equals(key)) {
                    return createSoundRegistry();
                }
                return createEmptyRegistryProxy();
            });
        }

        private static Registry<BlockType> createBlockTypeRegistry() {
            Map<NamespacedKey, BlockType> cache = new ConcurrentHashMap<>();
            return createRegistryProxy(key -> cache.computeIfAbsent(key, k -> {
                String v = k.value();
                boolean air = "air".equals(v) || "cave_air".equals(v) || "void_air".equals(v);
                Material resolved = Material.matchMaterial(v);
                return (BlockType) Proxy.newProxyInstance(
                        BlockType.class.getClassLoader(),
                        new Class<?>[]{BlockType.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "getKey", "key" -> k;
                            case "isAir" -> air;
                            case "asMaterial" -> resolved;
                            case "translationKey" -> "block.minecraft." + v;
                            case "toString" -> k.asString();
                            case "hashCode" -> k.hashCode();
                            case "equals" -> args != null && args.length == 1 && proxy == args[0];
                            default -> defaultReturnValue(method.getReturnType());
                        }
                );
            }));
        }

        private static Registry<ItemType> createItemTypeRegistry() {
            Map<NamespacedKey, ItemType> cache = new ConcurrentHashMap<>();
            return createRegistryProxy(key -> cache.computeIfAbsent(key, k -> {
                Material mat = Material.matchMaterial(k.value());
                Material resolved = mat != null ? mat : Material.STONE;
                return (ItemType.Typed<ItemMeta>) Proxy.newProxyInstance(
                        ItemType.class.getClassLoader(),
                        new Class<?>[]{ItemType.Typed.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "getKey", "key" -> k;
                            case "createItemStack" -> {
                                int amt = (args != null && args.length >= 1 && args[0] instanceof Integer i) ? i : 1;
                                yield itemStack(resolved, amt);
                            }
                            case "asMaterial" -> resolved;
                            case "getMaxStackSize" -> defaultMaxStackSize(resolved);
                            case "getItemMetaClass" -> ItemMeta.class;
                            case "translationKey" -> "item.minecraft." + k.value();
                            case "toString" -> k.asString();
                            case "hashCode" -> k.hashCode();
                            case "equals" -> args != null && args.length == 1 && proxy == args[0];
                            default -> defaultReturnValue(method.getReturnType());
                        }
                );
            }));
        }

        private static Registry<Enchantment> createEnchantmentRegistry() {
            Map<NamespacedKey, Enchantment> cache = new ConcurrentHashMap<>();
            return createRegistryProxy(key -> cache.computeIfAbsent(key, TestEnchantment::new));
        }

        private static Registry<Sound> createSoundRegistry() {
            Map<NamespacedKey, Sound> cache = new ConcurrentHashMap<>();
            return createRegistryProxy(key -> cache.computeIfAbsent(key, k -> sound(k.value())));
        }

        @SuppressWarnings("unchecked")
        private static <T extends Keyed> Registry<T> createRegistryProxy(java.util.function.Function<NamespacedKey, T> resolver) {
            return (Registry<T>) Proxy.newProxyInstance(
                    Registry.class.getClassLoader(),
                    new Class<?>[]{Registry.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "get", "getOrThrow" -> {
                            if (args == null || args.length != 1) yield null;
                            NamespacedKey k = toNamespacedKey(args[0]);
                            yield k != null ? resolver.apply(k) : null;
                        }
                        case "getKey", "getKeyOrThrow" -> args != null && args.length == 1 && args[0] instanceof Keyed keyed
                                ? keyed.getKey()
                                : null;
                        case "stream" -> Stream.empty();
                        case "keyStream" -> Stream.empty();
                        case "iterator" -> Collections.emptyIterator();
                        case "getTags" -> List.of();
                        case "size" -> 0;
                        default -> defaultReturnValue(method.getReturnType());
                    }
            );
        }

        @SuppressWarnings("unchecked")
        private static <T extends Keyed> Registry<T> createEmptyRegistryProxy() {
            return (Registry<T>) Proxy.newProxyInstance(
                    Registry.class.getClassLoader(),
                    new Class<?>[]{Registry.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "stream", "keyStream" -> Stream.empty();
                        case "iterator" -> Collections.emptyIterator();
                        case "getTags" -> List.of();
                        case "size" -> 0;
                        default -> defaultReturnValue(method.getReturnType());
                    }
            );
        }

        private static NamespacedKey toNamespacedKey(Object arg) {
            if (arg instanceof NamespacedKey nk) return nk;
            if (arg instanceof Key k) return new NamespacedKey(k.namespace(), k.value());
            return null;
        }
    }

    @SuppressWarnings({"deprecation", "removal"})
    public static final class TestEnchantment extends Enchantment {
        private final NamespacedKey key;

        public TestEnchantment(NamespacedKey key) {
            this.key = key;
        }

        @Override public NamespacedKey getKey() { return key; }
        @Override public String getName() { return key.getKey().toUpperCase(Locale.ROOT); }
        @Override public int getMaxLevel() { return 5; }
        @Override public int getStartLevel() { return 1; }
        @Override @SuppressWarnings("deprecation") public EnchantmentTarget getItemTarget() { return EnchantmentTarget.ALL; }
        @Override public boolean isTreasure() { return false; }
        @Override public boolean isCursed() { return false; }
        @Override public boolean conflictsWith(Enchantment other) { return false; }
        @Override public boolean canEnchantItem(ItemStack item) { return true; }
        @Override public Component displayName(int level) { return Component.text(key.getKey()); }
        @Override public boolean isTradeable() { return true; }
        @Override public boolean isDiscoverable() { return true; }
        @Override public int getMinModifiedCost(int level) { return 1; }
        @Override public int getMaxModifiedCost(int level) { return 10; }
        @Override public int getAnvilCost() { return 1; }
        @Override @SuppressWarnings("deprecation") public io.papermc.paper.enchantments.EnchantmentRarity getRarity() { return io.papermc.paper.enchantments.EnchantmentRarity.COMMON; }
        @Override @SuppressWarnings("deprecation") public float getDamageIncrease(int level, EntityCategory entityCategory) { return 0f; }
        @Override public float getDamageIncrease(int level, EntityType entityType) { return 0f; }
        @Override public Set<EquipmentSlotGroup> getActiveSlotGroups() { return Set.of(); }
        @Override public Component description() { return Component.text(key.getKey()); }
        @Override public io.papermc.paper.registry.set.RegistryKeySet<ItemType> getSupportedItems() { return null; }
        @Override public io.papermc.paper.registry.set.RegistryKeySet<ItemType> getPrimaryItems() { return null; }
        @Override public int getWeight() { return 1; }
        @Override public io.papermc.paper.registry.set.RegistryKeySet<Enchantment> getExclusiveWith() { return null; }
        @Override public String translationKey() { return "enchantment.minecraft." + key.getKey(); }
        @Override public String getTranslationKey() { return "enchantment.minecraft." + key.getKey(); }
    }

    public static final class TestInternalAPIBridge {
        public static InternalAPIBridge provider() {
            return proxy();
        }

        public static InternalAPIBridge proxy() {
            return (InternalAPIBridge) Proxy.newProxyInstance(
                    InternalAPIBridge.class.getClassLoader(),
                    new Class<?>[]{InternalAPIBridge.class},
                    (proxy, method, args) -> {
                        if ("createEmptyStack".equals(method.getName())) {
                            return new FakeItemStack(Material.AIR, 0, null);
                        }
                        return defaultReturnValue(method.getReturnType());
                    }
            );
        }
    }

    private static int defaultMaxStackSize(Material mat) {
        if (mat == null || isAirMaterial(mat)) return 64;
        String name = mat.name();
        if (name.endsWith("_SWORD") || name.endsWith("_PICKAXE") || name.endsWith("_AXE")
                || name.endsWith("_SHOVEL") || name.endsWith("_HOE")
                || name.endsWith("_HELMET") || name.endsWith("_CHESTPLATE")
                || name.endsWith("_LEGGINGS") || name.endsWith("_BOOTS")
                || "ELYTRA".equals(name) || "TRIDENT".equals(name)
                || "TOTEM_OF_UNDYING".equals(name) || "BOW".equals(name)
                || "CROSSBOW".equals(name) || "SHIELD".equals(name)) {
            return 1;
        }
        return 64;
    }

    private static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == void.class) return null;
        if (returnType == boolean.class) return false;
        if (returnType == byte.class) return (byte) 0;
        if (returnType == short.class) return (short) 0;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == float.class) return 0.0f;
        if (returnType == double.class) return 0.0d;
        if (returnType == char.class) return '\0';
        if (returnType == String.class) return "";
        if (returnType == List.class || returnType == Collection.class) return List.of();
        if (returnType == Set.class) return Set.of();
        if (returnType == Map.class) return Map.of();
        if (returnType == Optional.class) return Optional.empty();
        if (returnType == OptionalInt.class) return OptionalInt.empty();
        return null;
    }
}
