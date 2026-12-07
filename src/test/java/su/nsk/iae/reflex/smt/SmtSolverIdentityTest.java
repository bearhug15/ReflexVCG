package su.nsk.iae.reflex.smt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.incremental.IncrementalRun;
import su.nsk.iae.reflex.incremental.Hashing;
import su.nsk.iae.reflex.term.Term;
import su.nsk.iae.reflex.vc.VerificationCondition;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SmtSolverIdentityTest {
    @TempDir Path directory;

    @Test void parsesOnlySuccessfulUnambiguousCvc5Banners() {
        for (String banner : List.of("cvc5 1.4.2 [git abc]\r\nCopyright", "cvc5 version 1.4.2",
                " \t cvc5   1.4.2  build abc\n", "diagnostic\ncvc5 1.4.2\n"))
            assertEquals(Optional.of("1.4.2"), SmtSolver.parseVersion(banner, 0));
        assertEquals(Optional.of("1.4.2-dev"), SmtSolver.parseVersion("cvc5 1.4.2-dev", 0));
        for (String banner : List.of("", "cvc5", "z3 1.4.2", "error cvc5 1.4.2", "cvc5 test",
                "cvc5 1.4.2oops", "cvc5 1.4.2\ncvc5 1.5.0"))
            assertTrue(SmtSolver.parseVersion(banner, 0).isEmpty(), banner);
        assertTrue(SmtSolver.parseVersion("cvc5 1.4.2", 1).isEmpty());
    }

    // Launchers are controlled test doubles, not evidence of logical validity.
    private SmtSolver solver(String banner, String verdict, int exit, boolean stderr) throws Exception {
        Path javaSource = directory.resolve("IdentityReply.java");
        if (!Files.exists(javaSource)) Files.writeString(javaSource, """
                public class IdentityReply {
                  public static void main(String[] a) throws Exception {
                    if (java.util.Arrays.asList(a).contains("--version")) {
                      if (a[0].equals("oversized")) {
                        System.out.println("cvc5 1.4.2");
                        System.out.println("x".repeat(70000));
                        return;
                      }
                      if (a[0].equals("slow")) { Thread.sleep(30000); return; }
                      (Boolean.parseBoolean(a[3]) ? System.err : System.out).println(a[0]);
                      System.exit(Integer.parseInt(a[2]));
                    }
                    System.in.readAllBytes();
                    System.out.println(a[1]);
                  }
                }
                """);
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path launcher = directory.resolve(windows ? "solver with spaces.cmd" : "solver with spaces.sh");
        String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        String command = "\"" + java + "\" \"" + javaSource + "\" \"" + banner + "\" " + verdict + " " + exit + " " + stderr;
        Files.writeString(launcher, windows ? "@echo off\r\n" + command + " %*\r\n" : "#!/bin/sh\nexec " + command + " \"$@\"\n");
        if (!windows) assertTrue(launcher.toFile().setExecutable(true));
        return new SmtSolver(launcher);
    }

    private SmtProgram program() throws Exception {
        Path source = directory.resolve("source.rcs");
        Files.writeString(source, "program P { clock 100; node N { clock 100; } process Proc :: node N { state s { } } }");
        return new SmtProgram(ReflexVcg.load(source).getProgram(), 100, List.of(), List.of(), List.of(), List.of(), "extraInv");
    }

    private static VerificationCondition condition() {
        VerificationCondition vc = new VerificationCondition();
        vc.setConclusion(new Term.Var("True"));
        return vc;
    }

    private int run(Path store, SmtProgram program, SmtSolver solver, long timeout) {
        try (IncrementalRun run = IncrementalRun.open(store, "identity-test", "source", IncrementalRun.Mode.INCREMENTAL)) {
            SmtDischarger d = new SmtDischarger(program, solver, timeout, 2, null);
            d.setCache(run.cache());
            d.submit("VC", condition());
            d.run();
            return d.getSolverCalls();
        }
    }

    @Test void storeColdWarmUpgradeWarmForEveryVerdictAndUnknownBudgets() throws Exception {
        SmtProgram program = program();
        for (String verdict : List.of("sat", "unsat", "unknown")) {
            Path store = directory.resolve("store-" + verdict);
            int cold = run(store, program, solver("cvc5 1.4.2", verdict, 0, false), 1000);
            int warm = run(store, program, solver("cvc5 1.4.2", verdict, 0, false), 500);
            int upgrade = run(store, program, solver("cvc5 version 1.5.0", verdict, 0, true), 500);
            int upgradedWarm = run(store, program, solver("cvc5 version 1.5.0", verdict, 0, true), 500);
            System.out.printf("identity-store %s calls cold=%d warm=%d upgrade=%d upgraded-warm=%d%n",
                    verdict, cold, warm, upgrade, upgradedWarm);
            assertTrue(cold > 0);
            assertEquals(0, warm);
            assertTrue(upgrade > 0);
            assertEquals(0, upgradedWarm);
            if (verdict.equals("unknown")) {
                assertTrue(run(store, program, solver("cvc5 version 1.5.0", verdict, 0, true), 1500) > 0);
                assertEquals(0, run(store, program, solver("cvc5 version 1.5.0", verdict, 0, true), 1000));
            }
        }
    }

    @Test void buildHashOptionsLegacyAndCoreKeysAreIsolated() throws Exception {
        SmtSolver first = solver("cvc5 1.4.2", "unsat", 0, false);
        String conf = first.configuration(List.of());
        assertEquals(conf, new SmtSolver(first.getExecutable()).configuration(List.of()));
        assertNotEquals(conf, first.configuration(List.of("--enum-inst")));
        assertNotEquals(first.configuration(List.of("a b")), first.configuration(List.of("a", "b")));
        Files.writeString(first.getExecutable(), System.lineSeparator(), StandardOpenOption.APPEND);
        assertNotEquals(conf, new SmtSolver(first.getExecutable()).configuration(List.of()));
        assertEquals(conf, first.configuration(List.of()), "one immutable snapshot per instance");
        try (IncrementalRun run = IncrementalRun.open(directory.resolve("keys"), "P", "", IncrementalRun.Mode.INCREMENTAL)) {
            SmtCache cache = run.cache();
            String q = "(check-sat)";
            var answer = new SmtSolver.Answer(SmtSolver.Verdict.UNSAT, "", 1);
            cache.record(q, "cvc5", answer, "definitions", 1000);
            cache.record(q, "cvc5 1.4.2", answer, "definitions", 1000);
            assertTrue(cache.lookup(q, conf).isEmpty());
            var core = new SmtCache.Core(List.of("h_a"), Hashing.sha256(q));
            cache.recordCore("index", "cvc5", core);
            assertTrue(cache.cores("index", conf).isEmpty());
            cache.recordCore("index", conf, core);
            assertEquals(List.of(core), cache.cores("index", conf));
            assertTrue(cache.cores("index", first.configuration(List.of("--enum-inst"))).isEmpty());
            assertTrue(cache.cores("index", solver("cvc5 1.5.0", "unsat", 0, false).configuration(List.of())).isEmpty());
        }
    }

    @Test void failureDisablesEveryPersistentOperationButStillSolves() throws Exception {
        SmtCache forbidden = new SmtCache() {
            public Optional<Cached> lookup(String q, String s) { throw new AssertionError("lookup"); }
            public void record(String q, String s, SmtSolver.Answer a, String stage, long t) { throw new AssertionError("record"); }
            public List<Core> cores(String i, String s) { throw new AssertionError("cores"); }
            public void recordCore(String i, String s, Core c) { throw new AssertionError("recordCore"); }
        };
        for (boolean invalid : List.of(false, true)) {
            SmtSolver solver = solver(invalid ? "not a version" : "cvc5 1.4.2", "unsat", invalid ? 0 : 1, false);
            assertTrue(solver.cacheIdentity().isEmpty());
            SmtDischarger d = new SmtDischarger(program(), solver, 1000, 1, null);
            d.setCache(forbidden);
            d.setSlice(true);
            d.submit("VC", condition());
            assertEquals(SmtDischarger.Status.PROVED, d.run().get(0).status());
            assertTrue(d.getSolverCalls() > 0);
        }
    }

    @Test void legacyUnsatWithIdenticalQueryBytesCannotCloseANewCondition() throws Exception {
        SmtProgram program = program();
        var vc = condition();
        vc.setConclusion(new Term.Var("False"));
        var prepared = program.prepare(vc);
        try (IncrementalRun run = IncrementalRun.open(directory.resolve("legacy"), "P", "", IncrementalRun.Mode.INCREMENTAL)) {
            for (var layer : SmtProgram.Layer.values()) {
                String query = prepared.script(layer, 0);
                for (String old : List.of("cvc5", "cvc5 --enum-inst", "cvc5 1.4.2", "cvc5 1.4.2 --enum-inst"))
                    run.cache().record(query, old, new SmtSolver.Answer(SmtSolver.Verdict.UNSAT, "deliberately invalid legacy answer", 1), "old", 1000);
            }
            SmtDischarger d = new SmtDischarger(program, solver("cvc5 1.4.2", "sat", 0, false), 1000, 1, null);
            d.setCache(run.cache());
            d.setSlice(true);
            d.submit("legacy", vc);
            assertEquals(SmtDischarger.Status.FAILS, d.run().get(0).status());
            assertEquals(1, d.getSolverCalls());
        }
    }

    @Test void versionProbeIsBoundedAndAnOverflowNeverCreatesAnIdentity() throws Exception {
        for (String banner : List.of("oversized", "slow")) {
            SmtSolver solver = solver(banner, "unsat", 0, false);
            long start = System.nanoTime();
            assertTrue(solver.cacheIdentity().isEmpty());
            assertTrue((System.nanoTime() - start) / 1_000_000 < 20000, "bounded version probe");
            assertEquals(SmtSolver.Verdict.UNSAT, solver.solve("(check-sat)", 1000, List.of()).verdict());
        }
    }
}
