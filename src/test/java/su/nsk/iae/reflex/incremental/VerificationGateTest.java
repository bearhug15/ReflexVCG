package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The verdict without Isabelle: only what the solver proved counts, and the cross-checks
 * catch a condition that went missing between generation and proving.
 */
class VerificationGateTest {

    private static final Path LIGHTS = Path.of("src/test/resources/programs-case/trafficLights.rcs");

    private static List<VcWriter.Written> generate(Path out) throws IOException {
        Files.createDirectories(out);
        ReflexVcg generator = ReflexVcg.load(LIGHTS);
        generator.generate(out);
        return generator.getWritten();
    }

    private static VerificationGate.Verdict check(Path out, List<VcWriter.Written> written,
                                                  Map<String, SmtDischarger.Outcome> outcomes) {
        return VerificationGate.check(out, "TrafficLights", written, outcomes, Optional.empty(), null, 0, 60);
    }

    @Test
    void withoutIsabelleOnlyTheSolverCounts(@TempDir Path out) throws IOException {
        List<VcWriter.Written> written = generate(out);
        // A proof in a file proves nothing until Isabelle has built it.
        IncrementalMutationTest.prove(out.resolve(written.get(1).name() + ".thy"), "  by simp");
        VerificationGate.Verdict verdict = check(out, written, Map.of());
        assertFalse(verdict.verified());
        assertEquals(written.size(), verdict.open());
        assertTrue(verdict.report().contains("Isabelle    not found"), verdict.report());

        // Every condition proved by the solver, every file removed as the generator does.
        Map<String, SmtDischarger.Outcome> proved = new LinkedHashMap<>();
        for (VcWriter.Written w : written) {
            proved.put(w.name(), new SmtDischarger.Outcome(w.name(), SmtDischarger.Status.PROVED, "", 0, ""));
            Files.delete(out.resolve(w.name() + ".thy"));
        }
        assertTrue(check(out, written, proved).verified(), check(out, written, proved).report());
    }

    @Test
    void aConditionWithoutItsFileIsOpen(@TempDir Path out) throws IOException {
        List<VcWriter.Written> written = generate(out);
        Files.delete(out.resolve(written.get(2).name() + ".thy"));
        Map<String, SmtDischarger.Outcome> proved = new LinkedHashMap<>();
        for (VcWriter.Written w : written) {
            if (!w.equals(written.get(2))) {
                proved.put(w.name(), new SmtDischarger.Outcome(w.name(), SmtDischarger.Status.PROVED, "", 0, ""));
            }
        }
        VerificationGate.Verdict verdict = check(out, written, proved);
        assertFalse(verdict.verified());
        assertTrue(verdict.report().contains(written.get(2).name() + ": generated, but its file is missing"),
                verdict.report());
    }

    @Test
    void aConditionFileTheRunDidNotGenerateIsReported(@TempDir Path out) throws IOException {
        List<VcWriter.Written> written = generate(out);
        Files.copy(out.resolve(written.get(1).name() + ".thy"), out.resolve("TrafficLights_VC99.thy"));
        VerificationGate.Verdict verdict = check(out, written, Map.of());
        assertTrue(verdict.report().contains("TrafficLights_VC99: a condition file this run did not generate"),
                verdict.report());
    }

    @Test
    void aCaseStudyRootMustBuildEveryCondition(@TempDir Path out) throws IOException {
        List<VcWriter.Written> written = generate(out);
        Files.writeString(out.resolve("ROOT"), "session TrafficLights = HOL +\n  theories\n    "
                + written.get(0).name() + "\n", StandardCharsets.UTF_8);
        VerificationGate.Verdict verdict = check(out, written, Map.of());
        assertTrue(verdict.report().contains("ROOT does not build " + written.get(1).name()), verdict.report());
        // The ROOT tools/check-with-isabelle.sh leaves builds no condition, and is not held to it.
        Files.writeString(out.resolve("ROOT"), "session CheckBase = HOL +\n  theories\n    Requirements\n",
                StandardCharsets.UTF_8);
        assertFalse(check(out, written, Map.of()).report().contains("ROOT does not build"));
    }

    @Test
    void aPartTheSolverProvedNeedsNoProofInTheFile(@TempDir Path out) throws IOException {
        List<VcWriter.Written> written = generate(out);
        VcWriter.Written cycle = written.get(1);
        int parts = VcFile.read(out.resolve(cycle.name() + ".thy")).parts().size();
        List<Boolean> all = java.util.Collections.nCopies(parts, true);
        Map<String, SmtDischarger.Outcome> outcomes = new LinkedHashMap<>();
        outcomes.put(cycle.name(), new SmtDischarger.Outcome(cycle.name(), SmtDischarger.Status.OPEN, "", 0, "",
                new SmtDischarger.Metrics(0, 0, 0), parts, 0, 0, all));
        VerificationGate.Verdict verdict = check(out, written, outcomes);
        assertFalse(verdict.report().contains(cycle.name() + ":"), "every part of it is the solver's: " + verdict.report());
    }
}
