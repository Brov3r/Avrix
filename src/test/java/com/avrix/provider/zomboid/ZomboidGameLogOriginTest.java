package com.avrix.provider.zomboid;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies prefix-free production output and immediate neutral stack continuation markers.
 */
class ZomboidGameLogOriginTest {

    @Test
    void shouldStripCategoryAndCallerWithoutChangingSeverityOverrides() {
        List<String> warnings = new ArrayList<>();
        List<String> other = new ArrayList<>();
        var parser = ZomboidLogLineParser.forGameOutput(other::add, warnings::add, other::add,
                other::add, other::add, other::add);
        parser.accept("LOG : Script f:1234 at VehicleScript.Loaded > WARN: incorrect extents");
        assertThat(warnings).containsExactly("incorrect extents");
        assertThat(other).isEmpty();
    }

    @Test
    void shouldStripGeneralFrameZeroHeadersWithoutAddingPrefixes() {
        List<String> infos = new ArrayList<>();
        List<String> other = new ArrayList<>();
        var parser = ZomboidLogLineParser.forGameOutput(other::add, other::add, infos::add,
                other::add, other::add, other::add);
        parser.accept("LOG : General f:0> Привет, мир!");
        parser.accept("LOG : General f:0,1765550000000> Игра готова");
        assertThat(infos).containsExactly("Привет, мир!", "Игра готова");
        assertThat(other).isEmpty();
    }

    @Test
    void shouldMarkStackFramesAndKeepEveryLineImmediatelyVisible() {
        List<String> errors = new ArrayList<>();
        var parser = ZomboidLogLineParser.forGameOutput(errors::add, errors::add, errors::add,
                errors::add, errors::add, errors::add);
        parser.accept("ERROR : WorldGen > Exception thrown");
        assertThat(errors).hasSize(1);
        parser.accept("\tat zombie.iso.IsoWorld.init(IsoWorld.java:42)");
        assertThat(errors).hasSize(2);
        parser.accept("Caused by: java.lang.IllegalStateException: missing property");
        assertThat(errors).containsExactly("Exception thrown",
                "[stack] \tat zombie.iso.IsoWorld.init(IsoWorld.java:42)",
                "[stack] Caused by: java.lang.IllegalStateException: missing property");
    }

    @Test
    void shouldLeaveUnrecognizedOutputUnattributed() {
        List<String> lines = new ArrayList<>();
        var parser = ZomboidLogLineParser.forGameOutput(lines::add, lines::add, lines::add,
                lines::add, lines::add, lines::add);
        parser.accept("Привет 🌍");
        parser.accept("at plugin startup");
        parser.accept("[Plugin] literal message");
        assertThat(lines).containsExactly("Привет 🌍", "at plugin startup", "[Plugin] literal message");
    }

    @Test
    void shouldUseTheSameNeutralStackMarkerWithAndWithoutAHeader() {
        List<String> lines = new ArrayList<>();
        var parser = ZomboidLogLineParser.forGameOutput(lines::add, lines::add, lines::add,
                lines::add, lines::add, lines::add);
        String frame = "at zombie.iso.IsoWorld.init(IsoWorld.java:42)";
        parser.accept("ERROR : WorldGen f:0 at IsoWorld.init > " + frame);
        parser.accept(frame);
        assertThat(lines).containsExactly("[stack] " + frame, "[stack] " + frame);
    }

    @Test
    void shouldLeaveLargeNonHeaderWhitespaceRunsUntouched() {
        List<String> lines = new ArrayList<>();
        var parser = ZomboidLogLineParser.forGameOutput(lines::add, lines::add, lines::add,
                lines::add, lines::add, lines::add);
        String padding = " ".repeat(512 * 1024);
        String withoutArrow = "INFO : " + padding + "plugin diagnostic";
        String invalidHeader = "INFO : " + padding + "plugin diagnostic > detail";

        parser.accept(withoutArrow);
        parser.accept(invalidHeader);

        assertThat(lines).containsExactly(withoutArrow, invalidHeader);
    }
}
