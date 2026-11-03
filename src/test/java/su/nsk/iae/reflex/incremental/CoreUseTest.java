package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.ann.AnnTranslator;
import su.nsk.iae.reflex.inv.Selection;
import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.smt.SmtSolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What the unsat cores say about the extra invariants, with cvc5: which ones each proof
 * needed, and - against a store - that a proof is reused through its core exactly where
 * what it needed did not change.
 */
class CoreUseTest {

    private static final Path DRYER = Path.of("src/test/resources/programs-case/handDryer.rcs");

    private static ReflexVcg run(Path source, Path out, Path store, IncrementalRun.Mode mode, Selection selection,
                                 SmtSolver solver) throws IOException {
        Files.createDirectories(out);
        ReflexVcg generator = ReflexVcg.load(source);
        generator.setExtraInvariantSelection(selection);
        generator.setSmtSolver(solver);
        generator.setTemporalStyle(AnnTranslator.TemporalStyle.EXPLICIT);
        generator.setKeepCores(true);
        if (store != null) {
            generator.setStore(store, mode);
        }
        generator.generate(out);
        return generator;
    }

    private static Path write(Path dir, String text) throws IOException {
        Files.createDirectories(dir);
        Path source = dir.resolve("handDryer.rcs");
        Files.writeString(source, text, StandardCharsets.UTF_8);
        return source;
    }

    private static List<SmtDischarger.PartCore> parts(ReflexVcg generator) {
        List<SmtDischarger.PartCore> parts = new ArrayList<>();
        generator.getSmtOutcomes().forEach(outcome -> parts.addAll(outcome.cores()));
        return parts;
    }

    @Test
    void theCoresSayWhichExtraInvariantsAProofNeeded(@TempDir Path dir) throws IOException {
        Optional<SmtSolver> solver = SmtSolver.locate(null);
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        Path out = dir.resolve("out");
        // No store: the cores are found and reported, only not kept.
        ReflexVcg generator = run(DRYER, out, null, null, Selection.low(), solver.get());

        List<SmtDischarger.PartCore> parts = parts(generator);
        assertTrue(parts.stream().anyMatch(SmtDischarger.PartCore::coreKnown), "cores are found without a store");
        boolean someNeeded = false;
        for (SmtDischarger.PartCore part : parts) {
            if (!part.coreKnown()) {
                continue;
            }
            assertTrue(part.assumed().containsAll(part.extras()),
                    part.label() + ": a core needs only what the condition assumed: " + part);
            someNeeded |= !part.extras().isEmpty();
            assertFalse(part.hypotheses().stream().anyMatch(h -> h.startsWith("h_extra_inv")),
                    "the mid and low invariants are assumed one by one: " + part);
        }
        assertTrue(someNeeded, "some proof needs an extra invariant");

        String report = Files.readString(out.resolve("SmtReport.txt"), StandardCharsets.UTF_8);
        assertTrue(report.contains("Extra invariants in the proofs' unsat cores"), report);
        assertTrue(report.contains("extra_vars_Dryer_Wait"), report);
        String cores = Files.readString(out.resolve("SmtCores.txt"), StandardCharsets.UTF_8);
        assertTrue(cores.contains("proved (now), core h_"), cores);
        assertTrue(cores.contains("extra invariants: extra_"), cores);
    }

    @Test
    void aProofIsReusedThroughItsCoreWhereWhatItNeededIsUnchanged(@TempDir Path dir) throws IOException {
        Optional<SmtSolver> solver = SmtSolver.locate(null);
        assumeTrue(solver.isPresent(), "no cvc5 to run");
        String original = Files.readString(DRYER, StandardCharsets.UTF_8).replace("\r\n", "\n");
        Path out = dir.resolve("out");
        Path store = dir.resolve("store");
        run(write(dir.resolve("a"), original), out, store, IncrementalRun.Mode.INCREMENTAL, Selection.low(),
                solver.get());

        // The timeout changes constants and the timer's extra invariant, and nothing else.
        ReflexVcg longer = run(write(dir.resolve("b"), Mutations.once(original, "TIMEOUT = 0t2s", "TIMEOUT = 0t3s")),
                out, store, IncrementalRun.Mode.VERIFY, Selection.low(), solver.get());
        int byCore = 0;
        for (SmtDischarger.PartCore part : parts(longer)) {
            if ("recorded core".equals(part.how())) {
                byCore++;
                assertFalse(part.hypotheses().contains("h_base_inv_constants"), "constants changed: " + part);
                assertFalse(part.extras().contains("extra_timer_Dryer_Work"), "the timer bound changed: " + part);
            }
        }
        assertTrue(byCore > 0, "the proofs that needed neither are reused through their cores");
        assertFalse(longer.getIncrementalReport().contains("the cache is wrong"), longer.getIncrementalReport());

        // Fewer extra invariants: a core that never named the dropped ones is still found, the
        // hypotheses stating them being no part of the index cores are looked up by.
        ReflexVcg fewer = run(write(dir.resolve("c"), Mutations.once(original, "TIMEOUT = 0t2s", "TIMEOUT = 0t3s")),
                out, store, IncrementalRun.Mode.VERIFY, Selection.mid(), solver.get());
        long reused = parts(fewer).stream().filter(p -> "recorded core".equals(p.how())).count();
        assertTrue(reused > 0, "cores not naming the dropped invariants are reused");
        assertFalse(fewer.getIncrementalReport().contains("the cache is wrong"), fewer.getIncrementalReport());
    }
}
