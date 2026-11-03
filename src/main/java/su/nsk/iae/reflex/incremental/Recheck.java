package su.nsk.iae.reflex.incremental;

import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * {@code --recheck}: after proving some conditions by hand, find out which are proved now,
 * without generating anything anew.
 *
 * <p>The conditions are generated again into a folder of their own, only to know what the
 * printed ones must say. If any printed file is not what the program generates - a theory
 * beneath the conditions edited, a condition edited outside its proof blocks, one missing or
 * one too many, the program changed since - nothing is checked and nothing is written: the
 * folder has to be generated again first, which keeps every proof in it. Otherwise each part
 * whose status line still says it is proved keeps that standing, every other part holding a
 * proof is built by Isabelle and judged as {@link VerificationGate} judges it, and every
 * status line is brought up to date.
 *
 * <p>What a status line vouches for is taken as given here: a part the solver proved when the
 * file was generated, and one Isabelle accepted from a file that has not changed since.
 * {@code --check} takes nothing as given.
 */
public final class Recheck {

    private Recheck() {
    }

    /**
     * @param destination the printed conditions
     * @param regenerated where they were generated again
     * @param written     the conditions generated again
     * @param expected    each one's file with every proof at {@code sorry}, by name
     * @param options     the options they were generated again with
     */
    public static VerificationGate.Verdict run(Path destination, Path regenerated, String program,
                                               List<VcWriter.Written> written, Map<String, String> expected,
                                               String options, Optional<? extends Kernel> kernel, long seconds) {
        List<String> differences = differences(destination, regenerated, program, written, expected);
        if (!differences.isEmpty()) {
            StringBuilder report = new StringBuilder("Recheck of ").append(program)
                    .append(": NOT CHECKED - the files in the folder are not what the program generates")
                    .append(" (options ").append(options).append(")\n\n");
            differences.forEach(d -> report.append("  ").append(d).append('\n'));
            report.append("\nGenerate the conditions again (without --recheck): every proof in the files is kept,\n")
                    .append("and the statuses are brought up to date. Then --recheck again, or --check.\n");
            return new VerificationGate.Verdict(false, written.size(), 0, written.size(), report.toString(), Map.of());
        }
        Map<String, Map<String, ConditionStatus.Part>> kept = Statuses.trusted(destination, program, written);
        VerificationGate.Verdict verdict = VerificationGate.check(destination, program, written, expected, Map.of(),
                kept, kernel, null, 0, seconds);
        Statuses.write(destination, program, written, verdict.standing(), options);

        int keptParts = 0;
        int checked = 0;
        int accepted = 0;
        for (Map.Entry<String, List<VerificationGate.PartStanding>> entry : verdict.standing().entrySet()) {
            Map<String, ConditionStatus.Part> before = kept.getOrDefault(entry.getKey(), Map.of());
            for (VerificationGate.PartStanding part : entry.getValue()) {
                if (before.containsKey(part.name()) || before.containsKey(VerificationGate.WHOLE)) {
                    keptParts++;
                } else if (part.status() == ConditionStatus.Part.ISABELLE || part.status() == ConditionStatus.Part.FAILED) {
                    checked++;
                    if (part.status() == ConditionStatus.Part.ISABELLE) {
                        accepted++;
                    }
                }
            }
        }
        String report = "Recheck of the printed conditions (options " + options + "): " + keptParts
                + " part(s) proved before and unchanged, " + checked + " checked now, " + accepted
                + " of them accepted\n" + verdict.report();
        ProofKeeper.writeIfChanged(destination.resolve("VerificationReport.txt"), report);
        return new VerificationGate.Verdict(verdict.verified(), verdict.conditions(), verdict.proved(), verdict.open(),
                report, verdict.standing());
    }

    /** Where the printed folder is not what the program generates. */
    static List<String> differences(Path destination, Path regenerated, String program,
                                    List<VcWriter.Written> written, Map<String, String> expected) {
        List<String> differences = new ArrayList<>();
        Set<String> conditions = new LinkedHashSet<>();
        written.forEach(w -> conditions.add(w.name()));
        try (Stream<Path> files = Files.list(regenerated)) {
            for (Path theory : files.sorted().toList()) {
                String name = theory.getFileName().toString();
                if (!name.endsWith(".thy") || conditions.contains(name.substring(0, name.length() - 4))) {
                    continue;
                }
                Path printed = destination.resolve(name);
                if (!Files.exists(printed)) {
                    differences.add(name + ": missing");
                } else if (!read(printed).equals(read(theory))) {
                    differences.add(name + ": differs from what the program generates");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, String> wholeBySolver = new java.util.HashMap<>();
        Statuses.trusted(destination, program, written).forEach((name, parts) -> {
            if (parts.get(VerificationGate.WHOLE) == ConditionStatus.Part.SOLVER) {
                wholeBySolver.put(name, "solver");
            }
        });
        for (VcWriter.Written w : written) {
            Path printed = destination.resolve(w.name() + ".thy");
            if (!Files.exists(printed)) {
                if (!wholeBySolver.containsKey(w.name())) {
                    differences.add(w.name() + ".thy: missing, and not recorded as proved by the solver");
                }
            } else if (!VcFile.skeleton(read(printed)).equals(VcFile.skeleton(expected.get(w.name())))) {
                differences.add(w.name() + ".thy: differs from the generated condition outside its proof blocks");
            }
        }
        try (Stream<Path> files = Files.list(destination)) {
            for (Path file : files.sorted().toList()) {
                String name = file.getFileName().toString();
                if (name.startsWith(program + "_") && name.endsWith(".thy")
                        && !conditions.contains(name.substring(0, name.length() - 4)) && VcFile.read(file) != null) {
                    differences.add(name + ": a condition the program does not generate");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return differences;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
