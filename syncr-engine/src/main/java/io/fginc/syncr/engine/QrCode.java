package io.fginc.syncr.engine;

/**
 * A minimal QR encoder: byte mode, error correction level M, versions 1 to 20. Enough for an
 * invite and deliberately not more.
 *
 * <p>This is owned code rather than a dependency because a sync tool's CLI should not pull a
 * barcode library onto its classpath for one command. The risk of owning it is that a subtly
 * wrong symbol still looks like a QR code to a human, so {@code QrCodeTest} compares every
 * version, and the exact invite lengths, against an independent reference encoder. A symbol that
 * scans is the only evidence that counts here.
 *
 * <p>The format and version information follow the
 * <a href="https://www.nayuki.io/page/qr-code-generator-library">QR Code generator library</a> of
 * Project Nayuki (MIT). Its license text is in NOTICE and has to ship with this class.
 */
public final class QrCode {
    private QrCode() {}

    /**
     * Renders as text for a terminal, two modules per character cell using half blocks, with the
     * quiet zone a scanner needs. Dark modules are drawn dark, so this reads correctly on a light
     * background; a camera pointed at a dark terminal sees an inverted symbol and most scanners
     * refuse it, which is why {@code share} says to use a light background.
     */
    public static String render(byte[] data) {
        boolean[][] m = encode(data);
        int size = m.length;
        int quiet = 4;
        int total = size + 2 * quiet;
        StringBuilder out = new StringBuilder();
        for (int row = 0; row < total; row += 2) {
            for (int column = 0; column < total; column++) {
                boolean upper = dark(m, row - quiet, column - quiet, size);
                boolean lower = dark(m, row + 1 - quiet, column - quiet, size);
                out.append(upper ? (lower ? '\u2588' : '\u2580') : (lower ? '\u2584' : ' '));
            }
            out.append('\n');
        }
        return out.toString();
    }

    /**
     * The same symbol as an SVG, for a browser. One path of squares rather than an image, so it
     * stays sharp at any size and carries no colour of its own: the page decides, and a page that
     * renders it light-on-dark has produced something most readers refuse.
     */
    public static String svg(byte[] data) {
        boolean[][] m = encode(data);
        int size = m.length;
        int quiet = 4;
        int total = size + 2 * quiet;
        StringBuilder path = new StringBuilder();
        for (int row = 0; row < size; row++) {
            for (int column = 0; column < size; column++) {
                if (m[row][column]) {
                    path.append("M")
                            .append(column + quiet)
                            .append(" ")
                            .append(row + quiet)
                            .append("h1v1h-1z");
                }
            }
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + total + " " + total
                + "\" shape-rendering=\"crispEdges\" role=\"img\" aria-label=\"pairing code\">"
                + "<rect width=\"" + total + "\" height=\"" + total + "\" fill=\"#fff\"/>"
                + "<path d=\"" + path + "\" fill=\"#000\"/></svg>";
    }

    private static boolean dark(boolean[][] m, int row, int column, int size) {
        return row >= 0 && row < size && column >= 0 && column < size && m[row][column];
    }

    /** Level M corrects about 15% of a symbol, which survives a phone camera at a screen. */
    private static final int FORMAT_ERROR_LEVEL = 0b00;

    // version, ec codewords per block, then (blocks, data codewords per block) groups.
    // Generated from the specification tables; every version is checked against a
    // reference encoder in QrCodeTest.
    private static final int[][] BLOCKS = {
        {10, 1, 16}, // v1: 16 data codewords
        {16, 1, 28}, // v2: 28 data codewords
        {26, 1, 44}, // v3: 44 data codewords
        {18, 2, 32}, // v4: 64 data codewords
        {24, 2, 43}, // v5: 86 data codewords
        {16, 4, 27}, // v6: 108 data codewords
        {18, 4, 31}, // v7: 124 data codewords
        {22, 2, 38, 2, 39}, // v8: 154 data codewords
        {22, 3, 36, 2, 37}, // v9: 182 data codewords
        {26, 4, 43, 1, 44}, // v10: 216 data codewords
        {30, 1, 50, 4, 51}, // v11: 254 data codewords
        {22, 6, 36, 2, 37}, // v12: 290 data codewords
        {22, 8, 37, 1, 38}, // v13: 334 data codewords
        {24, 4, 40, 5, 41}, // v14: 365 data codewords
        {24, 5, 41, 5, 42}, // v15: 415 data codewords
        {28, 7, 45, 3, 46}, // v16: 453 data codewords
        {28, 10, 46, 1, 47}, // v17: 507 data codewords
        {26, 9, 43, 4, 44}, // v18: 563 data codewords
        {26, 3, 44, 11, 45}, // v19: 627 data codewords
        {26, 3, 41, 13, 42}, // v20: 669 data codewords
    };

    private static final int[][] ALIGNMENT = {
        {}, // v1 has no alignment patterns
        {6, 18}, // v2
        {6, 22}, // v3
        {6, 26}, // v4
        {6, 30}, // v5
        {6, 34}, // v6
        {6, 22, 38}, // v7
        {6, 24, 42}, // v8
        {6, 26, 46}, // v9
        {6, 28, 50}, // v10
        {6, 30, 54}, // v11
        {6, 32, 58}, // v12
        {6, 34, 62}, // v13
        {6, 26, 46, 66}, // v14
        {6, 26, 48, 70}, // v15
        {6, 26, 50, 74}, // v16
        {6, 30, 54, 78}, // v17
        {6, 30, 56, 82}, // v18
        {6, 30, 58, 86}, // v19
        {6, 34, 62, 90}, // v20
    };

    /** Encodes into the smallest version that fits; returns modules[row][column]. */
    public static boolean[][] encode(byte[] data) {
        return encode(data, -1);
    }

    /** {@code forcedMask} of -1 picks the best by penalty; a fixed mask lets a test compare symbols. */
    static boolean[][] encode(byte[] data, int forcedMask) {
        int version = -1;
        for (int candidate = 1; candidate <= BLOCKS.length; candidate++) {
            if (data.length <= byteCapacity(candidate)) {
                version = candidate;
                break;
            }
        }
        if (version < 0) {
            throw new IllegalArgumentException("too long for a QR code at this size: " + data.length + " bytes, limit "
                    + byteCapacity(BLOCKS.length));
        }
        int size = 17 + 4 * version;
        boolean[][] modules = new boolean[size][size];
        boolean[][] reserved = new boolean[size][size];
        functionPatterns(modules, reserved, version);
        byte[] codewords = interleave(dataCodewords(data, version), version);
        placeData(modules, reserved, codewords);
        int mask = forcedMask >= 0 ? forcedMask : bestMask(modules, reserved, version);
        applyMask(modules, reserved, mask);
        formatInformation(modules, mask);
        if (version >= 7) versionInformation(modules, version);
        return modules;
    }

    private static int byteCapacity(int version) {
        int dataCodewords = 0;
        int[] blocks = BLOCKS[version - 1];
        for (int i = 1; i < blocks.length; i += 2) dataCodewords += blocks[i] * blocks[i + 1];
        int countBits = version < 10 ? 8 : 16;
        return (dataCodewords * 8 - 4 - countBits) / 8;
    }

    /** Mode indicator, length, payload, terminator, padding. */
    private static byte[] dataCodewords(byte[] data, int version) {
        int dataCodewords = 0;
        int[] blocks = BLOCKS[version - 1];
        for (int i = 1; i < blocks.length; i += 2) dataCodewords += blocks[i] * blocks[i + 1];
        BitBuffer bits = new BitBuffer(dataCodewords * 8);
        bits.append(0b0100, 4);
        bits.append(data.length, version < 10 ? 8 : 16);
        for (byte b : data) bits.append(b & 0xff, 8);
        bits.append(0, Math.min(4, dataCodewords * 8 - bits.length()));
        while (bits.length() % 8 != 0) bits.append(0, 1);
        boolean pad236 = true;
        while (bits.length() < dataCodewords * 8) {
            bits.append(pad236 ? 0xEC : 0x11, 8);
            pad236 = !pad236;
        }
        return bits.bytes();
    }

    /** Splits into blocks, appends Reed-Solomon parity, then interleaves as the spec requires. */
    private static byte[] interleave(byte[] data, int version) {
        int[] spec = BLOCKS[version - 1];
        int ecPerBlock = spec[0];
        java.util.List<byte[]> dataBlocks = new java.util.ArrayList<>();
        java.util.List<byte[]> ecBlocks = new java.util.ArrayList<>();
        int offset = 0;
        for (int i = 1; i < spec.length; i += 2) {
            for (int block = 0; block < spec[i]; block++) {
                byte[] chunk = java.util.Arrays.copyOfRange(data, offset, offset + spec[i + 1]);
                offset += spec[i + 1];
                dataBlocks.add(chunk);
                ecBlocks.add(ReedSolomon.parity(chunk, ecPerBlock));
            }
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int longest = dataBlocks.stream().mapToInt(b -> b.length).max().orElse(0);
        for (int i = 0; i < longest; i++) {
            for (byte[] block : dataBlocks) if (i < block.length) out.write(block[i]);
        }
        for (int i = 0; i < ecPerBlock; i++) {
            for (byte[] block : ecBlocks) out.write(block[i]);
        }
        return out.toByteArray();
    }

    private static void functionPatterns(boolean[][] modules, boolean[][] reserved, int version) {
        int size = modules.length;
        for (int[] corner : new int[][] {{0, 0}, {size - 7, 0}, {0, size - 7}}) {
            finder(modules, reserved, corner[0], corner[1]);
        }
        // Separators: the quiet ring around each finder, reserved and light.
        for (int[] corner : new int[][] {{0, 0}, {size - 8, 0}, {0, size - 8}}) {
            for (int i = 0; i < 8; i++) {
                for (int j = 0; j < 8; j++) {
                    int r = corner[0] + i;
                    int col = corner[1] + j;
                    if (r < size && col < size) reserved[r][col] = true;
                }
            }
        }
        for (int i = 8; i < size - 8; i++) {
            modules[6][i] = i % 2 == 0;
            modules[i][6] = i % 2 == 0;
            reserved[6][i] = true;
            reserved[i][6] = true;
        }
        int[] centres = ALIGNMENT[version - 1];
        for (int row : centres) {
            for (int column : centres) {
                boolean insideFinder = (row <= 8 && column <= 8)
                        || (row <= 8 && column >= size - 9)
                        || (row >= size - 9 && column <= 8);
                if (!insideFinder) alignment(modules, reserved, row, column);
            }
        }
        modules[size - 8][8] = true; // the always-dark module
        reserved[size - 8][8] = true;
        for (int i = 0; i < 9; i++) {
            reserved[8][i] = true;
            reserved[i][8] = true;
        }
        for (int i = 0; i < 8; i++) {
            reserved[8][size - 1 - i] = true;
            reserved[size - 1 - i][8] = true;
        }
        if (version >= 7) {
            for (int i = 0; i < 6; i++) {
                for (int j = 0; j < 3; j++) {
                    reserved[size - 11 + j][i] = true;
                    reserved[i][size - 11 + j] = true;
                }
            }
        }
    }

    private static void finder(boolean[][] modules, boolean[][] reserved, int row, int column) {
        for (int i = 0; i < 7; i++) {
            for (int j = 0; j < 7; j++) {
                boolean dark = i == 0 || i == 6 || j == 0 || j == 6 || (i >= 2 && i <= 4 && j >= 2 && j <= 4);
                modules[row + i][column + j] = dark;
                reserved[row + i][column + j] = true;
            }
        }
    }

    private static void alignment(boolean[][] modules, boolean[][] reserved, int row, int column) {
        for (int i = -2; i <= 2; i++) {
            for (int j = -2; j <= 2; j++) {
                modules[row + i][column + j] = Math.max(Math.abs(i), Math.abs(j)) != 1;
                reserved[row + i][column + j] = true;
            }
        }
    }

    /** Two modules wide, upward then downward, skipping the vertical timing column. */
    private static void placeData(boolean[][] modules, boolean[][] reserved, byte[] codewords) {
        int size = modules.length;
        int bit = 0;
        boolean upward = true;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int step = 0; step < size; step++) {
                int row = upward ? size - 1 - step : step;
                for (int column : new int[] {right, right - 1}) {
                    if (reserved[row][column]) continue;
                    boolean dark = false;
                    if (bit < codewords.length * 8) {
                        dark = ((codewords[bit / 8] >> (7 - (bit % 8))) & 1) == 1;
                    }
                    modules[row][column] = dark;
                    bit++;
                }
            }
            upward = !upward;
        }
    }

    private static void applyMask(boolean[][] modules, boolean[][] reserved, int mask) {
        for (int row = 0; row < modules.length; row++) {
            for (int column = 0; column < modules.length; column++) {
                if (reserved[row][column]) continue;
                if (maskBit(mask, row, column)) modules[row][column] = !modules[row][column];
            }
        }
    }

    private static boolean maskBit(int mask, int row, int column) {
        return switch (mask) {
            case 0 -> (row + column) % 2 == 0;
            case 1 -> row % 2 == 0;
            case 2 -> column % 3 == 0;
            case 3 -> (row + column) % 3 == 0;
            case 4 -> (row / 2 + column / 3) % 2 == 0;
            case 5 -> row * column % 2 + row * column % 3 == 0;
            case 6 -> (row * column % 2 + row * column % 3) % 2 == 0;
            case 7 -> ((row + column) % 2 + row * column % 3) % 2 == 0;
            default -> throw new IllegalArgumentException("mask " + mask);
        };
    }

    private static int bestMask(boolean[][] modules, boolean[][] reserved, int version) {
        int best = 0;
        int bestPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] trial = new boolean[modules.length][];
            for (int i = 0; i < modules.length; i++) trial[i] = modules[i].clone();
            applyMask(trial, reserved, mask);
            formatInformation(trial, mask);
            if (version >= 7) versionInformation(trial, version);
            int penalty = penalty(trial);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                best = mask;
            }
        }
        return best;
    }

    /** The four penalty rules; lower is easier for a scanner. */
    private static int penalty(boolean[][] m) {
        int size = m.length;
        int score = 0;
        for (int row = 0; row < size; row++) {
            for (int[] line : new int[][] {{0}, {1}}) {
                int run = 1;
                for (int i = 1; i < size; i++) {
                    boolean current = line[0] == 0 ? m[row][i] : m[i][row];
                    boolean previous = line[0] == 0 ? m[row][i - 1] : m[i - 1][row];
                    if (current == previous) {
                        run++;
                    } else {
                        if (run >= 5) score += 3 + (run - 5);
                        run = 1;
                    }
                }
                if (run >= 5) score += 3 + (run - 5);
            }
        }
        for (int row = 0; row < size - 1; row++) {
            for (int column = 0; column < size - 1; column++) {
                boolean a = m[row][column];
                if (a == m[row][column + 1] && a == m[row + 1][column] && a == m[row + 1][column + 1]) score += 3;
            }
        }
        // Rule three: the 1:1:3:1:1 core that a scanner could mistake for a finder, when it
        // has four light modules on one side. The light margin may run off the edge of the
        // symbol, which is why this counts the seven-module core and then looks outward
        // rather than matching eleven modules inside the grid.
        for (int line = 0; line < size; line++) {
            boolean[] row = new boolean[size];
            boolean[] column = new boolean[size];
            for (int i = 0; i < size; i++) {
                row[i] = m[line][i];
                column[i] = m[i][line];
            }
            score += finderLike(row) + finderLike(column);
        }

        int dark = 0;
        for (boolean[] row : m) {
            for (boolean cell : row) {
                if (cell) dark++;
            }
        }
        // Rule four: how far the proportion of dark modules sits from half, measured to the
        // nearer multiple of five. The mask choice is the only thing standing between a valid
        // symbol and one a camera struggles with, so this rule has to be the specification's
        // and not an approximation of it.
        int percent = dark * 100 / (size * size);
        int lower = percent / 5 * 5;
        int upper = lower + 5;
        score += Math.min(Math.abs(lower - 50), Math.abs(upper - 50)) / 5 * 10;
        return score;
    }

    private static final boolean[] FINDER_CORE = {true, false, true, true, true, false, true};

    /** Counts finder-like cores in one row or column, with the light margin allowed off-edge. */
    private static int finderLike(boolean[] line) {
        int size = line.length;
        int score = 0;
        int index = 0;
        while (index + FINDER_CORE.length <= size) {
            boolean core = true;
            for (int i = 0; i < FINDER_CORE.length && core; i++) core = line[index + i] == FINDER_CORE[i];
            if (!core) {
                index++;
                continue;
            }
            boolean lightBefore = true;
            for (int i = Math.max(0, index - 4); i < index; i++) lightBefore &= !line[i];
            boolean lightAfter = true;
            int after = index + FINDER_CORE.length;
            for (int i = after; i < Math.min(size, after + 4); i++) lightAfter &= !line[i];
            if (lightBefore || lightAfter) {
                score += 40;
                index += FINDER_CORE.length;
            } else {
                // The trailing dark run can start another core four modules along.
                index += 4;
            }
        }
        return score;
    }

    private static void formatInformation(boolean[][] modules, int mask) {
        int size = modules.length;
        int data = (FORMAT_ERROR_LEVEL << 3) | mask;
        int remainder = data;
        for (int i = 0; i < 10; i++) remainder = (remainder << 1) ^ ((remainder >>> 9) * 0b10100110111);
        int bits = ((data << 10) | remainder) ^ 0b101010000010010;
        // The first copy runs down column 8 and then left along row 8; the second copy runs
        // up column 8 from the bottom and right along row 8. Swapping the two axes produces a
        // symbol that still looks like a QR code and decodes as nothing.
        for (int i = 0; i <= 5; i++) modules[i][8] = ((bits >>> i) & 1) == 1;
        modules[7][8] = ((bits >>> 6) & 1) == 1;
        modules[8][8] = ((bits >>> 7) & 1) == 1;
        modules[8][7] = ((bits >>> 8) & 1) == 1;
        for (int i = 9; i <= 14; i++) modules[8][14 - i] = ((bits >>> i) & 1) == 1;
        for (int i = 0; i <= 7; i++) modules[8][size - 1 - i] = ((bits >>> i) & 1) == 1;
        for (int i = 8; i <= 14; i++) modules[size - 15 + i][8] = ((bits >>> i) & 1) == 1;
        modules[size - 8][8] = true;
    }

    private static void versionInformation(boolean[][] modules, int version) {
        int size = modules.length;
        int remainder = version;
        for (int i = 0; i < 12; i++) remainder = (remainder << 1) ^ ((remainder >>> 11) * 0b1111100100101);
        int bits = (version << 12) | remainder;
        for (int i = 0; i < 18; i++) {
            boolean dark = ((bits >>> i) & 1) == 1;
            modules[size - 11 + i % 3][i / 3] = dark;
            modules[i / 3][size - 11 + i % 3] = dark;
        }
    }

    /** A growable bit string; QR data is not byte aligned until the very end. */
    private static final class BitBuffer {
        private final byte[] bytes;
        private int length;

        BitBuffer(int capacityBits) {
            bytes = new byte[(capacityBits + 7) / 8];
        }

        void append(int value, int bits) {
            for (int i = bits - 1; i >= 0; i--) {
                int bit = (value >>> i) & 1;
                if (bit == 1) bytes[length / 8] |= (byte) (1 << (7 - (length % 8)));
                length++;
            }
        }

        int length() {
            return length;
        }

        byte[] bytes() {
            return bytes;
        }
    }

    /** Reed-Solomon over GF(256) with the QR primitive polynomial. */
    private static final class ReedSolomon {
        private static final int[] EXP = new int[512];
        private static final int[] LOG = new int[256];

        static {
            int x = 1;
            for (int i = 0; i < 255; i++) {
                EXP[i] = x;
                LOG[x] = i;
                x <<= 1;
                if ((x & 0x100) != 0) x ^= 0x11d;
            }
            for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
        }

        static byte[] parity(byte[] data, int count) {
            int[] generator = generator(count);
            int[] remainder = new int[count];
            for (byte b : data) {
                int factor = (b & 0xff) ^ remainder[0];
                System.arraycopy(remainder, 1, remainder, 0, count - 1);
                remainder[count - 1] = 0;
                if (factor != 0) {
                    for (int i = 0; i < count; i++) {
                        remainder[i] ^= EXP[LOG[generator[i]] + LOG[factor]];
                    }
                }
            }
            byte[] out = new byte[count];
            for (int i = 0; i < count; i++) out[i] = (byte) remainder[i];
            return out;
        }

        private static int[] generator(int count) {
            int[] result = {1};
            for (int i = 0; i < count; i++) {
                int[] next = new int[result.length + 1];
                for (int j = 0; j < result.length; j++) {
                    next[j] ^= result[j];
                    next[j + 1] ^= EXP[LOG[result[j]] + i];
                }
                result = next;
            }
            return java.util.Arrays.copyOfRange(result, 1, result.length);
        }
    }
}
