package su.nsk.iae.reflex.incremental;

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
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tries to bring back the proof of a part that changed, by a ladder of candidates, each put
 * to Isabelle; the first it accepts is put back.
 *
 * <ol>
 *   <li><em>as written</em> - the old proof unchanged;</li>
 *   <li><em>renamed</em> - with the names that moved renamed ({@link ProofRenaming}: states,
 *       hypothesis labels, definitions numbered anew) and {@code inv_def} read as
 *       {@code inv_defs}, since the requirements are definitions of their own now;</li>
 *   <li><em>with definitions</em> - the renamed proof with the definitions its part's goal
 *       names added to every set of simplification rules it gives;</li>
 *   <li><em>standard</em> - the proofs that close most conditions of this kind:
 *       {@code simp}, then {@code auto}, with every definition the part names unfolded.</li>
 * </ol>
 *
 * <p>A candidate is built with every other part of its file at {@code sorry}, and accepted
 * only if the check {@link IsabelleRunner} runs beside the build accepts its part lemma: the
 * generated statement, with no {@code sorry} anywhere beneath it and no axiom of the file's
 * own. A candidate that runs ML is not tried ({@link ProofBlockCheck}). A rung is tried only for the parts the rungs before
 * it did not bring back.
 */
public final class ProofReplay {

    /** A part whose old proof no longer fits. */
    public record Stale(Path file, String part, String proof, VcFile source) {
    }

    /** A part brought back: the proof Isabelle accepted, and the rung it came from. */
    public record Replayed(Path file, String part, String proof, String rung) {
    }

    private static final Pattern SIMP_SET = Pattern.compile("\\b(simp add:|simp:|simp only:)");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_']*");

    private ProofReplay() {
    }

    /**
     * Runs the ladder.
     *
     * @param unfoldable the definitions that have a {@code _def} fact to unfold them with
     */
    public static List<Replayed> run(Kernel runner, Path generated, String program, List<Stale> stale,
                                     Set<String> unfoldable, long seconds) {
        List<Replayed> replayed = new ArrayList<>();
        List<Stale> remaining = new ArrayList<>(stale);
        for (String rung : List.of("as written", "renamed", "with definitions", "standard")) {
            if (remaining.isEmpty()) {
                break;
            }
            // Every candidate of the rung in one build, each copy under a theory name of its own.
            List<IsabelleRunner.Job> jobs = new ArrayList<>();
            List<Candidate> order = new ArrayList<>();
            for (Stale part : remaining) {
                VcFile now = VcFile.read(part.file());
                if (now == null || now.part(part.part()) == null) {
                    continue;
                }
                String theory = theoryOf(part.file());
                String current = read(part.file());
                String expected = withOnly(current, now, Set.of());
                for (String proof : candidates(rung, part, now, unfoldable)) {
                    if (ProofBlockCheck.runsMl(proof).isPresent()) {
                        continue;
                    }
                    String copy = theory + "_R" + jobs.size();
                    String text = with(current, now, part.part(), proof)
                            .replaceFirst("theory " + Pattern.quote(theory) + "\\b", "theory " + copy);
                    jobs.add(new IsabelleRunner.Job(copy, text, expected, List.of(lemmaOf(now, part.part()))));
                    order.add(new Candidate(part, proof, jobs.size() - 1));
                }
            }
            Map<String, IsabelleRunner.Result> results = runner.build(generated, program, "replay", jobs, seconds);
            List<Stale> next = new ArrayList<>(remaining);
            for (Candidate candidate : order) {
                if (!next.contains(candidate.stale())) {
                    continue;
                }
                IsabelleRunner.Job job = jobs.get(candidate.job());
                IsabelleRunner.Result result = results.get(job.theory());
                if (result != null && result.built() && Boolean.TRUE.equals(result.proved().get(job.lemmas().get(0)))) {
                    replayed.add(new Replayed(candidate.stale().file(), candidate.stale().part(), candidate.proof(), rung));
                    next.remove(candidate.stale());
                }
            }
            remaining = next;
        }
        return replayed;
    }

    private record Candidate(Stale stale, String proof, int job) {
    }

    /** The candidates one rung has for one part; none where it would repeat an earlier rung. */
    static List<String> candidates(String rung, Stale part, VcFile now, Set<String> unfoldable) {
        String renamed = renamed(part, now);
        String goalDefs = goalDefinitions(now, part.part(), unfoldable);
        switch (rung) {
            case "as written":
                return List.of(part.proof());
            case "renamed": {
                // Renamed, and - for a proof that lists the facts it uses - with the hypotheses
                // the edit inserted listed too: a statement put in the chain is a link the old
                // proof never had to name.
                List<String> candidates = new ArrayList<>();
                if (!renamed.equals(part.proof())) {
                    candidates.add(renamed);
                }
                List<String> inserted = inserted(part, now);
                if (!inserted.isEmpty() && USING.matcher(renamed).find()) {
                    candidates.add(USING.matcher(renamed).replaceFirst(
                            "using " + Matcher.quoteReplacement(String.join(" ", inserted)) + " "));
                }
                return candidates;
            }
            case "with definitions": {
                Matcher matcher = SIMP_SET.matcher(renamed);
                if (!matcher.find() || goalDefs.isEmpty()) {
                    return List.of();
                }
                return List.of(SIMP_SET.matcher(renamed).replaceAll("$1 " + Matcher.quoteReplacement(goalDefs)));
            }
            default:
                return List.of(
                        "  using assms by (simp add: setVarVal_def constants_def inv_defs " + goalDefs + ")",
                        "  using assms by (auto simp add: setVarVal_def constants_def inv_defs substate_refl "
                                + goalDefs + ")");
        }
    }

    private static final Pattern USING = Pattern.compile("\\busing ");

    /** The labels of the hypotheses the edit inserted. */
    private static List<String> inserted(Stale part, VcFile now) {
        VcFile old = part.source();
        Map<String, String> moved = old.version() == 2
                ? ProofRenaming.definitions(old.defs(), now.defs()) : Map.of();
        String oldHypotheses = old.version() == 2 ? old.context() : old.lemma();
        return ProofRenaming.inserted(moved, ProofKeeper.assumptions(oldHypotheses), ProofKeeper.assumptions(now.context()));
    }

    /** The old proof with the names that moved renamed, and inv_def read as inv_defs. */
    static String renamed(Stale part, VcFile now) {
        VcFile old = part.source();
        Map<String, String> moved = old.version() == 2
                ? ProofRenaming.definitions(old.defs(), now.defs()) : Map.of();
        String oldHypotheses = old.version() == 2 ? old.context() : old.lemma();
        Map<String, String> renaming = new LinkedHashMap<>(ProofRenaming.of(moved,
                ProofKeeper.assumptions(oldHypotheses), ProofKeeper.assumptions(now.context())));
        renaming.putIfAbsent("inv_def", "inv_defs");
        return ProofRenaming.apply(part.proof(), renaming);
    }

    /** The unfolding facts of the definitions a part's goal names, as {@code req_0_def ...}. */
    private static String goalDefinitions(VcFile now, String part, Set<String> unfoldable) {
        Set<String> names = new LinkedHashSet<>();
        Matcher matcher = IDENTIFIER.matcher(now.part(part).statement());
        while (matcher.find()) {
            if (unfoldable.contains(matcher.group())) {
                names.add(matcher.group() + "_def");
            }
        }
        return String.join(" ", names);
    }

    /** The lemma a part is proved by: its own, or the condition's when it is the only one. */
    private static String lemmaOf(VcFile file, String part) {
        String statement = file.part(part).statement();
        return statement.substring("lemma ".length(), statement.indexOf(':'));
    }

    /** A condition file's text with one part's proof given and every other part at sorry. */
    static String with(String text, VcFile file, String part, String proof) {
        String result = text;
        for (VcFile.PartBlock block : file.parts()) {
            String body = block.name().equals(part) ? proof : "  " + VcFile.NO_PROOF;
            result = replaceBlock(result, block.name(), body);
        }
        return result;
    }

    /** A condition file's text with only the parts in {@code keep} given their own proofs. */
    static String withOnly(String text, VcFile file, Set<String> keep) {
        String result = text;
        for (VcFile.PartBlock block : file.parts()) {
            if (!keep.contains(block.name())) {
                result = replaceBlock(result, block.name(), "  " + VcFile.NO_PROOF);
            }
        }
        return result;
    }

    /** A text with the proof block of one part holding {@code body}. */
    public static String replaceBlock(String text, String part, String body) {
        String begin = VcFile.proofBegin(part);
        String end = VcFile.proofEnd(part);
        int from = text.indexOf(begin);
        int to = text.indexOf(end, from);
        if (from < 0 || to < 0) {
            throw new IllegalArgumentException("no proof block for " + part);
        }
        return text.substring(0, from + begin.length()) + "\n" + body.replaceAll("^\\n+|\\n+$", "") + "\n"
                + text.substring(to);
    }

    private static String theoryOf(Path file) {
        return file.getFileName().toString().replaceFirst("\\.thy$", "");
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
