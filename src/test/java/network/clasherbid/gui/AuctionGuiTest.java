package network.clasherbid.gui;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.chat.SignedMessage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import network.clasherbid.PaperTestHarness;
import network.clasherbid.TestAuctionSupport;
import network.clasherbid.auction.AuctionManager;
import network.clasherbid.config.MessageService;
import network.clasherbid.config.PluginConfig;
import network.clasherbid.storage.AuctionStateStore;
import network.clasherbid.storage.HistoryStore;
import network.clasherbid.storage.LedgerStore;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class AuctionGuiTest {
    private static final Logger LOGGER = Logger.getLogger("AuctionGuiTest");
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private static final class GuiFixture {
        final YamlConfiguration cfgYaml = new YamlConfiguration();
        final PluginConfig config;
        final TestAuctionSupport.FakeServerBridge server = new TestAuctionSupport.FakeServerBridge();
        final TestAuctionSupport.FakeEconomyGateway economy = new TestAuctionSupport.FakeEconomyGateway();
        final MessageService messages;
        final AuctionStateStore stateStore;
        final LedgerStore ledger;
        final HistoryStore history;
        final AuctionManager auctions;
        final GuiKeys keys;
        final AuctionGui gui;

        GuiFixture(Path dir) {
            this(dir, new YamlConfiguration());
        }

        GuiFixture(Path dir, YamlConfiguration yaml) {
            for (String key : yaml.getKeys(true)) {
                if (!yaml.isConfigurationSection(key)) {
                    this.cfgYaml.set(key, yaml.get(key));
                }
            }
            this.config = new PluginConfig(this.cfgYaml);
            this.messages = TestAuctionSupport.messageService(dir, config, server);
            this.stateStore = new AuctionStateStore(dir.toFile(), LOGGER);
            this.ledger = new LedgerStore(dir.toFile(), LOGGER);
            this.history = new HistoryStore(dir.toFile(), LOGGER);
            this.auctions = new AuctionManager(config, messages, economy, server, stateStore, ledger, history);
            this.auctions.load(null);
            this.keys = TestAuctionSupport.guiKeys();
            this.gui = new AuctionGui(server, economy, config, messages, auctions, keys);
        }
    }

    private static InventoryClickEvent click(
            PaperTestHarness.TestPlayer tp,
            int rawSlot,
            ClickType clickType,
            InventoryAction action
    ) {
        return new InventoryClickEvent(
                tp.openView(),
                InventoryType.SlotType.CONTAINER,
                rawSlot,
                clickType,
                action
        );
    }

    private static AsyncChatEvent chatEvent(PaperTestHarness.TestPlayer tp, String text) {
        Component msg = Component.text(text);
        return new AsyncChatEvent(
                true,
                tp.player(),
                Set.of(),
                ChatRenderer.defaultRenderer(),
                msg,
                msg,
                SignedMessage.system(text, msg)
        );
    }

    @Test
    void claimButtonDisplaysBarrierWhenClaimReviewFrozenEvenWithPendingItems(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        GuiFixture f = new GuiFixture(tempDir);
        PaperTestHarness.TestPlayer player = f.server.registerPlayer(UUID.randomUUID(), "Buyer");

        assertTrue(f.ledger.queueDelivery(player.uuid(), PaperTestHarness.itemStack(Material.DIAMOND, 2), "tx-1"));
        assertTrue(f.ledger.setClaimReview(player.uuid(), "CLAIM_PENDING"));

        // BUG-11: Slot 40 shows BARRIER (Claim Frozen) rather than "No Pending Items" BARREL.
        f.gui.open(player.player());
        Inventory inv = player.openTopInventory();
        assertNotNull(inv);
        ItemStack claimBtn = inv.getItem(40);
        assertNotNull(claimBtn);
        assertEquals(Material.BARRIER, claimBtn.getType());
        assertTrue(PLAIN.serialize(claimBtn.displayName()).contains("Claim Frozen"));

        // Once unfrozen, slot 40 shows CHEST with pending count.
        assertTrue(f.ledger.resolveClaimReview(player.uuid(), false));
        f.gui.open(player.player());
        ItemStack activeClaimBtn = player.openTopInventory().getItem(40);
        assertNotNull(activeClaimBtn);
        assertEquals(Material.CHEST, activeClaimBtn.getType());
    }

    @Test
    void confirmMenuBindsToAuctionIdAndAmountAndInvalidatesWhenStaleOrOutbid(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("bid-cooldown-seconds", 0);
        GuiFixture f = new GuiFixture(tempDir, cfg);

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        PaperTestHarness.TestPlayer bob = f.server.registerPlayer(UUID.randomUUID(), "Bob");
        f.economy.setBalance(alice.uuid(), 10_000.0);
        f.economy.setBalance(bob.uuid(), 10_000.0);

        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.NETHERITE_INGOT, 1), 100.0, 120L));
        assertTrue(f.auctions.completeStart());
        UUID firstAuctionId = f.auctions.auctionId();

        // BUG-12: Back-to-back openConfirm + InventoryCloseEvent of first screen does NOT wipe second confirmation.
        f.gui.openConfirm(alice.player(), 200.0);
        Inventory firstConfirmInv = alice.openTopInventory();
        f.gui.onClose(new InventoryCloseEvent(alice.openView()));
        f.gui.openConfirm(alice.player(), 300.0);
        Inventory secondConfirmInv = alice.openTopInventory();
        assertNotSame(firstConfirmInv, secondConfirmInv);
        assertInstanceOf(AuctionMenuHolder.class, secondConfirmInv.getHolder());
        AuctionMenuHolder confirmHolder = (AuctionMenuHolder) secondConfirmInv.getHolder();
        assertEquals(AuctionMenuHolder.ViewType.CONFIRM_BID, confirmHolder.viewType());
        assertEquals(firstAuctionId, confirmHolder.boundAuctionId());
        assertEquals(300.0, confirmHolder.confirmAmount(), 0.0001);

        // Bob outbids up to 350 -> nextMinimum becomes 450 > Alice's 300 confirmAmount!
        assertTrue(f.auctions.placeBid(bob.player(), 350.0).accepted());
        f.server.clearMessagesAndBroadcasts();

        // refreshOpenAuctions() invalidates Alice's stale CONFIRM_BID and opens LIVE_AUCTION.
        f.gui.refreshOpenAuctions();
        AuctionMenuHolder afterRefresh = (AuctionMenuHolder) alice.openTopInventory().getHolder();
        assertEquals(AuctionMenuHolder.ViewType.LIVE_AUCTION, afterRefresh.viewType());
        assertTrue(f.server.sentPlainMessages(alice.uuid()).stream().anyMatch(m -> m.contains("Minimum next bid")));

        // BUG-12: Auction #1 ends and Auction #2 starts while Alice holds CONFIRM_BID for Auction #1 -> click Confirm rejected!
        f.gui.openConfirm(alice.player(), 500.0);
        Inventory aliceStaleConfirm = alice.openTopInventory();
        assertEquals(AuctionMenuHolder.ViewType.CONFIRM_BID,
                ((AuctionMenuHolder) aliceStaleConfirm.getHolder()).viewType());
        // Cancel Auction #1 and start Auction #2.
        f.auctions.cancel();
        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 120L));
        assertTrue(f.auctions.completeStart());
        assertNotEquals(firstAuctionId, f.auctions.auctionId());

        f.server.clearMessagesAndBroadcasts();
        // Simulate Alice clicking slot 11 ("confirm") on the stale Auction #1 confirm inventory BEFORE refresh ran.
        alice.player().openInventory(aliceStaleConfirm);
        f.gui.onClick(click(alice, 11, ClickType.LEFT, InventoryAction.PICKUP_ALL));
        assertNull(f.auctions.highestBidder(), "Stale confirm must NOT place bid on Auction #2");
        assertTrue(f.server.sentPlainMessages(alice.uuid()).stream().anyMatch(m -> m.contains("expired")));
    }

    @Test
    void historyMenuPaginatesAll25EntriesAcrossTwoPages(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        GuiFixture f = new GuiFixture(tempDir);
        PaperTestHarness.TestPlayer viewer = f.server.registerPlayer(UUID.randomUUID(), "Viewer");

        for (int i = 1; i <= 25; i++) {
            assertTrue(f.history.record("Item " + i, "Winner" + i, "$" + (i * 100), "hist-" + i));
        }

        // BUG-13: Page 1 has 21 entries (#1..#21) + Next Page button (slot 41), no Prev button (slot 39).
        f.gui.openHistory(viewer.player());
        Inventory page1 = viewer.openTopInventory();
        AuctionMenuHolder h1 = (AuctionMenuHolder) page1.getHolder();
        assertEquals(AuctionMenuHolder.ViewType.HISTORY, h1.viewType());
        assertEquals(0, h1.historyPage());
        assertEquals(Material.BOOK, page1.getItem(10).getType());
        assertEquals(Material.BOOK, page1.getItem(34).getType());
        assertTrue(PLAIN.serialize(page1.getItem(10).displayName()).contains("#1"));
        assertTrue(PLAIN.serialize(page1.getItem(34).displayName()).contains("#21"));
        assertEquals(Material.GRAY_STAINED_GLASS_PANE, page1.getItem(39).getType());
        assertEquals(Material.ARROW, page1.getItem(41).getType());
        assertEquals(Material.DARK_OAK_DOOR, page1.getItem(40).getType());

        // Click slot 41 ("history-next") -> Page 2 has 4 entries (#22..#25) + Prev button (slot 39).
        f.gui.onClick(click(viewer, 41, ClickType.LEFT, InventoryAction.PICKUP_ALL));
        Inventory page2 = viewer.openTopInventory();
        AuctionMenuHolder h2 = (AuctionMenuHolder) page2.getHolder();
        assertEquals(1, h2.historyPage());
        assertEquals(Material.BOOK, page2.getItem(10).getType());
        assertEquals(Material.BOOK, page2.getItem(13).getType());
        assertEquals(Material.BLACK_STAINED_GLASS_PANE, page2.getItem(14).getType());
        assertTrue(PLAIN.serialize(page2.getItem(10).displayName()).contains("#22"));
        assertTrue(PLAIN.serialize(page2.getItem(13).displayName()).contains("#25"));
        assertEquals(Material.ARROW, page2.getItem(39).getType());
    }

    @Test
    void quickBidLabelsReflectEffectiveDeltaAndRefreshUpdatesInPlaceAndCustomBidRetriesWithinDeadline(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("minimum-increment", 1000.0);
        cfg.set("quick-bid-increments", List.of(500.0, 1000.0, 5000.0));
        cfg.set("custom-bid-timeout-seconds", 30);
        cfg.set("bid-cooldown-seconds", 0);

        GuiFixture f = new GuiFixture(tempDir, cfg);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        PaperTestHarness.TestPlayer bob = f.server.registerPlayer(UUID.randomUUID(), "Bob");
        f.economy.setBalance(alice.uuid(), 50_000.0);
        f.economy.setBalance(bob.uuid(), 50_000.0);

        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND_SWORD, 1), 100.0, 120L));
        assertTrue(f.auctions.completeStart());
        assertTrue(f.auctions.placeBid(alice.player(), 100.0).accepted());

        // BUG-14: Quick bid slot 21 (inc=500, but minBid=1100) must display +$1,000, NOT +$500!
        f.gui.open(bob.player());
        Inventory initialInv = bob.openTopInventory();
        ItemStack quick1 = initialInv.getItem(21);
        assertNotNull(quick1);
        assertTrue(PLAIN.serialize(quick1.displayName()).contains("+$1,000"));

        // BUG-14: Slot 44 is SUNFLOWER and refreshes IN-PLACE (exact same Inventory instance).
        ItemStack refreshBtn = initialInv.getItem(44);
        assertNotNull(refreshBtn);
        assertEquals(Material.SUNFLOWER, refreshBtn.getType());
        f.gui.onClick(click(bob, 44, ClickType.LEFT, InventoryAction.PICKUP_ALL));
        assertSame(initialInv, bob.openTopInventory(), "Refresh button must update in-place without reopening inventory");

        // BUG-14: Custom bid prompt -> invalid input sends retry keeping original deadline -> valid input opens confirm.
        f.gui.onClick(click(bob, 24, ClickType.LEFT, InventoryAction.PICKUP_ALL));
        AuctionGui.CustomBidSession session = f.gui.customBidSession(bob.uuid());
        assertNotNull(session);
        long originalDeadline = session.expiresAtMillis();

        f.server.advanceSeconds(10);
        f.gui.onAsyncChat(chatEvent(bob, "not-a-number"));
        f.server.runNextTickQueue();

        AuctionGui.CustomBidSession afterInvalid = f.gui.customBidSession(bob.uuid());
        assertNotNull(afterInvalid, "Invalid custom bid input should allow retry within original window");
        assertEquals(originalDeadline, afterInvalid.expiresAtMillis(), "Deadline must NOT extend on retry");
        assertTrue(f.server.sentPlainMessages(bob.uuid()).stream().anyMatch(m -> m.contains("Invalid amount")));

        // Valid retry opens CONFIRM_BID for 1,500.
        f.gui.onAsyncChat(chatEvent(bob, "1.5k"));
        f.server.runNextTickQueue();
        assertNull(f.gui.customBidSession(bob.uuid()));
        AuctionMenuHolder confirmHolder = (AuctionMenuHolder) bob.openTopInventory().getHolder();
        assertEquals(AuctionMenuHolder.ViewType.CONFIRM_BID, confirmHolder.viewType());
        assertEquals(1500.0, confirmHolder.confirmAmount(), 0.0001);

        // Opening GUI cancels active custom-bid session.
        f.gui.open(bob.player());
        f.gui.onClick(click(bob, 24, ClickType.LEFT, InventoryAction.PICKUP_ALL));
        assertNotNull(f.gui.customBidSession(bob.uuid()));
        f.gui.openHistory(bob.player());
        assertNull(f.gui.customBidSession(bob.uuid()), "Opening another GUI must cancel active custom-bid session");

        // Custom-bid session bound to auctionId rejects bid if auction rotates before chat input.
        f.gui.open(bob.player());
        f.gui.onClick(click(bob, 24, ClickType.LEFT, InventoryAction.PICKUP_ALL));
        f.auctions.cancel();
        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.EMERALD, 1), 100.0, 120L));
        assertTrue(f.auctions.completeStart());
        f.server.clearMessagesAndBroadcasts();

        f.gui.onAsyncChat(chatEvent(bob, "500"));
        f.server.runNextTickQueue();
        assertTrue(f.server.sentPlainMessages(bob.uuid()).stream().anyMatch(m -> m.contains("expired")));
    }

    @Test
    void joinReminderSendsAppropriateMessageWhenFullOrFrozen(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        GuiFixture f = new GuiFixture(tempDir);
        PaperTestHarness.TestPlayer fullPlayer = f.server.registerPlayer(UUID.randomUUID(), "FullBag");
        PaperTestHarness.TestPlayer frozenPlayer = f.server.registerPlayer(UUID.randomUUID(), "FrozenGuy");

        // Fill all 36 storage slots of fullPlayer.
        for (int i = 0; i < 36; i++) {
            fullPlayer.inventory().setItem(i, PaperTestHarness.itemStack(Material.COBBLESTONE, 64));
        }
        assertTrue(f.ledger.queueDelivery(fullPlayer.uuid(), PaperTestHarness.itemStack(Material.DIAMOND, 1), "j-1"));

        f.gui.onJoin(new PlayerJoinEvent(fullPlayer.player(), Component.empty()));
        f.server.advanceSeconds(2);
        f.server.runDueLaterTasks();
        assertTrue(f.server.sentPlainMessages(fullPlayer.uuid()).stream().anyMatch(m -> m.contains("/bid claim")));

        // Frozen claim sends claim-frozen-reminder on join.
        assertTrue(f.ledger.queueDelivery(frozenPlayer.uuid(), PaperTestHarness.itemStack(Material.EMERALD, 1), "j-2"));
        assertTrue(f.ledger.setClaimReview(frozenPlayer.uuid(), "CLAIM_PENDING"));
        f.gui.onJoin(new PlayerJoinEvent(frozenPlayer.player(), Component.empty()));
        f.server.advanceSeconds(2);
        f.server.runDueLaterTasks();
        assertTrue(f.server.sentPlainMessages(frozenPlayer.uuid()).stream().anyMatch(m -> m.contains("frozen for admin review")));
    }

    @Test
    void inventoryExploitClicksDragsAndBottomInventorySpoofingAreBlocked(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        GuiFixture f = new GuiFixture(tempDir);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer player = f.server.registerPlayer(UUID.randomUUID(), "Exploiter");
        f.economy.setBalance(player.uuid(), 5000.0);

        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 120L));
        assertTrue(f.auctions.completeStart());
        f.gui.open(player.player());

        // Put a spoofed PDC item in player's bottom inventory.
        ItemStack spoofed = PaperTestHarness.itemStack(Material.EMERALD, 1);
        ItemMeta meta = spoofed.getItemMeta();
        meta.getPersistentDataContainer().set(f.keys.actionKey(), PersistentDataType.STRING, "bid");
        meta.getPersistentDataContainer().set(f.keys.amountKey(), PersistentDataType.DOUBLE, 100.0);
        spoofed.setItemMeta(meta);
        player.inventory().setItem(0, spoofed);

        int topSize = player.openTopInventory().getSize(); // 45
        // Shift-click, hotbar swap, offhand swap, double-click on interior spacer (slot 10) -> ALL cancelled.
        for (ClickType ct : List.of(ClickType.SHIFT_LEFT, ClickType.NUMBER_KEY, ClickType.SWAP_OFFHAND, ClickType.DOUBLE_CLICK)) {
            InventoryClickEvent ev = new InventoryClickEvent(
                    player.openView(),
                    InventoryType.SlotType.CONTAINER,
                    10,
                    ct,
                    InventoryAction.MOVE_TO_OTHER_INVENTORY,
                    ct == ClickType.NUMBER_KEY ? 0 : -1
            );
            f.gui.onClick(ev);
            assertTrue(ev.isCancelled(), "Exploit click type must be cancelled: " + ct);
        }
        // Bottom inventory click on spoofed item (rawSlot = topSize + 0):
        InventoryClickEvent bottomSpoof = click(player, topSize, ClickType.LEFT, InventoryAction.PICKUP_ALL);
        f.gui.onClick(bottomSpoof);
        assertTrue(bottomSpoof.isCancelled(), "Bottom inventory click while GUI open must be cancelled");
        assertEquals(AuctionMenuHolder.ViewType.LIVE_AUCTION,
                ((AuctionMenuHolder) player.openTopInventory().getHolder()).viewType(),
                "Spoofed PDC item in bottom inventory must NOT trigger action");

        // Shift-click on top border glass pane (slot 0) is cancelled.
        InventoryClickEvent shiftBorder = click(player, 0, ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY);
        f.gui.onClick(shiftBorder);
        assertTrue(shiftBorder.isCancelled());

        // Drag event across GUI slots is cancelled.
        InventoryDragEvent drag = new InventoryDragEvent(
                player.openView(),
                null,
                PaperTestHarness.itemStack(Material.DIAMOND, 1),
                false,
                Map.of(13, PaperTestHarness.itemStack(Material.DIAMOND, 1))
        );
        f.gui.onDrag(drag);
        assertTrue(drag.isCancelled());

        // Non-AuctionMenuHolder chest inventory is NOT cancelled by AuctionGui.
        Inventory normalChest = PaperTestHarness.inventory((InventoryHolder) null, 27);
        player.player().openInventory(normalChest);
        InventoryClickEvent normalClick = click(player, 0, ClickType.LEFT, InventoryAction.PICKUP_ALL);
        f.gui.onClick(normalClick);
        assertFalse(normalClick.isCancelled(), "Non-ClasherBid inventories must remain unaffected");
    }

    @Test
    void historyMenuPreservesItemNamesContainingPipeDelimiters(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        GuiFixture f = new GuiFixture(tempDir);
        PaperTestHarness.TestPlayer viewer = f.server.registerPlayer(UUID.randomUUID(), "Viewer");

        assertTrue(f.history.record("Excalibur | Tier V | Mythic", "Alex", "$2,500", "pipe-tx-1"));
        f.gui.openHistory(viewer.player());
        Inventory inv = viewer.openTopInventory();
        ItemStack entryItem = inv.getItem(10);
        assertNotNull(entryItem);
        assertEquals("#1 Excalibur | Tier V | Mythic", PLAIN.serialize(entryItem.displayName()));

        List<String> loreLines = entryItem.getItemMeta().lore().stream()
                .map(PLAIN::serialize)
                .toList();
        assertTrue(loreLines.contains("Winner: Alex"), "Winner should parse from trailing fields: " + loreLines);
        assertTrue(loreLines.contains("Final Price: $2,500"), "Final Price should parse from trailing fields: " + loreLines);
        assertTrue(loreLines.stream().anyMatch(l -> l.startsWith("Ended: ") && l.endsWith("UTC")),
                "Timestamp should be preserved: " + loreLines);
    }

    @Test
    void historyMenuParsesLegacyThreePartEntriesWithPipeDelimiters(@TempDir Path tempDir) throws Exception {
        PaperTestHarness.ensureServer();
        org.bukkit.configuration.file.YamlConfiguration legacyYaml = new org.bukkit.configuration.file.YamlConfiguration();
        legacyYaml.set("entries", List.of("Excalibur | Tier V | Alex | $2,500"));
        legacyYaml.save(tempDir.resolve("auction-history.yml").toFile());

        GuiFixture f = new GuiFixture(tempDir);
        PaperTestHarness.TestPlayer viewer = f.server.registerPlayer(UUID.randomUUID(), "Viewer");

        f.gui.openHistory(viewer.player());
        Inventory inv = viewer.openTopInventory();
        ItemStack entryItem = inv.getItem(10);
        assertNotNull(entryItem);
        assertEquals("#1 Excalibur | Tier V", PLAIN.serialize(entryItem.displayName()));

        List<String> loreLines = entryItem.getItemMeta().lore().stream()
                .map(PLAIN::serialize)
                .toList();
        assertTrue(loreLines.contains("Winner: Alex"), "Legacy Winner should parse cleanly: " + loreLines);
        assertTrue(loreLines.contains("Final Price: $2,500"), "Legacy Final Price should parse cleanly: " + loreLines);
        assertFalse(loreLines.stream().anyMatch(l -> l.startsWith("Ended:")),
                "Legacy 3-part entry without timestamp must not treat amount as Ended: " + loreLines);
    }
}
