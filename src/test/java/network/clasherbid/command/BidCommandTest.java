package network.clasherbid.command;

import network.clasherbid.PaperTestHarness;
import network.clasherbid.TestAuctionSupport;
import network.clasherbid.auction.AuctionManager;
import network.clasherbid.config.MessageService;
import network.clasherbid.config.PluginConfig;
import network.clasherbid.gui.AuctionGui;
import network.clasherbid.gui.AuctionMenuHolder;
import network.clasherbid.storage.AuctionStateStore;
import network.clasherbid.storage.HistoryStore;
import network.clasherbid.storage.LedgerStore;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class BidCommandTest {
    private static final Logger LOGGER = Logger.getLogger("BidCommandTest");

    private static final class Fixture {
        final TestAuctionSupport.FakeServerBridge server = new TestAuctionSupport.FakeServerBridge();
        final TestAuctionSupport.FakeEconomyGateway economy = new TestAuctionSupport.FakeEconomyGateway();
        final PluginConfig config = new PluginConfig(new YamlConfiguration());
        final MessageService messages;
        final AuctionManager auctions;
        final AuctionGui gui;
        final BidCommand cmd;
        final Command bukkitCmd = PaperTestHarness.command("bid");

        Fixture(Path dir) {
            this.messages = TestAuctionSupport.messageService(dir, config, server);
            this.auctions = new AuctionManager(
                    config, messages, economy, server,
                    new AuctionStateStore(dir.toFile(), LOGGER),
                    new LedgerStore(dir.toFile(), LOGGER),
                    new HistoryStore(dir.toFile(), LOGGER)
            );
            this.auctions.load(null);
            this.gui = new AuctionGui(server, economy, config, messages, auctions, TestAuctionSupport.guiKeys());
            this.cmd = new BidCommand(economy, messages, auctions, gui);
        }
    }

    @Test
    void enforcesPermissionsAndConsoleRules(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);

        PaperTestHarness.TestConsole console = PaperTestHarness.consoleSender();
        console.setOp(false).setPermission("clasherbid.bid", false);
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "bid", new String[]{"status"});
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("permission")));
        assertTrue(f.cmd.onTabComplete(console.sender(), f.bukkitCmd, "bid", new String[]{""}).isEmpty());

        console.setOp(true).clearMessages();
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "bid", new String[]{});
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "bid", new String[]{"claim"});
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "bid", new String[]{"500"});
        assertEquals(3, console.sentPlainMessages().stream().filter(m -> m.contains("in-game")).count());

        console.clearMessages();
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "bid", new String[]{"history"});
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("No recorded auctions")));
    }

    @Test
    void rejectsExtraArgumentsAndPerformsPreConfirmEligibilityChecks(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        PaperTestHarness.TestPlayer bob = f.server.registerPlayer(UUID.randomUUID(), "Bob");
        f.economy.setBalance(alice.uuid(), 5000.0);
        f.economy.setBalance(bob.uuid(), 5000.0);

        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 500.0, 120L));
        assertTrue(f.auctions.completeStart());

        // BUG-15: Extra arguments rejected cleanly.
        for (String[] badArgs : List.of(
                new String[]{"500", "extra"},
                new String[]{"claim", "extra"},
                new String[]{"history", "extra"},
                new String[]{"status", "extra"},
                new String[]{"help", "extra"}
        )) {
            alice.clearMessages();
            f.cmd.onCommand(alice.player(), f.bukkitCmd, "bid", badArgs);
            assertTrue(alice.sentPlainMessages().stream().anyMatch(m -> m.contains("Unknown subcommand")),
                    "Extra args should be rejected: " + List.of(badArgs));
            assertNull(alice.openTopInventory());
        }

        // BUG-15: Seller cannot reach confirm screen via /bid 500.
        f.cmd.onCommand(seller.player(), f.bukkitCmd, "bid", new String[]{"500"});
        assertNull(seller.openTopInventory());
        assertTrue(seller.sentPlainMessages().stream().anyMatch(m -> m.contains("own auction")));

        // Valid /bid 500 opens CONFIRM_BID for Alice.
        f.cmd.onCommand(alice.player(), f.bukkitCmd, "bid", new String[]{"500"});
        assertNotNull(alice.openTopInventory());
        AuctionMenuHolder holder = (AuctionMenuHolder) alice.openTopInventory().getHolder();
        assertEquals(AuctionMenuHolder.ViewType.CONFIRM_BID, holder.viewType());
        assertEquals(500.0, holder.confirmAmount(), 0.0001);

        // Place bid as Alice, then verify cooldown and already-highest block pre-confirm.
        assertTrue(f.auctions.placeBid(alice.player(), 500.0).accepted());
        bob.player().closeInventory();
        bob.clearMessages();
        f.cmd.onCommand(bob.player(), f.bukkitCmd, "bid", new String[]{"600"});
        assertNull(bob.openTopInventory(), "Cooldown must block pre-confirm");
        assertTrue(bob.sentPlainMessages().stream().anyMatch(m -> m.contains("wait")));

        f.server.advanceSeconds(3);
        alice.player().closeInventory();
        alice.clearMessages();
        f.cmd.onCommand(alice.player(), f.bukkitCmd, "bid", new String[]{"600"});
        assertNull(alice.openTopInventory(), "Already-highest must block pre-confirm");
        assertTrue(alice.sentPlainMessages().stream().anyMatch(m -> m.contains("already the highest")));
    }

    @Test
    void statusShowsActiveAndFrozenStatesAndTabCompletionIncludesNextMinimum(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer viewer = f.server.registerPlayer(UUID.randomUUID(), "Viewer");

        // No active auction status.
        f.cmd.onCommand(viewer.player(), f.bukkitCmd, "bid", new String[]{"status"});
        assertTrue(viewer.sentPlainMessages().stream().anyMatch(m -> m.contains("no active auction")));

        // Frozen START_PENDING status (BUG-15).
        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.EMERALD_BLOCK, 1), 250.0, 120L));
        viewer.clearMessages();
        f.cmd.onCommand(viewer.player(), f.bukkitCmd, "bid", new String[]{"status"});
        assertTrue(viewer.sentPlainMessages().stream().anyMatch(m -> m.contains("Frozen (START_PENDING)")));

        // Complete start -> active status & tab completion includes 250.
        assertTrue(f.auctions.completeStart());
        viewer.clearMessages();
        f.cmd.onCommand(viewer.player(), f.bukkitCmd, "bid", new String[]{"status"});
        assertTrue(viewer.sentPlainMessages().stream().anyMatch(m -> m.contains("Emerald Block") && m.contains("$250")));

        List<String> tab = f.cmd.onTabComplete(viewer.player(), f.bukkitCmd, "bid", new String[]{""});
        assertTrue(tab.containsAll(List.of("claim", "history", "status", "help", "250")));

        // /bid help renders help lines.
        viewer.clearMessages();
        f.cmd.onCommand(viewer.player(), f.bukkitCmd, "bid", new String[]{"help"});
        assertTrue(viewer.sentPlainMessages().stream().anyMatch(m -> m.contains("ClasherBid Commands")));
    }

    @Test
    void tabCompletionOmitsNextMinimumWhenAboveMaxBidAmount(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfgYaml = new YamlConfiguration();
        cfgYaml.set("max-bid-amount", 1000.0);
        cfgYaml.set("minimum-increment", 100.0);
        PluginConfig config = new PluginConfig(cfgYaml);
        TestAuctionSupport.FakeServerBridge server = new TestAuctionSupport.FakeServerBridge();
        TestAuctionSupport.FakeEconomyGateway economy = new TestAuctionSupport.FakeEconomyGateway();
        MessageService messages = TestAuctionSupport.messageService(tempDir, config, server);
        AuctionManager auctions = new AuctionManager(
                config, messages, economy, server,
                new AuctionStateStore(tempDir.toFile(), LOGGER),
                new LedgerStore(tempDir.toFile(), LOGGER),
                new HistoryStore(tempDir.toFile(), LOGGER)
        );
        auctions.load(null);
        AuctionGui gui = new AuctionGui(server, economy, config, messages, auctions, TestAuctionSupport.guiKeys());
        BidCommand cmd = new BidCommand(economy, messages, auctions, gui);
        Command bukkitCmd = PaperTestHarness.command("bid");

        PaperTestHarness.TestPlayer seller = server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer bidder = server.registerPlayer(UUID.randomUUID(), "Bidder");
        PaperTestHarness.TestPlayer viewer = server.registerPlayer(UUID.randomUUID(), "Viewer");
        economy.setBalance(bidder.uuid(), 5000.0);

        assertTrue(auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 120L));
        assertTrue(auctions.completeStart());
        assertTrue(auctions.placeBid(bidder.player(), 950.0).accepted());

        // nextMinimum is 1050 > max-bid-amount (1000), so tab completion must NOT suggest 1050.
        List<String> tab = cmd.onTabComplete(viewer.player(), bukkitCmd, "bid", new String[]{""});
        assertFalse(tab.contains("1050"), "Tab completion must not suggest an unbiddable amount above max-bid-amount");
        assertTrue(tab.containsAll(List.of("claim", "history", "status", "help")));
    }

    @Test
    void tabCompletionSuggestsExactFractionalNextMinimumAtMaxBidBoundary(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfgYaml = new YamlConfiguration();
        cfgYaml.set("max-bid-amount", 1000.5);
        cfgYaml.set("minimum-increment", 0.25);
        cfgYaml.set("minimum-bid-precision", 0.01);
        PluginConfig config = new PluginConfig(cfgYaml);
        TestAuctionSupport.FakeServerBridge server = new TestAuctionSupport.FakeServerBridge();
        TestAuctionSupport.FakeEconomyGateway economy = new TestAuctionSupport.FakeEconomyGateway();
        MessageService messages = TestAuctionSupport.messageService(tempDir, config, server);
        AuctionManager auctions = new AuctionManager(
                config, messages, economy, server,
                new AuctionStateStore(tempDir.toFile(), LOGGER),
                new LedgerStore(tempDir.toFile(), LOGGER),
                new HistoryStore(tempDir.toFile(), LOGGER)
        );
        auctions.load(null);
        AuctionGui gui = new AuctionGui(server, economy, config, messages, auctions, TestAuctionSupport.guiKeys());
        BidCommand cmd = new BidCommand(economy, messages, auctions, gui);
        Command bukkitCmd = PaperTestHarness.command("bid");

        PaperTestHarness.TestPlayer seller = server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer bidder = server.registerPlayer(UUID.randomUUID(), "Bidder");
        PaperTestHarness.TestPlayer viewer = server.registerPlayer(UUID.randomUUID(), "Viewer");
        economy.setBalance(bidder.uuid(), 5000.0);

        assertTrue(auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 120L));
        assertTrue(auctions.completeStart());
        assertTrue(auctions.placeBid(bidder.player(), 1000.25).accepted());

        // nextMinimum is 1000.5 == max-bid-amount (1000.5); ceil(1000.5)=1001 would exceed max, so suggest exact "1000.5"
        List<String> tab = cmd.onTabComplete(viewer.player(), bukkitCmd, "bid", new String[]{""});
        assertTrue(tab.contains("1000.5"), "Expected exact fractional boundary bid 1000.5 in tab completion: " + tab);
        assertFalse(tab.contains("1001"));
    }
}
