package su.nsk.iae.reflex.incremental;

import su.nsk.iae.reflex.vc.VcWriter;
import su.nsk.iae.reflex.smt.SmtSolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The status of every condition in an output folder: a {@link ConditionStatus} line in each
 * condition file, and {@code VerificationStatus.txt} beside them, which lists every condition -
 * those the solver proved whole, whose files are not written, as well - and the options the
 * folder was generated with, so {@code --recheck} can generate the same conditions again.
 *
 * <pre>
 * options x=states t=quantified a=true names=numbered
 * HandDryer_VC0 proved fp=c9495286caf548a9 smt=2 nofile all=solver
 * HandDryer_VC1 open fp=0d2f6a91be33c4e7 smt=2 constants=solver req_0=isabelle req_1=open
 * </pre>
 */
public final class Statuses {

    public static final String FILE = "VerificationStatus.txt";
    private static final String OPTIONS = "options ";

    private Statuses() {
    }

    /**
     * What earlier runs found that still holds, by condition and part: what each file's status
     * line vouches for ({@link ConditionStatus#trusted}), and for a condition the solver proved
     * whole, what {@code VerificationStatus.txt} says of it, if it was said of the same
     * fingerprint.
     */
    public static Map<String, Map<String, ConditionStatus.Part>> trusted(Path destination, String program,
                                                                        List<VcWriter.Written> written) {
        String environment = VerificationGate.environment(destination, program);
        Map<String, String> wholeBySolver = wholeBySolver(destination);
        Map<String, Map<String, ConditionStatus.Part>> kept = new LinkedHashMap<>();
        for (VcWriter.Written w : written) {
            Map<String, ConditionStatus.Part> parts = new LinkedHashMap<>(
                    ConditionStatus.trusted(destination.resolve(w.name() + ".thy"), w.fingerprint(), environment));
            if (ConditionStatus.shortFingerprint(w.fingerprint()).equals(wholeBySolver.get(w.name()))) {
                parts.put(VerificationGate.WHOLE, ConditionStatus.Part.SOLVER);
            }
            if (!parts.isEmpty()) {
                kept.put(w.name(), parts);
            }
        }
        return kept;
    }

    /** The options the folder's conditions were generated with, as {@code VerificationStatus.txt} records them. */
    public static Optional<String> options(Path destination) {
        Path file = destination.resolve(FILE);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        return read(file).lines().filter(line -> line.startsWith(OPTIONS))
                .map(line -> line.substring(OPTIONS.length()).trim()).findFirst();
    }

    /**
     * Writes every condition's status: into its file, where it has one, and into
     * {@code VerificationStatus.txt}.
     */
    public static void write(Path destination, String program, List<VcWriter.Written> written,
                             Map<String, List<VerificationGate.PartStanding>> standing, String options) {
        String environment = VerificationGate.environment(destination, program);
        StringBuilder all = new StringBuilder("Status of the conditions of ").append(program)
                .append(", as last decided; each condition file says the same in its STATUS line.\n")
                .append("solver and isabelle are proved; failed, unchecked and open are not.\n")
                .append(OPTIONS).append(options).append('\n');
        for (VcWriter.Written w : written) {
            List<VerificationGate.PartStanding> parts = standing.get(w.name());
            if (parts == null) {
                continue;
            }
            String fingerprint = ConditionStatus.shortFingerprint(w.fingerprint());
            Path file = destination.resolve(w.name() + ".thy");
            Map<String, ConditionStatus.Part> byPart = new LinkedHashMap<>();
            parts.forEach(part -> byPart.put(part.name(), part.status()));
            boolean whole = parts.size() == 1 && parts.get(0).name().equals("all");
            if (Files.exists(file)) {
                String text = read(file);
                VcFile vc = VcFile.parse(file, text);
                if (vc != null && vc.version() == 2) {
                    if (whole) {
                        // Proved whole by the solver, though its file is there: every part is.
                        ConditionStatus.Part status = parts.get(0).status();
                        byPart.clear();
                        vc.parts().forEach(part -> byPart.put(part.name(), status));
                    }
                    ConditionStatus status = new ConditionStatus(fingerprint,
                            ConditionStatus.fileHash(text, environment), byPart);
                    ConditionStatus.write(file, status);
                    all.append(w.name()).append(status.proved() ? " proved" : " open").append(" fp=").append(fingerprint)
                            .append(" smt=").append(SmtSolver.CACHE_EPOCH);
                    byPart.forEach((part, s) -> all.append(' ').append(part).append('=').append(s.word()));
                    all.append('\n');
                    continue;
                }
            }
            boolean proved = parts.stream().allMatch(part -> part.status().proved());
            all.append(w.name()).append(proved ? " proved" : " open").append(" fp=").append(fingerprint)
                    .append(" smt=").append(SmtSolver.CACHE_EPOCH).append(" nofile");
            byPart.forEach((part, s) -> all.append(' ').append(part).append('=').append(s.word()));
            all.append('\n');
        }
        ProofKeeper.writeIfChanged(destination.resolve(FILE), all.toString());
    }

    /** The conditions {@code VerificationStatus.txt} says the solver proved whole, with their fingerprints. */
    private static Map<String, String> wholeBySolver(Path destination) {
        Map<String, String> proved = new LinkedHashMap<>();
        Path file = destination.resolve(FILE);
        if (!Files.exists(file)) {
            return proved;
        }
        for (String line : read(file).lines().toList()) {
            String[] words = line.split(" ");
            if (words.length == 6 && words[1].equals("proved") && words[2].startsWith("fp=")
                    && words[3].equals("smt=" + SmtSolver.CACHE_EPOCH)
                    && words[4].equals("nofile") && words[5].equals("all=solver")) {
                proved.put(words[0], words[2].substring(3));
            }
        }
        return proved;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
