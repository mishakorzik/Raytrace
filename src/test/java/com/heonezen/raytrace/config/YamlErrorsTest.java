package com.heonezen.raytrace.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// A config.yml that cannot be read is reported with its line and, for the usual mistakes, what causes them.
class YamlErrorsTest {

    private static String explain(String text) {
        InvalidConfigurationException error = assertThrows(InvalidConfigurationException.class, () -> new YamlConfiguration().loadFromString(text));
        return YamlErrors.explain(error);
    }

    @Test
    void aCommentThatLostItsHashIsNamedWithItsLine() {
        // An editor broke a long comment in two: the second half has no '#'.
        String message = explain("# Raytrace\n# How it works: every player gets fake terrain underground, and only the parts they\ncould really see become real for them.\n\nworlds:\n  \"minecraft:overworld\":\n    enabled: true\n");
        assertTrue(message.contains("line 5"), message);
        assertTrue(message.contains("lost its '#'"), message);
    }

    @Test
    void theWayItWasReportedOnAServer() {
        // A broken header line followed by more comments: the parser ends the document there and stops at worlds:.
        String message = explain("# Raytrace\n#\n# How it works: every player gets fake terrain\nunderground, and only what they see becomes real.\n#\n# Every option below says what it does.\n\nworlds:\n  world:\n    enabled: true\n");
        assertTrue(message.contains("expected '<document start>'") && message.contains("line 8"), message);
        assertTrue(message.contains("lost its '#'"), message);
    }

    @Test
    void aBrokenLineInsideASectionIsNamedToo() {
        String message = explain("worlds:\n  \"minecraft:overworld\":\n    # Turns the protection on or off\n    in this world.\n    enabled: true\n");
        assertTrue(message.contains("lost its '#'"), message);
    }

    @Test
    void tabsAndAColonGetTheirOwnHint() {
        // Bukkit takes the last of an option written twice, so that is no error here.
        assertTrue(explain("worlds:\n\t\"minecraft:overworld\":\n    enabled: true\n").contains("spaces only"));
        assertTrue(explain("worlds: a: b\n").contains("in quotes"));
    }

    @Test
    void anUnknownProblemIsStillReportedWithoutAHint() {
        assertNull(YamlErrors.hint("something else went wrong"));
        assertTrue(YamlErrors.explain(new java.io.IOException("Access is denied")).contains("Access is denied"));
    }
}
