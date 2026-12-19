package network.clasherbid.config;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import network.clasherbid.PaperTestHarness;
import org.bukkit.Sound;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class MessageServiceTest {
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    @Test
    void fallsBackToBundledDefaultsWhenUserMessagesYmlOmitsNewKeys(@TempDir Path tempDir) throws IOException {
        Path userFile = tempDir.resolve("messages.yml");
        Files.writeString(userFile, """
                prefix: "[CUSTOM] "
                player:
                  no-active-auction: "<prefix>Legacy no auction."
                """, StandardCharsets.UTF_8);

        List<Component> broadcasts = new ArrayList<>();
        MessageService service = new MessageService(
                tempDir.toFile(),
                () -> MessageService.class.getResourceAsStream("/messages.yml"),
                () -> {},
                new PluginConfig(new YamlConfiguration()),
                broadcasts::add,
                (s, v, p) -> {}
        );

        // Existing user key uses user template + user prefix.
        String customText = PLAIN.serialize(service.render("player.no-active-auction"));
        assertEquals("[CUSTOM] Legacy no auction.", customText);

        // Newly added M1/M3 keys omitted from old messages.yml fall back to bundled defaults + user prefix.
        String maxBidText = PLAIN.serialize(service.render(
                "player.bid-above-maximum",
                Placeholder.unparsed("amount", "$1,000,000")
        ));
        assertTrue(maxBidText.startsWith("[CUSTOM] "));
        assertTrue(maxBidText.contains("$1,000,000"));

        String guiTitle = PLAIN.serialize(service.render("gui.live-title"));
        assertTrue(guiTitle.contains("ClasherBid"));
        assertTrue(guiTitle.contains("Live Auction"));

        service.broadcast("broadcast.auction-cancelled", Placeholder.unparsed("item", "Diamond Sword"));
        assertEquals(1, broadcasts.size());
        assertTrue(PLAIN.serialize(broadcasts.get(0)).contains("Diamond Sword"));
    }

    @Test
    void substitutesDefaultPrefixAndSupportsReload(@TempDir Path tempDir) throws IOException {
        Path userFile = tempDir.resolve("messages.yml");
        Files.writeString(userFile, """
                player:
                  bid-accepted: "<prefix>Accepted <amount>"
                """, StandardCharsets.UTF_8);

        MessageService service = new MessageService(
                tempDir.toFile(),
                () -> MessageService.class.getResourceAsStream("/messages.yml"),
                () -> {},
                new PluginConfig(new YamlConfiguration()),
                c -> {},
                (s, v, p) -> {}
        );

        String initial = PLAIN.serialize(service.render("player.bid-accepted", Placeholder.unparsed("amount", "$500")));
        assertTrue(initial.startsWith("CLASHERBID"));
        assertTrue(initial.contains("Accepted $500"));

        Files.writeString(userFile, """
                prefix: "<green>[CB]</green> "
                player:
                  bid-accepted: "<prefix>Updated <amount>"
                """, StandardCharsets.UTF_8);
        service.reload();

        String reloaded = PLAIN.serialize(service.render("player.bid-accepted", Placeholder.unparsed("amount", "$750")));
        assertEquals("[CB] Updated $750", reloaded);
    }

    @Test
    void preventsMiniMessageTagInjectionViaEscapeAndUnparsedPlaceholders(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("messages.yml"), "prefix: \"[CB] \"\n", StandardCharsets.UTF_8);

        MessageService service = new MessageService(
                tempDir.toFile(),
                () -> MessageService.class.getResourceAsStream("/messages.yml"),
                () -> {},
                new PluginConfig(new YamlConfiguration()),
                c -> {},
                (s, v, p) -> {}
        );

        String untrustedItem = "<red>Scam</red><click:run_command:'/op attacker'>Click</click>";
        Component rendered = service.render(
                "broadcast.auction-started",
                Placeholder.unparsed("item", untrustedItem),
                Placeholder.unparsed("price", "$100"),
                Placeholder.unparsed("time", "5m 00s")
        );
        String plain = PLAIN.serialize(rendered);
        assertTrue(plain.contains(untrustedItem), "Untrusted tags must appear literally, not be parsed");

        Component escapedParse = service.parse("<gray>Winner:</gray> " + service.escape(untrustedItem));
        assertEquals("Winner: " + untrustedItem, PLAIN.serialize(escapedParse));
    }

    @Test
    void handlesEmptyKeysBlankOverridesAndMissingKeysSafely(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("messages.yml"), """
                prefix: "[CB] "
                player:
                  claim-empty: ""
                """, StandardCharsets.UTF_8);

        List<Component> sent = new ArrayList<>();
        List<Component> broadcasts = new ArrayList<>();
        Audience audience = new Audience() {
            @Override
            public void sendMessage(Component message) {
                sent.add(message);
            }
        };

        AtomicBoolean defaultSaved = new AtomicBoolean(false);
        MessageService service = new MessageService(
                tempDir.toFile(),
                () -> MessageService.class.getResourceAsStream("/messages.yml"),
                () -> defaultSaved.set(true),
                new PluginConfig(new YamlConfiguration()),
                broadcasts::add,
                (s, v, p) -> {}
        );
        assertFalse(defaultSaved.get(), "Existing file should not trigger saveDefaultResource");

        assertEquals(Component.empty(), service.render(""));
        assertEquals(Component.empty(), service.render(null));
        assertEquals(Component.empty(), service.render("player.claim-empty"));

        service.send(audience, "");
        service.send(audience, null);
        service.send(audience, "player.claim-empty");
        service.sendRaw(audience, "");
        service.sendRaw(audience, null);
        service.broadcast("");
        service.broadcast("player.claim-empty");
        service.broadcastRaw("");

        assertTrue(sent.isEmpty(), "Empty or blank-configured messages must not send");
        assertTrue(broadcasts.isEmpty(), "Empty or blank-configured messages must not broadcast");

        String missing = PLAIN.serialize(service.render("nonexistent.key"));
        assertEquals("Missing message: nonexistent.key", missing);
    }

    @Test
    void invokesSaveDefaultResourceWhenMissingAndRespectsSoundToggle(@TempDir Path tempDir) {
        AtomicInteger saveCalls = new AtomicInteger();
        AtomicInteger soundAllCalls = new AtomicInteger();

        YamlConfiguration cfgYaml = new YamlConfiguration();
        cfgYaml.set("sounds.enabled", false);
        PluginConfig config = new PluginConfig(cfgYaml);

        MessageService service = new MessageService(
                tempDir.toFile(),
                () -> MessageService.class.getResourceAsStream("/messages.yml"),
                saveCalls::incrementAndGet,
                config,
                c -> {},
                (s, v, p) -> soundAllCalls.incrementAndGet()
        );
        assertEquals(1, saveCalls.get());

        PaperTestHarness.TestPlayer tp = PaperTestHarness.player(UUID.randomUUID(), "Tester");
        Sound click = PaperTestHarness.sound("ui.button.click");

        service.playSound(tp.player(), click, 0.5f, 1.0f);
        service.playSoundAll(click, 0.5f, 1.0f);
        assertEquals(0, tp.playedSounds().size());
        assertEquals(0, soundAllCalls.get());

        cfgYaml.set("sounds.enabled", true);
        config.loadFrom(cfgYaml);

        service.playSound(tp.player(), click, 0.5f, 1.2f);
        service.playSoundAll(click, 0.6f, 1.0f);
        assertEquals(1, tp.playedSounds().size());
        assertEquals(1, soundAllCalls.get());
    }

    @Test
    void everyBundledMessageKeyRendersWithoutParseErrors(@TempDir Path tempDir) throws Exception {
        MessageService service = new MessageService(
                tempDir.toFile(),
                () -> MessageService.class.getResourceAsStream("/messages.yml"),
                () -> {},
                new PluginConfig(new YamlConfiguration()),
                c -> {},
                (s, v, p) -> {}
        );

        YamlConfiguration bundled = new YamlConfiguration();
        try (var in = MessageService.class.getResourceAsStream("/messages.yml")) {
            assertNotNull(in);
            bundled.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }

        for (String key : bundled.getKeys(true)) {
            if (bundled.isConfigurationSection(key) || "prefix".equals(key)) continue;
            Component rendered = service.render(key);
            assertNotNull(rendered, "Key should render non-null: " + key);
            assertFalse(PLAIN.serialize(rendered).startsWith("Missing message:"), "Missing key: " + key);
        }
    }
}
