package network.clasherbid.util;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import network.clasherbid.PaperTestHarness;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

final class FormatUtilTest {

    @Test
    void formatDurationHandlesSecondsMinutesAndHours() {
        assertEquals("0s", FormatUtil.formatDuration(0));
        assertEquals("0s", FormatUtil.formatDuration(-5));
        assertEquals("45s", FormatUtil.formatDuration(45));
        assertEquals("1m 05s", FormatUtil.formatDuration(65));
        assertEquals("12m 34s", FormatUtil.formatDuration(754));
        assertEquals("1h 05m 09s", FormatUtil.formatDuration(3909));
    }

    @Test
    void formatMaterialNamePrettifiesEnums() {
        assertEquals("Netherite Sword", FormatUtil.formatMaterialName(Material.NETHERITE_SWORD));
        assertEquals("Diamond", FormatUtil.formatMaterialName(Material.DIAMOND));
        assertEquals("Unknown", FormatUtil.formatMaterialName(null));
    }

    @Test
    void formatItemNameHandlesNullAirPlainCustomAndStackedItems() {
        PaperTestHarness.ensureServer();

        assertEquals("Unknown", FormatUtil.formatItemName(null));
        assertEquals("Unknown", FormatUtil.formatItemName(PaperTestHarness.itemStack(Material.AIR)));

        ItemStack plain = PaperTestHarness.itemStack(Material.DIAMOND_SWORD, 1);
        assertEquals("Diamond Sword", FormatUtil.formatItemName(plain));

        ItemStack stacked = PaperTestHarness.itemStack(Material.EMERALD, 16);
        assertEquals("16x Emerald", FormatUtil.formatItemName(stacked));

        ItemStack renamed = PaperTestHarness.itemStack(Material.NETHERITE_SWORD, 2);
        ItemMeta meta = renamed.getItemMeta();
        meta.displayName(Component.text("God Blade"));
        renamed.setItemMeta(meta);
        assertEquals("2x God Blade", FormatUtil.formatItemName(renamed));
    }

    @Test
    void parseAmountAcceptsValidFormatsAndSuffixes() {
        assertEquals(1500.0, FormatUtil.parseAmount("1500").orElseThrow(), 0.0001);
        assertEquals(1500.0, FormatUtil.parseAmount("1,500").orElseThrow(), 0.0001);
        assertEquals(1500.50, FormatUtil.parseAmount("1,500.50").orElseThrow(), 0.0001);
        assertEquals(2500.0, FormatUtil.parseAmount("2.5k").orElseThrow(), 0.0001);
        assertEquals(2500.0, FormatUtil.parseAmount("2.5K").orElseThrow(), 0.0001);
        assertEquals(1_200_000.0, FormatUtil.parseAmount("1.2m").orElseThrow(), 0.0001);
        assertEquals(1_000_000_000.0, FormatUtil.parseAmount("1B").orElseThrow(), 0.0001);
    }

    @Test
    void parseAmountRejectsInvalidInputs() {
        assertTrue(FormatUtil.parseAmount(null).isEmpty());
        assertTrue(FormatUtil.parseAmount("").isEmpty());
        assertTrue(FormatUtil.parseAmount("   ").isEmpty());
        assertTrue(FormatUtil.parseAmount("0").isEmpty());
        assertTrue(FormatUtil.parseAmount("-100").isEmpty());
        assertTrue(FormatUtil.parseAmount("1,00").isEmpty());
        assertTrue(FormatUtil.parseAmount("abc").isEmpty());
        assertTrue(FormatUtil.parseAmount("100x").isEmpty());
        assertTrue(FormatUtil.parseAmount("NaN").isEmpty());
    }

    @Test
    void escapeMiniMessageNeutralizesInjectedTags() {
        assertEquals("", FormatUtil.escapeMiniMessage(null));
        assertEquals("", FormatUtil.escapeMiniMessage(""));

        String malicious = "<red>Evil</red><click:run_command:'/op player'>[Click]</click>";
        String escaped = FormatUtil.escapeMiniMessage(malicious);
        Component parsed = MiniMessage.miniMessage().deserialize("<gray>Item:</gray> " + escaped);
        String plain = PlainTextComponentSerializer.plainText().serialize(parsed);
        assertEquals("Item: " + malicious, plain);
    }

    @Test
    void escapeMiniMessageEscapesBackslashesBeforeClosingTags() {
        assertEquals("Sword\\\\", FormatUtil.escapeMiniMessage("Sword\\"));
        assertEquals("\\<red>Evil\\</red>\\\\", FormatUtil.escapeMiniMessage("<red>Evil</red>\\"));
        assertEquals("a\\\\\\\\b\\\\", FormatUtil.escapeMiniMessage("a\\\\b\\"));

        for (String raw : new String[]{"Sword\\", "<red>Evil</red>\\", "a\\\\b\\"}) {
            String escaped = FormatUtil.escapeMiniMessage(raw);
            Component whiteParsed = MiniMessage.miniMessage().deserialize("<white>" + escaped + "</white>");
            assertEquals(raw, PlainTextComponentSerializer.plainText().serialize(whiteParsed));

            Component grayParsed = MiniMessage.miniMessage().deserialize("<gray>Item: " + escaped + "</gray>");
            assertEquals("Item: " + raw, PlainTextComponentSerializer.plainText().serialize(grayParsed));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "100.0, 0.01, true",
            "100.01, 0.01, true",
            "100.50, 0.01, true",
            "0.01, 0.01, true",
            "1000000000000.0, 0.01, true",
            "0.009, 0.01, false",
            "0.001, 0.01, false",
            "100.001, 0.01, false",
            "100.005, 0.01, false",
            "0.0, 0.01, false",
            "-1.0, 0.01, false",
            "0.0001, 0.0, true",
            "0.0, 0.0, false",
            "100.0, -0.01, false"
    })
    void isValidPrecisionEnforcesStepBoundsAndRejectsSubCentOrInvalidAmounts(
            double amount,
            double minStep,
            boolean expected
    ) {
        assertEquals(expected, FormatUtil.isValidPrecision(amount, minStep));
    }

    @Test
    void isValidPrecisionRejectsNonFiniteNumbers() {
        assertFalse(FormatUtil.isValidPrecision(Double.NaN, 0.01));
        assertFalse(FormatUtil.isValidPrecision(Double.POSITIVE_INFINITY, 0.01));
        assertFalse(FormatUtil.isValidPrecision(100.0, Double.NaN));
        assertFalse(FormatUtil.isValidPrecision(100.0, Double.POSITIVE_INFINITY));
    }

    @Test
    void noItalicDisablesDefaultItalicsWhenAbsent() {
        Component plain = FormatUtil.noItalic(Component.text("Hello"));
        assertEquals(TextDecoration.State.FALSE, plain.decoration(TextDecoration.ITALIC));

        Component explicitItalic = FormatUtil.noItalic(Component.text("Styled").decorate(TextDecoration.ITALIC));
        assertEquals(TextDecoration.State.TRUE, explicitItalic.decoration(TextDecoration.ITALIC));
    }
}
