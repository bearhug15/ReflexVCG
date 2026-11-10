package su.nsk.iae.reflex.incremental;

import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The one verdict: is every condition of this version of the program proved?
 *
 * <p>A condition is made of parts, and a part is proved when the solver proved it, or when
 * Isabelle built it from the proof in its file and the check {@link IsabelleRunner} runs
 * beside the build accepted it: the lemma proved is the generated statement, with no
 * {@code sorry} beneath it and no axiom the file added. A condition is proved when every part
 * is; the program, when every condition is. A proof that was only kept, migrated or imported
 * counts for nothing until Isabelle has built it.
 *
 * <p>Isabelle builds each file whose parts are still open, as it is; a file that does not
 * build as a whole is built again part by part, every other part at {@code sorry}, so a
 * broken proof hides none of the good ones beside it. A block that runs ML is not built at
 * all ({@link ProofBlockCheck}), and a file edited outside its proof blocks is not believed,
 * since the statements in it are then not the generated ones. With a store, what Isabelle
 * found is recorded under a hash of the file and of every theory beneath it, and a file is
 * built again only when one of them changes.
 *
 * <p>Then three cross-checks, so a condition cannot be lost between the generator and the
 * proving: every condition this run generated is in a file, or proved by the solver; no
 * other condition file of the program lies in the folder; and a {@code ROOT} in the folder
 * builds every condition file there.
 *
 * <p>What was proved before can be taken as given ({@code kept}): {@code --recheck} keeps
 * what each file's status line still vouches for ({@link ConditionStatus#trusted}).
 * {@code --check} keeps nothing.
 */
public final class VerificationGate {

    /** One part's standing, and why it is not proved. */
    public record PartStanding(String name, ConditionStatus.Part status, String why) {
    }

    /** The verdict, the report saying how it was reached, and every part's standing by condition. */
    public record Verdict(boolean verified, int conditions, int proved, int open, String report,
                          Map<String, List<PartStanding>> standing) {
    }

    /** The key {@code kept} uses for a condition with no file that the solver proved whole. */
    public static final String WHOLE = "*";

    /** Bumped when what the check verifies changes, so a result recorded by an older one is not reused. */
    private static final String CHECK = "check=2";

    private VerificationGate() {
    }

    /** The gate with nothing kept, checking each file against its own skeleton. */
    public static Verdict check(Path destination, String program, List<VcWriter.Written> written,
                                Map<String, SmtDischarger.Outcome> outcomes, Optional<? extends Kernel> kernel,
                                Store store, long run, long seconds) {
        return check(destination, program, written, Map.of(), outcomes, Map.of(), kernel, store, run, seconds);
    }

    /**
     * @param written  every condition this run generated
     * @param expected each condition's file as the generator writes it, with every proof at
     *                 {@code sorry}, by name; where one is missing the file's own skeleton
     *                 stands in, which no longer catches an edit outside the proof blocks
     * @param outcomes what the solver made of each, by name; empty without one
     * @param kept     what was proved before and is taken as given, by condition and part
     * @param kernel   Isabelle, if there is one
     * @param store    where Isabelle's findings are kept between runs, or null
     */
    public static Verdict check(Path destination, String program, List<VcWriter.Written> written,
                                Map<String, String> expected, Map<String, SmtDischarger.Outcome> outcomes,
                                Map<String, Map<String, ConditionStatus.Part>> kept, Optional<? extends Kernel> kernel,
                                Store store, long run, long seconds) {
        String environment = environment(destination, program);
        String isabelle = kernel.map(Kernel::describe).orElse("none");
        Map<String, List<PartStanding>> standing = new LinkedHashMap<>();
        Map<String, String> problems = new LinkedHashMap<>();
        List<String> issues = new ArrayList<>();

        // What only Isabelle can settle, file by file.
        Map<String, VcFile> toBuild = new LinkedHashMap<>();
        Map<String, String> texts = new LinkedHashMap<>();
        Map<String, String> skeletons = new LinkedHashMap<>();
        Map<String, Set<String>> needed = new LinkedHashMap<>();
        Map<String, Map<String, String>> kernelFound = new LinkedHashMap<>();
        Map<String, String> fileKeys = new LinkedHashMap<>();
        for (VcWriter.Written w : written) {
            Path file = destination.resolve(w.name() + ".thy");
            SmtDischarger.Outcome outcome = outcomes.get(w.name());
            Map<String, ConditionStatus.Part> given = kept.getOrDefault(w.name(), Map.of());
            if (!Files.exists(file)) {
                if ((outcome != null && outcome.status() == SmtDischarger.Status.PROVED)
                        || given.get(WHOLE) == ConditionStatus.Part.SOLVER) {
                    standing.put(w.name(), List.of(new PartStanding("all", ConditionStatus.Part.SOLVER, null)));
                } else {
                    issues.add(w.name() + ": generated, but its file is missing and the solver did not prove it");
                    standing.put(w.name(), List.of(new PartStanding("all", ConditionStatus.Part.OPEN, "no file")));
                }
                continue;
            }
            String text = read(file);
            VcFile vc = VcFile.parse(file, text);
            if (vc == null || vc.version() != 2) {
                issues.add(w.name() + ": its file is not a condition file of this generator");
                standing.put(w.name(), List.of(new PartStanding("all", ConditionStatus.Part.OPEN, "not a condition file")));
                continue;
            }
            String skeleton = VcFile.skeleton(expected.getOrDefault(w.name(), text));
            boolean intact = VcFile.skeleton(text).equals(skeleton);
            if (!intact) {
                issues.add(w.name() + ": the file differs from the generated condition outside its proof blocks");
            }
            List<PartStanding> parts = new ArrayList<>();
            Set<String> open = new LinkedHashSet<>();
            for (int i = 0; i < vc.parts().size(); i++) {
                VcFile.PartBlock block = vc.parts().get(i);
                ConditionStatus.Part before = given.get(block.name());
                if (bySolver(outcome, i, vc.parts().size()) || before == ConditionStatus.Part.SOLVER
                        || given.get(WHOLE) == ConditionStatus.Part.SOLVER) {
                    parts.add(new PartStanding(block.name(), ConditionStatus.Part.SOLVER, null));
                } else if (before == ConditionStatus.Part.ISABELLE && intact) {
                    parts.add(new PartStanding(block.name(), ConditionStatus.Part.ISABELLE, null));
                } else if (!block.hasProof()) {
                    parts.add(new PartStanding(block.name(), ConditionStatus.Part.OPEN, null));
                } else if (!intact) {
                    parts.add(new PartStanding(block.name(), ConditionStatus.Part.FAILED,
                            "the file was edited outside its proof blocks"));
                } else if (ProofBlockCheck.runsMl(block.proof()).isPresent()) {
                    parts.add(new PartStanding(block.name(), ConditionStatus.Part.FAILED,
                            "the proof runs ML (" + ProofBlockCheck.runsMl(block.proof()).get() + ")"));
                } else if (kernel.isEmpty()) {
                    parts.add(new PartStanding(block.name(), ConditionStatus.Part.UNCHECKED, null));
                } else {
                    parts.add(new PartStanding(block.name(), null, null));
                    open.add(block.name());
                }
            }
            standing.put(w.name(), parts);
            if (open.isEmpty()) {
                continue;
            }
            needed.put(w.name(), open);
            texts.put(w.name(), text);
            skeletons.put(w.name(), expected.getOrDefault(w.name(), skeleton));
            String key = Hashing.sha256(CHECK + "\n" + text + "\n" + environment + "\n" + String.join(" ", open));
            fileKeys.put(w.name(), key);
            Optional<String> recorded = store == null ? Optional.empty() : store.kernelResult(key, isabelle);
            if (recorded.isPresent()) {
                Map<String, String> found = new LinkedHashMap<>();
                for (String lemma : recorded.get().trim().split("\\s+")) {
                    if (!lemma.isEmpty()) {
                        found.put(lemma, null);
                    }
                }
                kernelFound.put(w.name(), found);
            } else {
                toBuild.put(w.name(), vc);
            }
        }


        if (kernel.isPresent() && !toBuild.isEmpty()) {
            Set<String> completed = build(
                    kernel.get(), destination, program, toBuild,
                    texts, skeletons, needed, seconds, kernelFound, problems);

            if (store != null) {
                completed.forEach(name -> {
                    StringBuilder proved = new StringBuilder();
                    kernelFound.getOrDefault(name, Map.of()).forEach((lemma, why) -> {
                        if (why == null) {
                            proved.append(
                                    proved.length() == 0 ? "" : " ").append(lemma);
                        }
                    });
                    store.putKernelResult(
                            fileKeys.get(name), isabelle, proved.toString(), run);
                });
            }
        }

        /*if (kernel.isPresent() && !toBuild.isEmpty()) {
            build(kernel.get(), destination, program, toBuild, texts, skeletons, needed, seconds, kernelFound, problems);
            if (store != null) {
                toBuild.keySet().forEach(name -> {
                    StringBuilder proved = new StringBuilder();
                    kernelFound.getOrDefault(name, Map.of()).forEach((lemma, why) -> {
                        if (why == null) {
                            proved.append(proved.length() == 0 ? "" : " ").append(lemma);
                        }
                    });
                    store.putKernelResult(fileKeys.get(name), isabelle, proved.toString(), run);
                });
            }
        }*/

        // What Isabelle made of the parts it was asked about.
        for (Map.Entry<String, Set<String>> entry : needed.entrySet()) {
            VcFile vc = VcFile.parse(null, texts.get(entry.getKey()));
            Map<String, String> found = kernelFound.getOrDefault(entry.getKey(), Map.of());
            List<PartStanding> parts = new ArrayList<>();
            for (int i = 0; i < vc.parts().size(); i++) {
                PartStanding part = standing.get(entry.getKey()).get(i);
                if (part.status() != null) {
                    parts.add(part);
                    continue;
                }
                String lemma = lemmaOf(vc.parts().get(i));
                if (found.containsKey(lemma) && found.get(lemma) == null) {
                    parts.add(new PartStanding(part.name(), ConditionStatus.Part.ISABELLE, null));
                } else {
                    String why = found.get(lemma);
                    parts.add(new PartStanding(part.name(), ConditionStatus.Part.FAILED,
                            why != null ? why : toBuild.containsKey(entry.getKey())
                                    ? "Isabelle did not accept it" : "Isabelle did not accept it (recorded)"));
                }
            }
            standing.put(entry.getKey(), parts);
        }

        crossCheck(destination, program, written, issues);
        return verdict(program, standing, problems, issues, kernel.isPresent());
    }

    /**
     * Whether the solver proved part {@code index} of {@code count}. Its parts are split as the
     * file's are, in the same order; should the two ever disagree in number, a part is
     * credited only when the whole condition was proved.
     */
    public static boolean bySolver(SmtDischarger.Outcome outcome, int index, int count) {
        if (outcome == null) {
            return false;
        }
        if (outcome.status() == SmtDischarger.Status.PROVED) {
            return true;
        }
        return outcome.proved().size() == count && outcome.proved().get(index);
    }

    /**
     * Builds the files, recording for each part lemma asked about whether the check accepted
     * it (null) or why not: each file with only the parts in {@code needed} given their
     * proofs, then, for a file that did not build, those parts one at a time.
     */

    private static Set<String> build(
            Kernel kernel, Path destination, String program,
            Map<String, VcFile> files,
            Map<String, String> texts,
            Map<String, String> expected,
            Map<String, Set<String>> needed,
            long seconds,
            Map<String, Map<String, String>> found,
            Map<String, String> problems) {

        Set<String> completed = new LinkedHashSet<>();
        List<IsabelleRunner.Job> whole = new ArrayList<>();
        files.forEach((name, vc) -> whole.add(new IsabelleRunner.Job(name,
                ProofReplay.withOnly(texts.get(name), vc, needed.get(name)), expected.get(name), lemmas(vc))));
        Map<String, IsabelleRunner.Result> results = kernel.build(destination, program, "check", whole, seconds);
        List<IsabelleRunner.Job> split = new ArrayList<>();
        Map<String, String> owner = new LinkedHashMap<>();
        for (Map.Entry<String, VcFile> entry : files.entrySet()) {
            IsabelleRunner.Result result = results.get(entry.getKey());
            Map<String, String> lemmas = new LinkedHashMap<>();
            found.put(entry.getKey(), lemmas);

            if (result != null && result.built()) {
                result.proved().forEach((lemma, ok) ->
                        lemmas.put(lemma,
                                ok ? null : result.why().getOrDefault(lemma, "sorry")));
                completed.add(entry.getKey());
                continue;
            }

            /*if (result != null && result.built()) {
                result.proved().forEach((lemma, ok) -> lemmas.put(lemma, ok ? null : result.why().getOrDefault(lemma, "sorry")));
                continue;
            }*/
            problems.put(entry.getKey(), result == null ? "not built" : result.errors());
            VcFile vc = entry.getValue();
            for (VcFile.PartBlock part : vc.parts()) {
                if (!needed.get(entry.getKey()).contains(part.name())) {
                    continue;
                }
                String copy = entry.getKey() + "_P" + split.size();
                String alone = ProofReplay.with(texts.get(entry.getKey()), vc, part.name(), part.proof())
                        .replaceFirst("theory " + java.util.regex.Pattern.quote(entry.getKey()) + "\\b", "theory " + copy);
                split.add(new IsabelleRunner.Job(copy, alone, expected.get(entry.getKey()), List.of(lemmaOf(part))));
                owner.put(copy, entry.getKey());
                lemmas.put(lemmaOf(part), "the proof does not build");
            }
        }
        if (split.isEmpty()) {
            return completed;
        }

        Map<String, IsabelleRunner.Result> parts =
                kernel.build(destination, program, "check-parts", split, seconds);

        Map<String, Set<String>> splitCompleted = new LinkedHashMap<>();
        for (IsabelleRunner.Job job : split) {
            IsabelleRunner.Result result = parts.get(job.theory());
            String lemma = job.lemmas().get(0);
            String name = owner.get(job.theory());

            if (result != null && result.built()) {
                splitCompleted
                        .computeIfAbsent(name, k -> new LinkedHashSet<>())
                        .add(lemma);
                found.get(name).put(
                        lemma,
                        Boolean.TRUE.equals(result.proved().get(lemma))
                                ? null
                                : result.why().getOrDefault(lemma, "sorry"));
            }
        }

        // A file is cacheable when every required part check completed.
        for (Map.Entry<String, VcFile> entry : files.entrySet()) {
            String name = entry.getKey();

            if (completed.contains(name)) {
                continue;
            }
            boolean allBuilt = entry.getValue().parts().stream()
                    .filter(part -> needed.get(name).contains(part.name()))
                    .allMatch(part -> splitCompleted
                            .getOrDefault(name, Set.of())
                            .contains(lemmaOf(part)));
            if (allBuilt) {
                completed.add(name);
            }
        }
        return completed;
    }



    private static String lemmaOf(VcFile.PartBlock part) {
        return part.statement().substring("lemma ".length(), part.statement().indexOf(':'));
    }

    private static List<String> lemmas(VcFile vc) {
        List<String> lemmas = new ArrayList<>();
        vc.parts().forEach(part -> lemmas.add(lemmaOf(part)));
        return lemmas;
    }

    /** The theories every condition is built on, besides the program's own. */
    public static final List<String> SUPPORTING = List.of("LoopInvariants", "Requirements", "ExtraInvariants",
            "ReflexBase", "ReflexLemmas", "ReflexPatterns", "ReflexTemporal");

    /**
     * Every theory a condition is built on, as one hash: the program's own and the ones copied
     * unchanged. A recorded build stands only while none of them changed.
     */
    public static String environment(Path destination, String program) {
        StringBuilder all = new StringBuilder();
        List<String> theories = new ArrayList<>();
        theories.add(program + "Theory");
        theories.addAll(SUPPORTING);
        for (String theory : theories) {
            Path file = destination.resolve(theory + ".thy");
            if (Files.exists(file)) {
                all.append(theory).append('\n').append(read(file)).append('\n');
            }
        }
        return Hashing.sha256(all.toString());
    }

    private static void crossCheck(Path destination, String program, List<VcWriter.Written> written,
                                   List<String> issues) {
        Set<String> names = new LinkedHashSet<>();
        Set<String> keys = new LinkedHashSet<>();
        written.forEach(w -> {
            names.add(w.name());
            keys.add(VcFile.keyHash(w.key()));
        });
        List<String> present = new ArrayList<>();
        try (Stream<Path> files = Files.list(destination)) {
            for (Path file : files.sorted().toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith(program + "_") || !name.endsWith(".thy")) {
                    continue;
                }
                VcFile vc = VcFile.read(file);
                if (vc == null) {
                    continue;
                }
                String theory = name.substring(0, name.length() - 4);
                present.add(theory);
                if (!names.contains(theory) || (vc.isKeyed() && !keys.contains(vc.keyHash()))) {
                    issues.add(theory + ": a condition file this run did not generate");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Path root = destination.resolve("ROOT");
        Set<String> listed = Files.exists(root) ? new LinkedHashSet<>(List.of(read(root).split("\\s+"))) : Set.of();
        // Only a ROOT that builds conditions - a case study's - must build them all; the one
        // tools/check-with-isabelle.sh leaves builds the theories beneath them alone.
        if (present.stream().anyMatch(listed::contains)) {
            for (String theory : present) {
                if (!listed.contains(theory)) {
                    issues.add("ROOT does not build " + theory);
                }
            }
        }
    }

    private static Verdict verdict(String program, Map<String, List<PartStanding>> standing, Map<String, String> problems,
                                   List<String> issues, boolean isabelle) {
        int proved = 0;
        int partsProved = 0;
        int partsAll = 0;
        int bySolver = 0;
        int byIsabelle = 0;
        StringBuilder open = new StringBuilder();
        for (Map.Entry<String, List<PartStanding>> entry : standing.entrySet()) {
            boolean all = true;
            StringBuilder line = new StringBuilder();
            StringBuilder reasons = new StringBuilder();
            for (PartStanding part : entry.getValue()) {
                partsAll++;
                if (part.status().proved()) {
                    partsProved++;
                    if (part.status() == ConditionStatus.Part.SOLVER) {
                        bySolver++;
                    } else {
                        byIsabelle++;
                    }
                } else {
                    all = false;
                    if (part.why() != null) {
                        reasons.append("      ").append(part.name()).append(": ").append(part.why()).append('\n');
                    }
                }
                line.append(' ').append(part.name()).append('=')
                        .append(part.status().proved() ? part.status().word() : part.status().name());
            }
            if (all) {
                proved++;
            } else {
                open.append("  ").append(entry.getKey()).append(':').append(line).append('\n').append(reasons);
                String problem = problems.get(entry.getKey());
                if (problem != null && !problem.isBlank()) {
                    problem.lines().limit(8).forEach(l -> open.append("      ").append(l).append('\n'));
                }
            }
        }
        boolean verified = proved == standing.size() && issues.isEmpty() && !standing.isEmpty();
        StringBuilder report = new StringBuilder();
        report.append("Verification of ").append(program).append(": ")
                .append(verified ? "VERIFIED - every condition is proved" : "NOT VERIFIED").append("\n\n");
        report.append(String.format("conditions  %d, proved %d, open %d%n", standing.size(), proved, standing.size() - proved));
        report.append(String.format("parts       %d, proved %d (solver %d, Isabelle %d)%n", partsAll, partsProved,
                bySolver, byIsabelle));
        if (!isabelle) {
            report.append("Isabelle    not found (ISABELLE_HOME, or -Disabelle=): no proof in a file was checked,\n")
                    .append("            so only what the solver proved counts\n");
        }
        if (!issues.isEmpty()) {
            report.append("\nproblems\n");
            issues.forEach(issue -> report.append("  ").append(issue).append('\n'));
        }
        if (open.length() > 0) {
            report.append("\nopen conditions, part by part\n").append(open);
        }
        return new Verdict(verified, standing.size(), proved, standing.size() - proved, report.toString(),
                standing);
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
