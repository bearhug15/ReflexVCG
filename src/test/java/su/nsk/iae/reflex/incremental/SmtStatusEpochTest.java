package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.smt.SmtSolver;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SmtStatusEpochTest {
    @TempDir Path directory;

    @Test void legacyAndUnknownEpochKeepIsabelleButNeverSolverAndAreNotPromotedByCarrying() throws Exception {
        String body = "theory P imports Main\nbegin\nlemma manual: True by simp\nend\n";
        String fingerprint = "a".repeat(64), environment = "theories";
        Path file = directory.resolve("P.thy");
        var parts = Map.of("automatic", ConditionStatus.Part.SOLVER, "manual", ConditionStatus.Part.ISABELLE);
        String hash = ConditionStatus.fileHash(body, environment);
        var current = new ConditionStatus(ConditionStatus.shortFingerprint(fingerprint), hash, parts);
        Files.writeString(file, ConditionStatus.with(body, current));
        assertEquals(parts, ConditionStatus.trusted(file, fingerprint, environment));
        for (String epoch : Arrays.asList(null, "1", "999")) {
            var old = new ConditionStatus(ConditionStatus.shortFingerprint(fingerprint), hash, parts, epoch);
            String text = ConditionStatus.with(body, old);
            // Include the historical spelling 'proved', even though new code would call it open.
            text = text.replace("STATUS open", "STATUS proved");
            Files.writeString(file, text);
            assertFalse(ConditionStatus.read(text).orElseThrow().proved());
            assertEquals(Map.of("manual", ConditionStatus.Part.ISABELLE), ConditionStatus.trusted(file, fingerprint, environment));
            assertEquals(hash, ConditionStatus.fileHash(text, environment));
            assertEquals(body, ConditionStatus.without(text));
            String carried = ConditionStatus.carried(text, body);
            assertEquals(epoch, ConditionStatus.read(carried).orElseThrow().solverEpoch());
            Files.writeString(file, carried);
            assertEquals(Map.of("manual", ConditionStatus.Part.ISABELLE), ConditionStatus.trusted(file, fingerprint, environment));
            assertTrue(ConditionStatus.trusted(file, fingerprint, "changed theories").isEmpty());
        }
    }

    private ReflexVcg generate(Path out) throws Exception {
        Files.createDirectories(out);
        var generator = ReflexVcg.load(Path.of("src/test/resources/programs-case/handDryer.rcs"));
        generator.generate(out);
        return generator;
    }

    @Test void summaryWithoutTheoryRequiresCurrentEpochAndMatchingFingerprint() throws Exception {
        Path out = directory.resolve("out");
        var g = generate(out);
        var first = g.getWritten().get(0);
        Files.delete(out.resolve(first.name() + ".thy"));
        var outcomes = Map.of(first.name(), new SmtDischarger.Outcome(first.name(), SmtDischarger.Status.PROVED, "", 0, ""));
        var verdict = VerificationGate.check(out, "HandDryer", g.getWritten(), outcomes, Optional.empty(), null, 0, 0);
        Statuses.write(out, "HandDryer", g.getWritten(), verdict.standing(), g.optionsDescription());
        Path summary = out.resolve(Statuses.FILE);
        String current = Files.readString(summary);
        assertEquals(ConditionStatus.Part.SOLVER, Statuses.trusted(out, "HandDryer", g.getWritten())
                .get(first.name()).get(VerificationGate.WHOLE));
        for (String replacement : List.of("", " smt=1", " smt=999")) {
            Files.writeString(summary, current.replace(" smt=" + SmtSolver.CACHE_EPOCH, replacement));
            assertFalse(Statuses.trusted(out, "HandDryer", g.getWritten()).containsKey(first.name()));
        }
        Files.writeString(summary, current.replace("fp=" + ConditionStatus.shortFingerprint(first.fingerprint()), "fp=0000000000000000"));
        assertFalse(Statuses.trusted(out, "HandDryer", g.getWritten()).containsKey(first.name()));
    }

    @Test void recheckDoesNotAcceptLegacySolverPartsAndDoesNotRewriteProofs() throws Exception {
        Path out = directory.resolve("recheck");
        var g = generate(out);
        var first = g.getWritten().get(0);
        Path file = out.resolve(first.name() + ".thy");
        String body = ConditionStatus.without(Files.readString(file));
        Map<String, ConditionStatus.Part> parts = new LinkedHashMap<>();
        VcFile.read(file).parts().forEach(p -> parts.put(p.name(), ConditionStatus.Part.SOLVER));
        Files.writeString(file, ConditionStatus.with(body, new ConditionStatus(
                ConditionStatus.shortFingerprint(first.fingerprint()), null, parts, null)));
        var verdict = ReflexVcg.load(Path.of("src/test/resources/programs-case/handDryer.rcs"))
                .recheck(out, 1, Optional.empty());
        assertFalse(verdict.verified());
        assertTrue(verdict.standing().get(first.name()).stream().noneMatch(p -> p.status() == ConditionStatus.Part.SOLVER));
        assertEquals(body, ConditionStatus.without(Files.readString(file)));
        assertTrue(ConditionStatus.read(Files.readString(file)).orElseThrow().currentSolverEpoch());
    }
}
