package network.clasherbid.config;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import network.clasherbid.storage.YamlAtomicStorage;
import network.clasherbid.util.FormatUtil;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * MiniMessage-based localization, broadcast, and audio feedback service backed by messages.yml.
 */
public final class MessageService {
    @FunctionalInterface
    public interface SoundDispatcher {
        void playAll(Sound sound, float volume, float pitch);
    }

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String DEFAULT_PREFIX = "<gold><bold>CLASHERBID</bold></gold> <dark_gray>»</dark_gray> ";

    private final Supplier<InputStream> defaultsSupplier;
    private final Runnable saveDefaultResource;
    private final PluginConfig config;
    private final Consumer<Component> broadcaster;
    private final SoundDispatcher soundDispatcher;
    private final File file;
    private YamlConfiguration messages = new YamlConfiguration();
    private YamlConfiguration defaults = new YamlConfiguration();

    public MessageService(
            File dataFolder,
            Supplier<InputStream> defaultsSupplier,
            Runnable saveDefaultResource,
            PluginConfig config,
            Consumer<Component> broadcaster,
            SoundDispatcher soundDispatcher
    ) {
        this.file = new File(dataFolder, "messages.yml");
        this.defaultsSupplier = defaultsSupplier;
        this.saveDefaultResource = saveDefaultResource;
        this.config = config;
        this.broadcaster = broadcaster != null ? broadcaster : component -> {};
        this.soundDispatcher = soundDispatcher != null ? soundDispatcher : (sound, volume, pitch) -> {};
        reload();
    }

    public MessageService(JavaPlugin plugin, PluginConfig config) {
        this(
                plugin.getDataFolder(),
                () -> plugin.getResource("messages.yml"),
                () -> plugin.saveResource("messages.yml", false),
                config,
                Bukkit::broadcast,
                (sound, volume, pitch) -> {
                    for (Player player : Bukkit.getOnlinePlayers()) {
                        player.playSound(player.getLocation(), sound, volume, pitch);
                    }
                }
        );
    }

    public void reload() {
        if (!file.exists() && saveDefaultResource != null) {
            saveDefaultResource.run();
        }
        YamlAtomicStorage.LoadResult loaded = YamlAtomicStorage.loadSafely(file, null);
        this.messages = loaded.yaml();
        this.defaults = new YamlConfiguration();
        if (defaultsSupplier != null) {
            try (InputStream in = defaultsSupplier.get()) {
                if (in != null) {
                    this.defaults = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
                    this.messages.setDefaults(this.defaults);
                }
            } catch (Exception ignored) {
                // Defaults remain empty if bundled resource cannot be read.
            }
        }
    }

    public String escape(String raw) {
        return FormatUtil.escapeMiniMessage(raw);
    }

    public Component parse(String miniMessage, TagResolver... resolvers) {
        if (miniMessage == null || miniMessage.isEmpty()) {
            return Component.empty();
        }
        return MM.deserialize(miniMessage, resolvers);
    }

    public Component render(String key, TagResolver... resolvers) {
        String raw = resolveRaw(key);
        if (raw.isEmpty()) {
            return Component.empty();
        }
        String prefixRaw = messages.getString("prefix");
        if (prefixRaw == null) {
            prefixRaw = defaults.getString("prefix", DEFAULT_PREFIX);
        }
        TagResolver prefixResolver = Placeholder.parsed("prefix", prefixRaw);
        TagResolver combined = TagResolver.builder()
                .resolver(prefixResolver)
                .resolvers(resolvers)
                .build();
        return MM.deserialize(raw, combined);
    }

    private String resolveRaw(String key) {
        if (key == null || key.isEmpty()) return "";
        String raw = messages.getString(key);
        if (raw == null) {
            raw = defaults.getString(key, "<red>Missing message: " + key + "</red>");
        }
        return raw;
    }

    public void send(Audience audience, String key, TagResolver... resolvers) {
        if (audience == null || resolveRaw(key).isEmpty()) return;
        audience.sendMessage(render(key, resolvers));
    }

    public void sendRaw(Audience audience, String miniMessage, TagResolver... resolvers) {
        if (audience == null || miniMessage == null || miniMessage.isEmpty()) return;
        audience.sendMessage(parse(miniMessage, resolvers));
    }

    public void broadcast(String key, TagResolver... resolvers) {
        if (resolveRaw(key).isEmpty()) return;
        broadcaster.accept(render(key, resolvers));
    }

    public void broadcastRaw(String miniMessage, TagResolver... resolvers) {
        if (miniMessage == null || miniMessage.isEmpty()) return;
        broadcaster.accept(parse(miniMessage, resolvers));
    }

    public void playSound(Player player, Sound sound, float volume, float pitch) {
        if (player == null || sound == null || !config.soundsEnabled()) return;
        player.playSound(player.getLocation(), sound, volume, pitch);
    }

    public void playSoundAll(Sound sound, float volume, float pitch) {
        if (sound == null || !config.soundsEnabled()) return;
        soundDispatcher.playAll(sound, volume, pitch);
    }
}
