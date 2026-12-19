package network.clasherbid.command;

import network.clasherbid.PaperTestHarness;
import network.clasherbid.TestAuctionSupport;
import network.clasherbid.auction.AuctionManager;
import network.clasherbid.config.MessageService;
import network.clasherbid.config.PluginConfig;
import network.clasherbid.storage.AuctionStateStore;
import network.clasherbid.storage.HistoryStore;
import network.clasherbid.storage.LedgerStore;
import network.clasherbid.storage.YamlAtomicStorage;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class AdminCommandTest {
    private static final Logger LOGGER = Logger.getLogger("AdminCommandTest");

    private static final class Fixture {
        final Path dir;
        final YamlConfiguration cfgYaml = new YamlConfiguration();
        final PluginConfig config;
        final TestAuctionSupport.FakeServerBridge server = new TestAuctionSupport.FakeServerBridge();
        final TestAuctionSupport.FakeEconomyGateway economy = new TestAuctionSupport.FakeEconomyGateway();
        final MessageService messages;
        final AuctionStateStore stateStore;
        final LedgerStore ledger;
        final HistoryStore history;
        final AuctionManager auctions;
        final AtomicInteger reloadCalls = new AtomicInteger();
        final AdminCommand cmd;
        final Command bukkitCmd = PaperTestHarness.command("clasherbid");

        Fixture(Path dir) {
            this.dir = dir;
            this.config = new PluginConfig(cfgYaml);
            this.messages = TestAuctionSupport.messageService(dir, config, server);
            this.stateStore = new AuctionStateStore(dir.toFile(), LOGGER);
            this.ledger = new LedgerStore(dir.toFile(), LOGGER);
            this.history = new HistoryStore(dir.toFile(), LOGGER);
            this.auctions = new AuctionManager(config, messages, economy, server, stateStore, ledger, history);
            this.auctions.load(null);
            this.cmd = new AdminCommand(server, economy, messages, auctions, reloadCalls::incrementAndGet);
        }
    }

    @Test
    void enforcesAdminPermissionAndReloadAndHelp(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);

        PaperTestHarness.TestPlayer nonAdmin = f.server.registerPlayer(UUID.randomUUID(), "Regular");
        nonAdmin.setOp(false).setPermission("clasherbid.admin", false);

        f.cmd.onCommand(nonAdmin.player(), f.bukkitCmd, "clasherbid", new String[]{"status"});
        assertTrue(nonAdmin.sentPlainMessages().stream().anyMatch(m -> m.contains("permission")));
        assertTrue(f.cmd.onTabComplete(nonAdmin.player(), f.bukkitCmd, "clasherbid", new String[]{""}).isEmpty());

        PaperTestHarness.TestConsole console = PaperTestHarness.consoleSender();
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"reload"});
        assertEquals(1, f.reloadCalls.get());
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("reloaded")));

        console.clearMessages();
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"help"});
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("ClasherBid Admin Commands")));
    }

    @Test
    void startRemovesItemAndGuidesToStartReviewWhenCompleteStartFails(@TempDir Path tempDir) throws IOException {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer admin = f.server.registerPlayer(UUID.randomUUID(), "Admin");
        admin.setOp(true);

        // Missing held item -> start-hold-item.
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"start", "5", "500"});
        assertTrue(admin.sentPlainMessages().stream().anyMatch(m -> m.contains("main hand")));

        // Valid start removes held item and completes start cleanly.
        admin.inventory().setItemInMainHand(PaperTestHarness.itemStack(Material.DIAMOND_SWORD, 1));
        admin.clearMessages();
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"start", "5", "500"});
        assertTrue(admin.inventory().getItemInMainHand().getType().isAir());
        assertTrue(f.auctions.isActive());
        assertEquals("", f.auctions.settlementReview());
        assertTrue(admin.sentPlainMessages().stream().anyMatch(m -> m.contains("Auction started")));

        // Cancel cleanly, then simulate completeStart() failure -> BUG-15 start-review hint!
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"cancel"});
        assertFalse(f.auctions.isActive());

        // Start via manager, block active-auction.yml before completeStart? Wait: handleStart calls start() then completeStart();
        // Verify start-review command resolves START_PENDING both removed and held.
        admin.inventory().setItemInMainHand(PaperTestHarness.itemStack(Material.NETHERITE_AXE, 1));
        assertTrue(f.auctions.start(admin.player(), PaperTestHarness.itemStack(Material.NETHERITE_AXE, 1), 200.0, 120L));
        assertEquals("START_PENDING", f.auctions.settlementReview());

        admin.clearMessages();
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"settlement"});
        assertTrue(admin.sentPlainMessages().stream().anyMatch(m -> m.contains("/clasherbid start-review")),
                "START_PENDING settlement hint must direct to /clasherbid start-review");

        admin.clearMessages();
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"start-review", "held"});
        assertFalse(f.auctions.isActive());
        assertTrue(admin.sentPlainMessages().stream().anyMatch(m -> m.contains("Start aborted")));
    }

    @Test
    void statusDisplaysEscrowAndSettlementProvidesStateSpecificHints(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer admin = f.server.registerPlayer(UUID.randomUUID(), "Admin");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        admin.setOp(true);
        f.economy.setBalance(alice.uuid(), 5000.0);

        admin.inventory().setItemInMainHand(PaperTestHarness.itemStack(Material.BEACON, 1));
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"start", "5", "500"});
        assertTrue(f.auctions.placeBid(alice.player(), 500.0).accepted());

        // BUG-15: status displays Escrow: $500 cleanly.
        admin.clearMessages();
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"status"});
        assertTrue(admin.sentPlainMessages().stream().anyMatch(m -> m.contains("Escrow: $500")));

        // Uncertain bid -> BID_PENDING -> settlement hint points to bid-review.
        f.server.advanceSeconds(3);
        PaperTestHarness.TestPlayer bob = f.server.registerPlayer(UUID.randomUUID(), "Bob");
        f.economy.setBalance(bob.uuid(), 5000.0);
        f.economy.uncertainNextWithdraw("timeout");
        f.auctions.placeBid(bob.player(), 700.0);

        admin.clearMessages();
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"settlement"});
        assertTrue(admin.sentPlainMessages().stream().anyMatch(m -> m.contains("bid-review")));

        admin.clearMessages();
        f.cmd.onCommand(admin.player(), f.bukkitCmd, "clasherbid", new String[]{"bid-review", "unpaid"});
        assertTrue(admin.sentPlainMessages().stream().anyMatch(m -> m.contains("discarded")));
    }

    @Test
    void nonBlockingPlayerResolutionAndRecoverySubcommandsWorkEndToEnd(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestConsole console = PaperTestHarness.consoleSender();

        // BUG-08: Unknown/uncached player returns unknown-player immediately without blocking lookup.
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"recover", "GhostNeverJoined"});
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("Unknown or uncached player")));

        // Cached offline player can be recovered!
        UUID offlineId = UUID.randomUUID();
        f.server.registerKnownOfflinePlayer(offlineId, "OfflineWinner");
        assertTrue(f.ledger.queueRefund(offlineId, 750.0, "off-ref-1"));

        console.clearMessages();
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"recover", "OfflineWinner"});
        assertEquals(750.0, f.economy.balance(offlineId), 0.0001);
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("Recovered refund of $750")));

        // Refund review flow.
        assertTrue(f.ledger.queueRefund(offlineId, 200.0, "off-ref-2"));
        assertTrue(f.ledger.markRefundPending(offlineId));
        console.clearMessages();
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"refund-review", "OfflineWinner", "unpaid"});
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("cleared as unpaid")));

        // Claim review with CLAIM_DATA_CORRUPT blocks undelivered, allows delivered (BUG-19).
        YamlConfiguration rawLedger = YamlConfiguration.loadConfiguration(tempDir.resolve("ledger.yml").toFile());
        rawLedger.set("pending-delivery." + offlineId, List.of("corrupt-entry"));
        rawLedger.set("recovery.claim-review." + offlineId, "CLAIM_DATA_CORRUPT");
        assertTrue(YamlAtomicStorage.saveAtomically(rawLedger, tempDir.resolve("ledger.yml").toFile(), LOGGER, "seed"));
        f.ledger.load(null);

        console.clearMessages();
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"claim-review", "OfflineWinner", "undelivered"});
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("Could not resolve claim review")));

        console.clearMessages();
        f.cmd.onCommand(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"claim-review", "OfflineWinner", "delivered"});
        assertTrue(console.sentPlainMessages().stream().anyMatch(m -> m.contains("resolved as delivered")));

        // Tab completions check.
        List<String> rootTabs = f.cmd.onTabComplete(console.sender(), f.bukkitCmd, "clasherbid", new String[]{""});
        assertTrue(rootTabs.containsAll(List.of("start", "cancel", "status", "history", "reload", "recover", "retry", "settlement")));
        assertEquals(List.of("paid", "unpaid"), f.cmd.onTabComplete(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"settlement", ""}));
        assertEquals(List.of("delivered", "undelivered"), f.cmd.onTabComplete(console.sender(), f.bukkitCmd, "clasherbid", new String[]{"claim-review", "OfflineWinner", ""}));
    }
}
