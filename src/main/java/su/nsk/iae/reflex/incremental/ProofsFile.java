package su.nsk.iae.reflex.incremental;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A proofs file of the kind tools/check-with-isabelle.sh replays - one condition per line,
 * {@code <condition>\t<proof>}, with {@code @alias = <proof>} for a proof used more than
 * once and {@code #} comments - read so its proofs can be written into the condition files
 * themselves, where they are kept from then on.
 *
 * <p>A condition is named as the file names it: its kind and number, {@code VC7},
 * {@code LOOPSTEP16}, which is what the numbered naming of the files still gives.
 */
public final class ProofsFile {

    private ProofsFile() {
    }

    /** The proof recorded for each condition, aliases resolved. */
    public static Map<String, String> read(Path file) {
        Map<String, String> aliases = new LinkedHashMap<>();
        Map<String, String> proofs = new LinkedHashMap<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                if (trimmed.startsWith("@")) {
                    int equals = trimmed.indexOf('=');
                    if (equals > 0) {
                        aliases.put(trimmed.substring(1, equals).strip(), trimmed.substring(equals + 1).strip());
                    }
                    continue;
                }
                int tab = line.indexOf('\t');
                if (tab < 0) {
                    continue;
                }
                String proof = line.substring(tab + 1).strip();
                if (proof.startsWith("@")) {
                    proof = aliases.getOrDefault(proof.substring(1), proof);
                }
                proofs.put(line.substring(0, tab).strip(), proof);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
        return proofs;
    }
}
