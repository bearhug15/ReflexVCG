package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.ann.AnnTranslator;
import su.nsk.iae.reflex.smt.SmtCache;
import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.smt.SmtSolver;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs against a store: what the report says, what {@code --explain} says, and - with cvc5 -
 * that a store changes what is proved in nothing but the time it takes.
 */
class IncrementalRunTest {

    private static final Path BOTTLE = Path.of("src/test/resources/programs-case/bottleFilling.rcs");
    private static final Path DRYER = Path.of("src/test/resources/programs-case/handDryer.rcs");

    private static ReflexVcg run(Path source, Path out, Path store, IncrementalRun.Mode mode, SmtSolver solver)
            throws IOException {
        Files.createDirectories(out);
        ReflexVcg generator = ReflexVcg.load(source);
        if (store != null) {
            generator.setStore(store, mode);
            generator.setKeepCores(true);
        }
        if (solver != null) {
            generator.setSmtSolver(solver);
            generator.setTemporalStyle(AnnTranslator.TemporalStyle.EXPLICIT);
        }
        generator.generate(out);
        return generator;
    }

    private static Path write(Path dir, String name, String text) throws IOException {
        Files.createDirectories(dir);
        Path source = dir.resolve(name);
        Files.writeString(source, text, StandardCharsets.UTF_8);
        return source;
    }

    private static String read(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void oldCoreStoreKeepsTheSameCheckedScriptUnderMultipleIndices(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("store");
        String solver = "fixture solver";
        String hash = Hashing.sha256("checked script");
        try (var db = DriverManager.getConnection("jdbc:h2:file:" + path.toAbsolutePath(), "sa", "");
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE smt_core (goal VARCHAR(64), core_query VARCHAR(64), prover VARCHAR(64), "
                    + "hyps VARCHAR, run_id BIGINT, PRIMARY KEY (core_query, prover))");
            sql.execute("CREATE INDEX smt_core_goal ON smt_core (goal, prover)");
            try (var insert = db.prepareStatement("INSERT INTO smt_core VALUES ('first', ?, ?, '', 0)")) {
                insert.setString(1, hash);
                insert.setString(2, Hashing.prefix(solver, 64));
                insert.executeUpdate();
            }
        }

        var checked = new SmtCache.Core(List.of(), hash);
        try (var run = IncrementalRun.open(path, "P", "initial", IncrementalRun.Mode.INCREMENTAL)) {
            var cache = run.cache();
            assertEquals(List.of(checked), cache.cores("first", solver));
            cache.recordCore("second", solver, checked);
        }
        try (var run = IncrementalRun.open(path, "P", "later", IncrementalRun.Mode.INCREMENTAL)) {
            var cache = run.cache();
            assertEquals(List.of(checked), cache.cores("first", solver));
            assertEquals(List.of(checked), cache.cores("second", solver));
            assertFalse(cache.coresWithOrigin("second", solver).get(0).currentRun());
        }
    }

    /** C2.3: what changed in a condition is named, with the construct and its line. */
    @Test
    void explainNamesTheStatementThatChanged(@TempDir Path dir) throws IOException {
        String original = read(BOTTLE);
        Path out = dir.resolve("out");
        Path store = dir.resolve("store");
        run(write(dir.resolve("a"), "bottleFilling.rcs", original), out, store, IncrementalRun.Mode.INCREMENTAL, null);
        ReflexVcg after = run(write(dir.resolve("b"), "bottleFilling.rcs", Mutations.once(original,
                        "state heatUp {\n", "state heatUp {\n\t\t\toFillTank = TURNED_OFF;\n")),
                out, store, IncrementalRun.Mode.INCREMENTAL, null);

        String report = after.getIncrementalReport();
        assertTrue(report.contains("CHANGED"), report);
        assertTrue(Files.exists(out.resolve("IncrementalReport.txt")));

        VcWriter.Written changed = after.getWritten().stream()
                .filter(w -> w.key().startsWith("VC|") && w.key().contains("S:ForceSterilization.heatUp"))
                .findFirst().orElseThrow();
        String explained;
        try (Store opened = Store.open(store)) {
            explained = IncrementalRun.explain(opened, changed.name());
        }
        assertTrue(explained.contains("+ "), explained);
        assertTrue(explained.contains("AS:out_0") && explained.contains("(line "),
                "the added assignment, by its construct and line: " + explained);
    }

    /**
     * I4, C1.1, C4.1 and the differential mode, with the solver: a first run against an empty
     * store proves what a run without one does; a second asks the solver nothing; a
     * requirement added leaves the proofs that did not use it to their cores; and verifying
     * the store finds no recorded proof the solver now refutes.
     */
    @Test
    void theStoreChangesWhatIsProvedInNothingButTime(@TempDir Path dir) throws IOException {
        Optional<SmtSolver> solver = SmtSolver.locate(null);
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        String original = read(DRYER);
        Path source = write(dir.resolve("a"), "handDryer.rcs", original);
        Path store = dir.resolve("store");

        ReflexVcg plain = run(source, dir.resolve("plain"), null, null, solver.get());
        ReflexVcg first = run(source, dir.resolve("out"), store, IncrementalRun.Mode.INCREMENTAL, solver.get());
        assertEquals(statuses(plain), statuses(first), "a cold store proves what no store does");
        assertEquals(theories(dir.resolve("plain")), theories(dir.resolve("out")), "and writes the same files");

        ReflexVcg second = run(source, dir.resolve("out"), store, IncrementalRun.Mode.INCREMENTAL, solver.get());
        assertEquals(statuses(first), statuses(second));
        assertTrue(second.getIncrementalReport().contains("solver calls      0"), second.getIncrementalReport());

        String anchor = "//[invariant: previously(dryer) && hands ==> dryer]\n";
        Path added = write(dir.resolve("b"), "handDryer.rcs", Mutations.once(original, anchor,
                anchor + "//[invariant: !(dryer && !dryer)]\n"));
        ReflexVcg third = run(added, dir.resolve("out"), store, IncrementalRun.Mode.VERIFY, solver.get());
        int byCore = third.getSmtOutcomes().stream().mapToInt(SmtDischarger.Outcome::reusedByCore).sum();
        assertTrue(byCore > 0, "proofs not using the new requirement are reused through their cores: "
                + third.getIncrementalReport());
        assertFalse(third.getIncrementalReport().contains("the cache is wrong"), third.getIncrementalReport());
        // C4.2: the second run asked nothing, the parts left open in the first included -
        // they were not tried again with no more time than they had.
        assertTrue(first.getSmtOutcomes().stream().allMatch(o -> o.status() == SmtDischarger.Status.PROVED)
                || second.getIncrementalReport().contains("solver calls      0"));
    }

    private static Map<String, SmtDischarger.Status> statuses(ReflexVcg generator) {
        Map<String, SmtDischarger.Status> statuses = new TreeMap<>();
        generator.getSmtOutcomes().forEach(o -> statuses.put(o.name(), o.status()));
        return statuses;
    }

    /** The condition files of a directory, by name. */
    private static Map<String, String> theories(Path out) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> listed = Files.list(out)) {
            for (Path file : listed.filter(f -> f.getFileName().toString().endsWith(".thy")).toList()) {
                files.put(file.getFileName().toString(), read(file));
            }
        }
        return files;
    }

    @Test
    void theStoreRemembersRunsAndForgetsOldOnes(@TempDir Path dir) throws IOException {
        Path store = dir.resolve("store");
        for (int i = 0; i < 3; i++) {
            run(BOTTLE, dir.resolve("out"), store, IncrementalRun.Mode.INCREMENTAL, null);
        }
        try (Store opened = Store.open(store)) {
            assertEquals(3L, opened.sizes().get("run"));
            assertEquals(2, opened.collectGarbage(1));
            assertEquals(1L, opened.sizes().get("run"));
            List<String> keys = opened.findKeys("BottleFilling_VC0");
            assertEquals(1, keys.size(), "a condition found by its name");
        }
    }
}
