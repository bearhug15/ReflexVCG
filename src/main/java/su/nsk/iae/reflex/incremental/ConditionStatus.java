package su.nsk.iae.reflex.incremental;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a condition file says of itself: whether each of its parts is proved, and by what. One
 * comment line right after {@code begin}:
 *
 * <pre>
 * (* STATUS open fp=9f3c... file=7ab1... smt=2 constants=solver req_0=isabelle req_1=unchecked req_2=open *)
 * </pre>
 *
 * <ul>
 *   <li>{@code solver} - cvc5 proved it, against the condition {@code fp} names;</li>
 *   <li>{@code isabelle} - Isabelle built the proof in the file, and the check found it
 *       proves the generated statement with no {@code sorry} and no axiom of its own;</li>
 *   <li>{@code failed} - the file holds a proof that check did not accept;</li>
 *   <li>{@code unchecked} - the file holds a proof no Isabelle has built yet;</li>
 *   <li>{@code open} - {@code sorry}.</li>
 * </ul>
 *
 * <p>The line is a record, never a proof. {@code fp} is the fingerprint of the condition it was
 * written for, so a line left in a file whose condition has changed since says nothing.
 * {@code file} is a hash of the file and the theories beneath it as Isabelle built them: an
 * {@code isabelle} is believed only while neither changed. {@code --check} believes none of it
 * and builds again; {@code --recheck} keeps what still holds and builds the rest.
 * Solver statuses additionally require the current SMT safety epoch; legacy Isabelle
 * statuses retain their original file/environment checks. Carrying a line never upgrades it.
 */
public record ConditionStatus(String fingerprint, String fileHash, Map<String, Part> parts, String solverEpoch) {

    /** New decisions use the current safety epoch; reading/carrying legacy lines preserves null. */
    public ConditionStatus(String fingerprint, String fileHash, Map<String, Part> parts) {
        this(fingerprint, fileHash, parts, su.nsk.iae.reflex.smt.SmtSolver.CACHE_EPOCH);
    }

    public boolean currentSolverEpoch() {
        return su.nsk.iae.reflex.smt.SmtSolver.CACHE_EPOCH.equals(solverEpoch);
    }

    /** A part's standing, as the line spells it. */
    public enum Part {
        SOLVER, ISABELLE, FAILED, UNCHECKED, OPEN;

        public boolean proved() {
            return this == SOLVER || this == ISABELLE;
        }

        public String word() {
            return name().toLowerCase();
        }

        static Part of(String word) {
            return valueOf(word.toUpperCase());
        }
    }

    private static final Pattern LINE = Pattern.compile(
            "\\(\\* STATUS (?:proved|open) fp=([0-9a-f]+) file=([0-9a-f]+|-)(?: smt=([0-9]+))?((?: [^ =*]+=[a-z]+)*) \\*\\)\\n");
    private static final String GENERATED = "(* GENERATED ";

    /** Whether every part is proved. */
    public boolean proved() {
        return !parts.isEmpty() && parts.values().stream().allMatch(part ->
                part == Part.ISABELLE || (part == Part.SOLVER && currentSolverEpoch()));
    }

    public String line() {
        StringBuilder line = new StringBuilder("(* STATUS ").append(proved() ? "proved" : "open")
                .append(" fp=").append(fingerprint).append(" file=").append(fileHash == null ? "-" : fileHash);
        if (solverEpoch != null) line.append(" smt=").append(solverEpoch);
        parts.forEach((part, status) -> line.append(' ').append(part).append('=').append(status.word()));
        return line.append(" *)\n").toString();
    }

    /** The status a file's text carries, if it has one before its header. */
    public static Optional<ConditionStatus> read(String text) {
        int header = text.indexOf(GENERATED);
        Matcher matcher = LINE.matcher(text);
        if (!matcher.find() || (header >= 0 && matcher.start() > header)) {
            return Optional.empty();
        }
        Map<String, Part> parts = new LinkedHashMap<>();
        for (String entry : matcher.group(4).trim().split(" ")) {
            int equals = entry.indexOf('=');
            if (equals > 0) {
                try {
                    parts.put(entry.substring(0, equals), Part.of(entry.substring(equals + 1)));
                } catch (IllegalArgumentException e) {
                    return Optional.empty();
                }
            }
        }
        String file = matcher.group(2);
        return Optional.of(new ConditionStatus(matcher.group(1), file.equals("-") ? null : file, parts, matcher.group(3)));
    }

    /** The text with this status as its line: in place of the one it has, or right after {@code begin}. */
    public static String with(String text, ConditionStatus status) {
        String without = without(text);
        int begin = without.indexOf("\nbegin\n");
        if (begin < 0) {
            return text;
        }
        int at = begin + "\nbegin\n".length();
        return without.substring(0, at) + status.line() + without.substring(at);
    }

    /** The text without its status line. */
    public static String without(String text) {
        int header = text.indexOf(GENERATED);
        Matcher matcher = LINE.matcher(text);
        if (!matcher.find() || (header >= 0 && matcher.start() > header)) {
            return text;
        }
        return text.substring(0, matcher.start()) + text.substring(matcher.end());
    }

    /**
     * New content for a file, given the status line the file had: the line is kept, so a
     * condition that did not change is not rewritten for want of it. Whatever generation then
     * decides replaces it in the same run, and a line kept for a condition that did change
     * names the old fingerprint, so it is not believed meanwhile.
     */
    public static String carried(String oldText, String content) {
        if (oldText == null || read(content).isPresent()) {
            return content;
        }
        return read(oldText).map(status -> with(content, status)).orElse(content);
    }

    /**
     * What a file is, for the hash an {@code isabelle} is kept under: its text without the
     * status line and the comments between {@code begin} and the header - the solver's note -
     * and the theories it is built on. Anything other than comments there stays in.
     */
    public static String fileHash(String text, String environment) {
        return Hashing.prefix("S1\n" + content(text) + "\n" + environment, 16);
    }

    /** The text without the comments that may stand between {@code begin} and the header. */
    public static String content(String text) {
        String without = without(text);
        int begin = without.indexOf("\nbegin\n");
        int header = without.indexOf(GENERATED);
        if (begin < 0 || header < begin) {
            return without;
        }
        int from = begin + "\nbegin\n".length();
        String zone = without.substring(from, header);
        if (!Canonical.withoutComments(zone).isBlank()) {
            return without;
        }
        return without.substring(0, from) + without.substring(header);
    }

    /** The fingerprint as a status line abbreviates it. */
    public static String shortFingerprint(String fingerprint) {
        return fingerprint == null ? "-" : fingerprint.substring(0, Math.min(16, fingerprint.length()));
    }

    /**
     * What a file's status line still vouches for: the parts the solver proved, if the line was
     * written for the condition the file now holds, and the parts Isabelle proved, if the file
     * and the theories beneath it are as they were when it did.
     */
    public static Map<String, Part> trusted(Path file, String fingerprint, String environment) {
        Map<String, Part> kept = new LinkedHashMap<>();
        if (!Files.exists(file)) {
            return kept;
        }
        String text = read(file);
        Optional<ConditionStatus> status = read(text);
        if (status.isEmpty() || !status.get().fingerprint().equals(shortFingerprint(fingerprint))) {
            return kept;
        }
        boolean same = fileHash(text, environment).equals(status.get().fileHash());
        status.get().parts().forEach((part, standing) -> {
            if ((standing == Part.SOLVER && status.get().currentSolverEpoch()) || (standing == Part.ISABELLE && same)) {
                kept.put(part, standing);
            }
        });
        return kept;
    }

    /** Writes a status into a file, if it differs from the one there. */
    public static void write(Path file, ConditionStatus status) {
        String text = read(file);
        String updated = with(text, status);
        if (!updated.equals(text)) {
            ProofKeeper.writeIfChanged(file, updated);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
