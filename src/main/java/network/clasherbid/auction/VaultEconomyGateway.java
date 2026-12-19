package network.clasherbid.auction;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Vault-backed {@link EconomyGateway} that resolves players by UUID without
 * blocking name lookups and converts exceptions or null responses into uncertain results.
 */
public final class VaultEconomyGateway implements EconomyGateway {
    private final Economy economy;

    public VaultEconomyGateway(Economy economy) {
        this.economy = Objects.requireNonNull(economy, "economy");
    }

    @Override
    public String providerName() {
        try {
            String name = economy.getName();
            return (name == null || name.isBlank()) ? "Vault" : name;
        } catch (RuntimeException ex) {
            return "Vault";
        }
    }

    @Override
    public String format(double amount) {
        try {
            String formatted = economy.format(amount);
            if (formatted != null && !formatted.isBlank()) {
                return formatted;
            }
        } catch (RuntimeException ignored) {
            // Fall back to standard decimal formatting below.
        }
        return String.format(Locale.US, "%.2f", amount);
    }

    @Override
    public double balance(UUID playerId) {
        if (playerId == null) return 0.0;
        try {
            double bal = economy.getBalance(resolvePlayer(playerId));
            return Double.isFinite(bal) ? bal : 0.0;
        } catch (RuntimeException ex) {
            return 0.0;
        }
    }

    @Override
    public boolean has(UUID playerId, double amount) {
        if (playerId == null || !Double.isFinite(amount) || amount < 0.0) return false;
        try {
            return economy.has(resolvePlayer(playerId), amount);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    @Override
    public EconomyResult withdraw(UUID playerId, double amount) {
        if (playerId == null || !Double.isFinite(amount) || amount <= 0.0) {
            return EconomyResult.failure("Invalid withdrawal amount", 0.0);
        }
        EconomyResponse response;
        try {
            response = economy.withdrawPlayer(resolvePlayer(playerId), amount);
        } catch (RuntimeException ex) {
            return EconomyResult.uncertainResult(ex.getMessage());
        }
        if (response == null) {
            return EconomyResult.uncertainResult("Vault returned null withdrawal response");
        }
        if (response.transactionSuccess()) {
            return EconomyResult.ok(response.balance);
        }
        return EconomyResult.failure(response.errorMessage, response.balance);
    }

    @Override
    public EconomyResult deposit(UUID playerId, double amount) {
        if (playerId == null || !Double.isFinite(amount) || amount <= 0.0) {
            return EconomyResult.failure("Invalid deposit amount", 0.0);
        }
        EconomyResponse response;
        try {
            response = economy.depositPlayer(resolvePlayer(playerId), amount);
        } catch (RuntimeException ex) {
            return EconomyResult.uncertainResult(ex.getMessage());
        }
        if (response == null) {
            return EconomyResult.uncertainResult("Vault returned null deposit response");
        }
        if (response.transactionSuccess()) {
            return EconomyResult.ok(response.balance);
        }
        return EconomyResult.failure(response.errorMessage, response.balance);
    }

    private static OfflinePlayer resolvePlayer(UUID playerId) {
        Player online = Bukkit.getPlayer(playerId);
        return online != null ? online : Bukkit.getOfflinePlayer(playerId);
    }
}
