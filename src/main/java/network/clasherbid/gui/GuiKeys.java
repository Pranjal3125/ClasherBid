package network.clasherbid.gui;

import org.bukkit.NamespacedKey;
import org.bukkit.plugin.Plugin;

import java.util.Objects;

/**
 * PersistentDataContainer keys used to bind GUI actions and amounts safely to menu items.
 */
public record GuiKeys(NamespacedKey actionKey, NamespacedKey amountKey) {
    public GuiKeys {
        Objects.requireNonNull(actionKey, "actionKey");
        Objects.requireNonNull(amountKey, "amountKey");
    }

    public static GuiKeys fromPlugin(Plugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        return new GuiKeys(
                new NamespacedKey(plugin, "gui-action"),
                new NamespacedKey(plugin, "gui-amount")
        );
    }
}
