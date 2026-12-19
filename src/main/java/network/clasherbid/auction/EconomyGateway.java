package network.clasherbid.auction;

import java.util.UUID;

/**
 * Abstraction over Vault economy operations so domain and GUI code remain
 * decoupled from concrete Vault providers and Bukkit statics.
 */
public interface EconomyGateway {
    record EconomyResult(boolean uncertain, boolean success, String errorMessage, double newBalance) {
        public static EconomyResult ok(double newBalance) {
            return new EconomyResult(false, true, "", newBalance);
        }

        public static EconomyResult failure(String errorMessage, double newBalance) {
            return new EconomyResult(false, false, errorMessage == null ? "" : errorMessage, newBalance);
        }

        public static EconomyResult uncertainResult(String errorMessage) {
            return new EconomyResult(true, false, errorMessage == null ? "" : errorMessage, 0.0);
        }
    }

    String providerName();

    String format(double amount);

    double balance(UUID playerId);

    boolean has(UUID playerId, double amount);

    EconomyResult withdraw(UUID playerId, double amount);

    EconomyResult deposit(UUID playerId, double amount);
}
