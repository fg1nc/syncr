package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Locale;

/**
 * When a volume gives two sibling names one directory entry. Callers only ask
 * about names with equal {@link #fold} keys, which is every pair a volume in
 * use is known to join.
 */
interface NamingRule {

    boolean same(String a, String b);

    /** Names differ in case freely; only the Unicode normalization form is ignored. */
    NamingRule CASE_SENSITIVE =
            (a, b) -> Normalizer.normalize(a, Normalizer.Form.NFC).equals(Normalizer.normalize(b, Normalizer.Form.NFC));

    /** Names that differ only in case or normalization form are one entry, with full case folding. */
    NamingRule CASE_INSENSITIVE = (a, b) -> fold(a).equals(fold(b));

    /**
     * What the volume holding {@code directory} really does, asked of the volume
     * itself: case rules and Unicode tables differ between filesystems, and
     * between directories of one filesystem. Each question creates an entry in
     * {@code directory} and removes it before returning. When the volume cannot
     * be asked the names are taken to collide, so that neither is ever lost.
     */
    static NamingRule of(Path directory) {
        return (a, b) -> {
            try {
                Path probe = Files.createTempDirectory(directory, ".syncr-probe-");
                try {
                    Path first = Files.createFile(probe.resolve(a));
                    try {
                        return Files.exists(probe.resolve(b), LinkOption.NOFOLLOW_LINKS);
                    } finally {
                        Files.delete(first);
                    }
                } finally {
                    Files.delete(probe);
                }
            } catch (IOException e) {
                return true;
            }
        };
    }

    /** One key for every spelling some volume could join; it joins more than any single volume does. */
    static String fold(String name) {
        String s = Normalizer.normalize(name, Normalizer.Form.NFD);
        // Three passes: some letters meet only after going down, up and down again.
        s = s.toLowerCase(Locale.ROOT).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
        return Normalizer.normalize(s, Normalizer.Form.NFC);
    }
}
