package network.clasherbid.gui;

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.jetbrains.annotations.NotNull;

import java.util.Objects;
import java.util.UUID;

/**
 * Secure InventoryHolder marker for ClasherBid GUIs.
 * Stores view metadata, bound auction/confirm state, and pagination state directly
 * on the menu instance so stale confirmations and spoofed inventories are rejected.
 */
public final class AuctionMenuHolder implements InventoryHolder {
    public enum ViewType {
        LIVE_AUCTION,
        CONFIRM_BID,
        HISTORY
    }

    private final ViewType viewType;
    private Inventory inventory;
    private UUID boundAuctionId;
    private double confirmAmount;
    private int historyPage;

    public AuctionMenuHolder(ViewType viewType) {
        this(viewType, null, 0.0, 0);
    }

    public AuctionMenuHolder(ViewType viewType, UUID boundAuctionId, double confirmAmount, int historyPage) {
        this.viewType = Objects.requireNonNull(viewType, "viewType");
        this.boundAuctionId = boundAuctionId;
        this.confirmAmount = confirmAmount;
        this.historyPage = Math.max(0, historyPage);
    }

    public ViewType viewType() {
        return viewType;
    }

    public void setInventory(Inventory inventory) {
        this.inventory = inventory;
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }

    public UUID boundAuctionId() {
        return boundAuctionId;
    }

    public void setBoundAuctionId(UUID boundAuctionId) {
        this.boundAuctionId = boundAuctionId;
    }

    public double confirmAmount() {
        return confirmAmount;
    }

    public void setConfirmAmount(double confirmAmount) {
        this.confirmAmount = confirmAmount;
    }

    public int historyPage() {
        return historyPage;
    }

    public void setHistoryPage(int historyPage) {
        this.historyPage = Math.max(0, historyPage);
    }
}
