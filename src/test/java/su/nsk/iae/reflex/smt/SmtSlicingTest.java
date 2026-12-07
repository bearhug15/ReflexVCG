package su.nsk.iae.reflex.smt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.cfg.PathEnumerator;
import su.nsk.iae.reflex.incremental.Hashing;
import su.nsk.iae.reflex.incremental.IncrementalRun;
import su.nsk.iae.reflex.term.Term;
import su.nsk.iae.reflex.vc.IsabelleRenderer;
import su.nsk.iae.reflex.vc.VcStatement;
import su.nsk.iae.reflex.vc.VerificationCondition;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SmtSlicingTest {
    @TempDir Path directory;
    private static final SmtProgram.Layer LAYER = SmtProgram.Layer.DEFINITIONS;

    private record Fixture(SmtProgram program, VerificationCondition condition) {
        SmtProgram.Prepared prepare() { return program.prepare(condition); }
    }

    private static Term value(String state, String variable) {
        return new Term.App("theInt", List.of(new Term.App("getVarVal", List.of(
                new Term.Var(state), new Term.Quoted("#" + variable), new Term.ListTerm(List.of())))));
    }

    private static Term equalsValue(String state, String variable, int number) {
        return new Term.Infix("=", value(state, variable), new Term.Var(Integer.toString(number)));
    }

    private Fixture fixture(String body) throws Exception {
        return fixture(body, List.of(new SmtProgram.Requirement("req_slice", equalsValue("s", "x", 2))),
                new Term.App("inv", List.of(new Term.Var("st_final"))));
    }

    private Fixture fixture(String body, List<SmtProgram.Requirement> requirements, Term goal) throws Exception {
        Path source = directory.resolve("source.rcs");
        Files.writeString(source, "program P { clock 100; node N { clock 100; } "
                + "int32 x; int32 y; int32 z; int32 q; int32 w; "
                + "process Proc :: node N { state s { " + body + " } } }");
        ReflexVcg generator = ReflexVcg.load(source);
        VerificationCondition condition = new PathEnumerator(generator.getCfg()).enumerate().stream()
                .filter(vc -> vc.getStatements().stream().anyMatch(VcStatement.Assign.class::isInstance))
                .findFirst().orElseThrow();
        condition.setConclusion(goal);
        SmtProgram program = new SmtProgram(generator.getProgram(), 100, requirements,
                List.of(), List.of(), List.of(), "extraInv");
        return new Fixture(program, condition);
    }

    private static String assertion(String script, String label) {
        return script.lines().filter(line -> line.endsWith(":named h_" + label + "))"))
                .findFirst().orElseThrow(() -> new AssertionError("missing " + label + " in " + script));
    }

    @Test
    void generalizesValuesButPreservesEveryHistoryStepAndTheIsabelleCondition() throws Exception {
        Fixture fixture = fixture("y = 9; y = 10; x = 2;");
        String isabelle = new IsabelleRenderer().renderLemma(fixture.condition());
        String full = fixture.prepare().script(LAYER, 0);
        String sliced = fixture.prepare().slicedScript(LAYER, 0);
        assertNotNull(sliced);
        for (int step = 1; step <= 2; step++) {
            String fresh = "gen_st" + step;
            assertTrue(sliced.contains("(declare-const " + fresh + " Val)"));
            assertEquals(assertion(full, "st" + step).replace("(ValInt " + (8 + step) + ")", fresh),
                    assertion(sliced, "st" + step));
        }
        // Relevant write, cycle boundary and final-state link must all remain unchanged.
        for (String label : List.of("st3", "st4", "st_final")) {
            assertEquals(assertion(full, label), assertion(sliced, label));
        }
        assertEquals(full, fixture.prepare().script(LAYER, 0));
        assertEquals(isabelle, new IsabelleRenderer().renderLemma(fixture.condition()));
        assertEquals(sliced, fixture("y = 99; y = 10; x = 2;").prepare().slicedScript(LAYER, 0),
                "an edit confined to a generalized value must not change the sliced query");
    }

    @Test
    void retainsTransitiveAndIntermediateHypothesisDependenciesAndHandlesNothingToSlice() throws Exception {
        for (boolean irrelevant : List.of(false, true)) {
            Fixture fixture = fixture("z = 2; y = z; x = y; q = 7;" + (irrelevant ? " w = 9;" : ""));
            fixture.condition().add(new VcStatement.Assumption("mid_q", equalsValue("st4", "q", 7)));
            String full = fixture.prepare().script(LAYER, 0);
            String sliced = fixture.prepare().slicedScript(LAYER, 0);
            if (!irrelevant) {
                assertNull(sliced, "all four writes are dependencies; no sliced query is needed");
            } else {
                assertNotNull(sliced);
                // req_slice reads x, x reads y, y reads z; the intermediate hypothesis reads q.
                for (String label : List.of("st1", "st2", "st3", "st4", "mid_q")) {
                    assertEquals(assertion(full, label), assertion(sliced, label));
                }
                assertTrue(assertion(sliced, "st5").contains("gen_st5"));
            }
        }
    }

    /** This solver controls replies only; it is not evidence that a formula is valid. */
    private SmtSolver standIn(String slicedReply, Path log) throws Exception {
        Path source = directory.resolve("ReplySolver.java");
        Files.writeString(source, """
                import java.nio.file.*;
                public class ReplySolver {
                    public static void main(String[] args) throws Exception {
                        if (java.util.Arrays.asList(args).contains("--version")) {
                            System.out.println("cvc5 version slicing-test");
                            return;
                        }
                        String query = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                        boolean sliced = query.contains("(declare-const gen_");
                        Files.writeString(Path.of(args[0]), (sliced ? "sliced" : "full") + "\\n",
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        System.out.println(sliced ? args[1] : "unsat");
                    }
                }
                """);
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path launcher = directory.resolve(windows ? "solver.cmd" : "solver.sh");
        String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        String command = "\"" + java + "\" \"" + source + "\" \"" + log + "\" \"" + slicedReply + "\"";
        Files.writeString(launcher, windows ? "@echo off\r\n" + command + " %*\r\n" : "#!/bin/sh\nexec " + command + " \"$@\"\n");
        if (!windows) assertTrue(launcher.toFile().setExecutable(true));
        return new SmtSolver(launcher);
    }

    @Test
    void onlySlicedUnsatIsAcceptedAndEveryOtherReplyFallsBackToTheFullQuery() throws Exception {
        Fixture fixture = fixture("y = 9; x = 2;");
        for (String reply : List.of("unsat", "sat", "unknown", "error")) {
            Path log = directory.resolve(reply + ".log");
            SmtDischarger discharger = new SmtDischarger(fixture.program(), standIn(reply, log), 10_000, 1, null);
            discharger.setSlice(true);
            discharger.submit("condition", fixture.condition());
            SmtDischarger.Outcome result = discharger.run().get(0);
            assertEquals(SmtDischarger.Status.PROVED, result.status(), result.detail());
            assertEquals(reply.equals("unsat") ? List.of("sliced") : List.of("sliced", "full"),
                    Files.readAllLines(log), reply);
            assertEquals(reply.equals("unsat") ? 1 : 0, discharger.getSlicedProofs(), reply);
            assertEquals(reply.equals("unsat") ? 1 : 2, discharger.getSolverCalls(), reply);
        }
    }

    @Test
    void cvc5ProvesTheGeneralizedConditionWithItsRelevantWritePreserved() throws Exception {
        var solver = SmtSolver.locate(null);
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        Fixture fixture = fixture("y = 9; x = 2;");
        SmtDischarger discharger = new SmtDischarger(fixture.program(), solver.get(), 10_000, 1, null);
        discharger.setSlice(true);
        discharger.submit("condition", fixture.condition());
        SmtDischarger.Outcome result = discharger.run().get(0);
        assertEquals(SmtDischarger.Status.PROVED, result.status(), result.detail());
        assertEquals(1, discharger.getSlicedProofs());
        assertEquals(1, discharger.getSolverCalls());
        assertEquals(0, metric(discharger.runMetrics(List.of(result)), "core_extract_calls"));
        assertEquals(0, metric(discharger.runMetrics(List.of(result)), "core_recheck_calls"));
    }

    private Fixture withRequirements(Integer needed, Integer unrelated) throws Exception {
        var requirements = new java.util.ArrayList<SmtProgram.Requirement>();
        if (needed != null) {
            requirements.add(new SmtProgram.Requirement("req_needed", equalsValue("s", "x", needed)));
        }
        if (unrelated != null) {
            requirements.add(new SmtProgram.Requirement("req_other", equalsValue("s", "q", unrelated)));
        }
        return fixture("y = 9;", requirements, equalsValue("st_final", "x", 2));
    }

    private static SmtDischarger discharge(Fixture fixture, SmtSolver solver, SmtCache cache, long timeout) {
        SmtDischarger discharger = new SmtDischarger(fixture.program(), solver, timeout, 1, null);
        discharger.setSlice(true);
        discharger.setKeepCores(true);
        discharger.setCache(cache);
        discharger.submit("condition", fixture.condition());
        return discharger;
    }

    private static int metric(String line, String key) {
        String prefix = key + "=";
        return java.util.Arrays.stream(line.split(" ")).filter(field -> field.startsWith(prefix))
                .mapToInt(field -> Integer.parseInt(field.substring(prefix.length()))).findFirst().orElseThrow();
    }

    private SmtCache.Core recordGeneralizedCore(Path store, Fixture fixture, SmtSolver solver) {
        try (var run = IncrementalRun.open(store, "P", "original", IncrementalRun.Mode.INCREMENTAL)) {
            var cache = run.cache();
            var discharger = discharge(fixture, solver, cache, 5_000);
            var outcomes = discharger.run();
            assertEquals(SmtDischarger.Status.PROVED, outcomes.get(0).status(), outcomes.get(0).detail());
            assertEquals(1, discharger.getSlicedProofs());
            String metrics = discharger.runMetrics(outcomes);
            assertEquals(0, metric(metrics, "full_solve_calls"));
            assertEquals(1, metric(metrics, "core_extract_calls"));
            assertEquals(1, metric(metrics, "core_recheck_calls"));
            assertEquals(1, metric(metrics, "closed_proved_this_run"));

            var query = fixture.prepare().slicedQuery(LAYER, 0);
            String index = Hashing.sha256(query.coreIndex());
            String configuration = solver.configuration(List.of());
            var cores = cache.cores(index, configuration);
            assertEquals(1, cores.size());
            var core = cores.get(0);
            assertTrue(core.names().contains("h_base_inv_req_needed"));
            assertEquals(core.names(), outcomes.get(0).cores().get(0).hypotheses());
            String checkedScript = query.coreScript(core.names());
            assertTrue(checkedScript.contains("(declare-const gen_st1 Val)"));
            assertFalse(checkedScript.contains(":named h_base_inv_req_other"));
            assertEquals(Hashing.sha256(checkedScript), core.scriptHash());
            assertNotEquals(Hashing.sha256(fixture.prepare().coreIndex(LAYER, 0)), index);
            assertTrue(cache.cores(Hashing.sha256(fixture.prepare().coreIndex(LAYER, 0)), configuration).isEmpty());
            return core;
        }
    }

    @Test
    void generalizedCoreSurvivesAddingAndChangingAnUnrelatedRequirement() throws Exception {
        var solver = SmtSolver.locate(null);
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        Path store = directory.resolve("generalized");
        Fixture original = withRequirements(2, null);
        var originalQuery = original.prepare().slicedQuery(LAYER, 0);
        var core = recordGeneralizedCore(store, original, solver.get());
        assertTrue(originalQuery.coreIndex().contains("(declare-const gen_st1 Val)"));
        assertTrue(originalQuery.coreIndex().contains(":named h_st1"));
        assertNotEquals(originalQuery.coreIndex(), original.prepare().slicedQuery(SmtProgram.Layer.BASE, 0).coreIndex());
        for (int unrelated : List.of(1, 2)) {
            Fixture edited = withRequirements(2, unrelated);
            var query = edited.prepare().slicedQuery(LAYER, 0);
            assertNotEquals(originalQuery.script(), query.script());
            assertEquals(originalQuery.coreIndex(), query.coreIndex());
            assertEquals(core.scriptHash(), Hashing.sha256(query.coreScript(core.names())));
            try (var run = IncrementalRun.open(store, "P", "edited " + unrelated, IncrementalRun.Mode.INCREMENTAL)) {
                var discharger = discharge(edited, solver.get(), run.cache(), 5_000);
                var outcomes = discharger.run();
                assertEquals(SmtDischarger.Status.PROVED, outcomes.get(0).status());
                assertEquals(0, discharger.getSolverCalls());
                String metrics = discharger.runMetrics(outcomes);
                assertEquals(1, metric(metrics, "closed_core_cache"));
                assertEquals(0, metric(metrics, "closed_exact_cache"));
                assertEquals(0, metric(metrics, "closed_gen_cache"));
                assertEquals(0, metric(metrics, "closed_proved_this_run"));
            }
        }
    }

    @Test
    void generalizedCoreCannotProveAPartAfterItsRequiredHypothesisChanges() throws Exception {
        var solver = SmtSolver.locate(null);
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        Path store = directory.resolve("generalized");
        Fixture original = withRequirements(2, null);
        var originalQuery = original.prepare().slicedQuery(LAYER, 0);
        var core = recordGeneralizedCore(store, original, solver.get());
        Fixture changed = withRequirements(3, null);
        Fixture removed = withRequirements(null, null);
        var changedQuery = changed.prepare().slicedQuery(LAYER, 0);
        var removedQuery = removed.prepare().slicedQuery(LAYER, 0);
        assertEquals(originalQuery.coreIndex(), changedQuery.coreIndex());
        assertEquals(originalQuery.coreIndex(), removedQuery.coreIndex());
        assertNotEquals(core.scriptHash(), Hashing.sha256(changedQuery.coreScript(core.names())));
        assertNull(removedQuery.coreScript(core.names()));
        for (Fixture edited : List.of(changed, removed)) {
            try (var run = IncrementalRun.open(store, "P", "invalidated", IncrementalRun.Mode.INCREMENTAL)) {
                var discharger = discharge(edited, solver.get(), run.cache(), 500);
                var outcomes = discharger.run();
                assertFalse(outcomes.get(0).provedPart(0));
                assertTrue(discharger.getSolverCalls() > 0);
                assertEquals(0, metric(discharger.runMetrics(outcomes), "closed_core_cache"));
            }
        }
    }
}
