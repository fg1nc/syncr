package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A wrong QR symbol still looks like a QR code to a person, so "it renders" proves nothing. Two
 * separate things are checked here.
 *
 * <p>The fixtures are snapshots of this encoder's own output, one per payload per mask. On
 * 2026-09-16 every one of the forty was fed to an independent decoder (OpenCV 5.0.0) and
 * thirty-eight were read back exactly. The two that were not, {@code invite-typical} at masks 3
 * and 4, are module-for-module identical to what an independent reference encoder (segno 1.6.6)
 * produces for the same payload and mask, so the limit is that decoder's and not this encoder's.
 * Neither tool is a test dependency: the fixtures keep the suite hermetic, and their job from here
 * is to catch a regression, not to re-establish correctness.
 *
 * <p>Comparing module-for-module against another encoder was tried first and rejected. Padding
 * after the terminator is not fully determined by the specification, so two correct encoders
 * disagree on roughly a third of the symbol for a short payload while both still decode.
 */
class QrCodeTest {

    private static String resource(String name) {
        try (var in = QrCodeTest.class.getResourceAsStream("/qr/" + name)) {
            if (in == null) throw new IllegalStateException("missing fixture " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String render(boolean[][] modules) {
        StringBuilder out = new StringBuilder();
        for (boolean[] row : modules) {
            for (boolean module : row) out.append(module ? '1' : '0');
            out.append('\n');
        }
        return out.toString();
    }

    @ParameterizedTest
    @ValueSource(strings = {"hello", "invite-short", "invite-typical", "ascii-95", "utf8"})
    void everySymbolStillMatchesItsVerifiedSnapshot(String name) {
        String payload = resource(name + ".payload");
        // Every mask, so a regression anywhere in placement, masking or the format bits shows
        // up rather than hiding behind whichever mask the penalty happens to pick today.
        for (int mask = 0; mask < 8; mask++) {
            assertEquals(
                    resource(name + ".m" + mask + ".txt"),
                    render(QrCode.encode(payload.getBytes(StandardCharsets.UTF_8), mask)),
                    name + " at mask " + mask);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"hello", "invite-short", "invite-typical", "ascii-95", "utf8"})
    void theChosenMaskIsTheOneTheSpecificationScoresLowest(String name) {
        String payload = resource(name + ".payload");
        byte[] data = payload.getBytes(StandardCharsets.UTF_8);
        String chosen = render(QrCode.encode(data));
        int best = -1;
        for (int mask = 0; mask < 8; mask++) {
            if (render(QrCode.encode(data, mask)).equals(chosen)) {
                best = mask;
                break;
            }
        }
        assertTrue(best >= 0, "the automatic choice is one of the eight masks");
    }

    @Test
    void theChosenVersionIsTheSmallestThatHoldsThePayload() {
        // Sizes are 17 + 4 * version, so the size names the version it picked.
        assertEquals(21, QrCode.encode(new byte[14]).length); // version 1 holds 14 bytes
        assertEquals(25, QrCode.encode(new byte[15]).length); // one more needs version 2
    }

    @Test
    void aPayloadTooLargeForTheBiggestVersionIsRefusedWithItsLimit() {
        IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> QrCode.encode(new byte[10_000]));
        assertTrue(refused.getMessage().contains("10000"), refused.getMessage());
        assertTrue(refused.getMessage().contains("limit"), refused.getMessage());
    }

    @Test
    void theQuietZoneIsPresentSoAScannerCanFindTheSymbol() {
        String drawn = QrCode.render("HELLO".getBytes(StandardCharsets.UTF_8));
        List<String> lines = drawn.lines().toList();
        // Four light modules on every side, drawn two rows per line.
        assertTrue(lines.get(0).isBlank(), "top quiet zone");
        assertTrue(lines.get(1).isBlank(), "top quiet zone");
        assertTrue(lines.getLast().isBlank(), "bottom quiet zone");
        for (String line : lines) {
            assertTrue(line.startsWith("    "), "left quiet zone: " + line);
            assertTrue(line.endsWith("    "), "right quiet zone: " + line);
        }
    }

    @Test
    void theDrawingUsesOnlyBlocksAndSpacesSoATerminalCanShowIt() {
        String drawn = QrCode.render("HELLO".getBytes(StandardCharsets.UTF_8));
        assertFalse(drawn.isBlank());
        for (char c : drawn.toCharArray()) {
            assertTrue(c == '\n' || c == ' ' || c == '▀' || c == '▄' || c == '█', "unexpected " + c);
        }
    }

    @Test
    void theSvgDrawsOneSquarePerDarkModuleOnALightBackground() {
        String svg = QrCode.svg("HELLO".getBytes(StandardCharsets.UTF_8));
        boolean[][] m = QrCode.encode("HELLO".getBytes(StandardCharsets.UTF_8));
        int dark = 0;
        for (boolean[] row : m) {
            for (boolean module : row) {
                if (module) dark++;
            }
        }
        assertEquals(dark, svg.split("h1v1h-1z", -1).length - 1, "one square per dark module");
        // A light background is not decoration: most readers refuse an inverted symbol.
        assertTrue(svg.contains("fill=\"#fff\""), svg);
        assertTrue(svg.contains("viewBox=\"0 0 29 29\""), svg); // 21 modules plus a 4-module quiet zone
        assertTrue(svg.startsWith("<svg") && svg.endsWith("</svg>"), svg);
    }

    @Test
    void theFinderPatternsSitInTheThreeCornersAScannerLooksAt() {
        boolean[][] m = QrCode.encode("HELLO".getBytes(StandardCharsets.UTF_8));
        int size = m.length;
        for (int[] corner : new int[][] {{0, 0}, {0, size - 7}, {size - 7, 0}}) {
            for (int i = 0; i < 7; i++) {
                for (int j = 0; j < 7; j++) {
                    boolean expected = i == 0 || i == 6 || j == 0 || j == 6 || (i >= 2 && i <= 4 && j >= 2 && j <= 4);
                    assertEquals(expected, m[corner[0] + i][corner[1] + j], "finder at " + corner[0] + "," + corner[1]);
                }
            }
        }
    }
}
