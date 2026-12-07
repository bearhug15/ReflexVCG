package su.nsk.iae.reflex.smt;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Conditions tried with cvc5 before they are issued. Skipped where no cvc5 can be found:
 * give one with {@code -Dcvc5=<path>}, {@code CVC5}, the PATH or {@code ISABELLE_HOME}.
 *
 * <p>Two things are checked. That the translation is good enough for the solver to prove
 * what is true - trainBarrier.rcs, whose every condition holds - and, more importantly,
 * that it never proves what is false: a requirement broken at the start must not come out
 * proved, whatever else the solver manages.
 */
class SmtDischargeTest {

    private static final Path SOURCE = Path.of("src/test/resources/programs-extra/trainBarrier.rcs");
    private static Optional<SmtSolver> solver;

    @BeforeAll
    static void findSolver() {
        solver = SmtSolver.locate(null);
    }

    @Test
    void integerLiteralsInitializeAndWriteRealValues(@TempDir Path dir) throws IOException {
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        Path source = dir.resolve("realValues.rcs");
        Files.writeString(source, """
                program RealValues {
                    clock 100;
                    node Main { clock 100; }
                    const float limit = 250;
                    float reading = 1;
                    process Monitor :: node Main {
                        state observing {
                            reading = 0;
                        }
                    }
                }
                """);
        var outcomes = discharge(source, dir.resolve("out"), false);
        assertEquals(SmtDischarger.Status.PROVED, statusOf(outcomes, "_VC0"));
        assertTrue(outcomes.stream().allMatch(o -> o.status() != SmtDischarger.Status.ERROR), outcomes.toString());
    }

    @Test
    void loopMarkersDoNotAdvanceOtherScales() throws IOException {
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        String theory;
        try (var input = getClass().getResourceAsStream("/ReflexTheory/ReflexBase.smt2")) {
            theory = new String(java.util.Objects.requireNonNull(input).readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        }
        String query = "(set-logic ALL)\n" + theory + "\n(define-fun s () State (toLoop (toLoop emptyState \"inner\") \"outer\"))\n"
                + "(assert (not (and (= (toLoopNum \"outer\" emptyState s) 1)"
                + " (= (toLoopNum \"inner\" emptyState s) 1) (= (toEnvNum emptyState s) 0)"
                + " (not (toLoopP \"outer\" (toLoop emptyState \"inner\")))"
                + " (= (toLoopNum \"outer\" emptyState emptyState) 0))))\n(check-sat)\n";
        var answer = solver.get().solve(query, 10_000, List.of());
        assertEquals(SmtSolver.Verdict.UNSAT, answer.verdict(), answer.detail());
    }

    private static final Path HAND_DRYER = Path.of("src/test/resources/programs-extra/handDryer.rcs");

    private static List<SmtDischarger.Outcome> discharge(Path source, Path output, boolean keep)
            throws IOException {
        return discharge(source, output, keep, su.nsk.iae.reflex.ann.AnnTranslator.TemporalStyle.QUANTIFIED);
    }

    private static SmtDischarger.Status statusOf(List<SmtDischarger.Outcome> outcomes, String suffix) {
        return outcomes.stream().filter(o -> o.name().endsWith(suffix)).findFirst().orElseThrow().status();
    }

    /**
     * With the temporal operators applied, the step lemmas of ReflexTemporal carry them across
     * a cycle: handDryer's requirements - previously, within - prove on every cycle but the
     * one that has to reason about the timer, where written out as quantifiers only the base
     * case does.
     */
    @Test
    void explicitOperatorsProveWhatQuantifiersDoNot() throws IOException {
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        List<SmtDischarger.Outcome> outcomes = discharge(HAND_DRYER,
                Path.of("target/generated-vcs/smt-handDryer-explicit"), true,
                su.nsk.iae.reflex.ann.AnnTranslator.TemporalStyle.EXPLICIT);
        for (String condition : List.of("_VC0", "_VC1", "_VC2", "_VC3", "_VC4")) {
            assertEquals(SmtDischarger.Status.PROVED, statusOf(outcomes, condition), condition);
        }
    }

    /**
     * And they prove nothing false: a dryer that does not start when hands appear breaks R1,
     * and the cycle that starts it - proved for the program as written - is not proved.
     */
    @Test
    void explicitOperatorsDoNotProveABrokenRequirement() throws IOException {
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        Path mutated = Path.of("target/generated-vcs/smt-handDryer-broken/handDryer.rcs");
        Files.createDirectories(mutated.getParent());
        String source = Files.readString(HAND_DRYER);
        // The first write of ON is the one in Wait, which starts the dryer.
        String broken = source.replaceFirst("dryer = ON;", "dryer = OFF;");
        assertNotEquals(source, broken);
        Files.writeString(mutated, broken);
        List<SmtDischarger.Outcome> outcomes = discharge(mutated,
                Path.of("target/generated-vcs/smt-handDryer-broken/out"), true,
                su.nsk.iae.reflex.ann.AnnTranslator.TemporalStyle.EXPLICIT);
        SmtDischarger.Outcome brokenRequirement = outcomes.stream()
                .filter(o -> o.name().endsWith("_VC1")).findFirst().orElseThrow();
        assertUnprovedWithoutError(brokenRequirement);
    }

    /** A negative result is evidence only if translation and solver execution did not fail. */
    private static void assertUnprovedWithoutError(SmtDischarger.Outcome outcome) {
        assertTrue(outcome.status() == SmtDischarger.Status.OPEN
                        || outcome.status() == SmtDischarger.Status.FAILS,
                () -> outcome.name() + ": expected OPEN or FAILS, got " + outcome.status()
                        + ": " + outcome.detail());
    }

    private static List<SmtDischarger.Outcome> discharge(Path source, Path output, boolean keep,
                                                         su.nsk.iae.reflex.ann.AnnTranslator.TemporalStyle style)
            throws IOException {
        Files.createDirectories(output);
        try (Stream<Path> existing = Files.walk(output)) {
            existing.sorted(java.util.Comparator.reverseOrder())
                    .filter(p -> !p.equals(output)).forEach(p -> p.toFile().delete());
        }
        ReflexVcg generator = ReflexVcg.load(source);
        generator.setSmtSolver(solver.get());
        generator.setSmtTimeoutMillis(10_000);
        generator.setKeepProved(keep);
        generator.setTemporalStyle(style);
        generator.generate(output);
        return generator.getSmtOutcomes();
    }

    @Test
    void everyConditionOfACorrectProgramIsProvedAndNotIssued() throws IOException {
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        Path output = Path.of("target/generated-vcs/smt-trainBarrier");
        List<SmtDischarger.Outcome> outcomes = discharge(SOURCE, output, false);

        assertEquals(11, outcomes.size());
        for (SmtDischarger.Outcome outcome : outcomes) {
            assertEquals(SmtDischarger.Status.PROVED, outcome.status(), outcome.name() + ": " + outcome.detail());
            assertFalse(Files.exists(output.resolve(outcome.name() + ".thy")),
                    "a proved condition is not issued: " + outcome.name());
        }
        assertTrue(Files.readString(output.resolve("SmtReport.txt")).contains("PROVED        11"));
    }

    /**
     * Kept, a proved condition is written all the same, saying who proved it and where the
     * queries are; an open one says nothing of the kind.
     */
    @Test
    void aKeptProvedConditionSaysWhoProvedIt() throws IOException {
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        Path mutated = Path.of("target/generated-vcs/smt-trainBarrier-kept/trainBarrier.rcs");
        Files.createDirectories(mutated.getParent());
        Files.writeString(mutated, Files.readString(SOURCE).replace(
                "//[invariant: !(up && down)]", "//[invariant: LED_WHITE]"));
        Path output = Path.of("target/generated-vcs/smt-trainBarrier-kept/out");
        List<SmtDischarger.Outcome> outcomes = discharge(mutated, output, true);

        for (SmtDischarger.Outcome outcome : outcomes) {
            String theory = Files.readString(output.resolve(outcome.name() + ".thy"));
            if (outcome.status() == SmtDischarger.Status.PROVED) {
                assertTrue(theory.contains("(* Proved by cvc5"), outcome.name());
                assertTrue(theory.indexOf("(* Proved by cvc5") < theory.indexOf("\nlemma"), outcome.name());
                assertTrue(Files.exists(output.resolve("smt").resolve(outcome.name() + ".part0.smt2")),
                        outcome.name());
            } else {
                assertFalse(theory.contains("Proved by"), outcome.name());
            }
        }
        assertTrue(outcomes.stream().anyMatch(o -> o.status() == SmtDischarger.Status.PROVED));
        assertTrue(outcomes.stream().anyMatch(o -> o.status() != SmtDischarger.Status.PROVED));
    }

    @Test
    void aRequirementBrokenAtTheStartIsNeverProved() throws IOException {
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        // The white light is off until the first cycle has run, so this fails at the start.
        Path mutated = Path.of("target/generated-vcs/smt-trainBarrier-false/trainBarrier.rcs");
        Files.createDirectories(mutated.getParent());
        String source = Files.readString(SOURCE);
        String broken = source.replace("//[invariant: !(up && down)]", "//[invariant: LED_WHITE]");
        assertNotEquals(source, broken, "the fixture must replace the original requirement");
        Files.writeString(mutated, broken);
        Path output = Path.of("target/generated-vcs/smt-trainBarrier-false/out");
        List<SmtDischarger.Outcome> outcomes = discharge(mutated, output, true);

        SmtDischarger.Outcome base = outcomes.stream()
                .filter(o -> o.name().endsWith("_VC0")).findFirst().orElseThrow();
        assertUnprovedWithoutError(base);
        assertTrue(base.detail().contains("req_0"), "the broken conjunct, the program's first requirement, is the one left open: " + base.detail());
        assertTrue(Files.exists(output.resolve("smt").resolve(base.name() + ".smt2")),
                "the open query is kept to be run again");
    }
}
