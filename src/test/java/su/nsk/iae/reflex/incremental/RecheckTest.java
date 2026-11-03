package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.inv.Selection;
import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code --recheck}, with a stand-in for Isabelle that accepts {@code by simp} and nothing
 * else: what is built, what is kept, how the status lines change, and which folders are
 * refused.
 */
class RecheckTest {

    private static final Path LIGHTS = Path.of("src/test/resources/programs-case/trafficLights.rcs");

    /** Accepts a part whose proof says {@code by simp}; says the statement is wrong for {@code by auto}. */
    static final class StandIn implements Kernel {
        final List<IsabelleRunner.Job> jobs = new ArrayList<>();

        @Override
        public String describe() {
            return "stand-in";
        }

        @Override
        public Map<String, IsabelleRunner.Result> build(Path generated, String program, String purpose,
                                                        List<IsabelleRunner.Job> batch, long seconds) {
            Map<String, IsabelleRunner.Result> results = new LinkedHashMap<>();
            for (IsabelleRunner.Job job : batch) {
                jobs.add(job);
                VcFile expected = VcFile.parse(null, job.expected());
                assertTrue(expected.parts().stream().noneMatch(VcFile.PartBlock::hasProof),
                        "a part is checked against the statement as generated, with no proof: " + job.expected());
                Map<String, Boolean> proved = new LinkedHashMap<>();
                Map<String, String> why = new LinkedHashMap<>();
                VcFile file = VcFile.parse(null, job.text());
                for (VcFile.PartBlock part : file.parts()) {
                    String lemma = part.statement().substring("lemma ".length(), part.statement().indexOf(':'));
                    if (!job.lemmas().contains(lemma)) {
                        continue;
                    }
                    boolean ok = part.proof().contains("by simp");
                    proved.put(lemma, ok);
                    if (!ok) {
                        why.put(lemma, part.proof().contains("by auto") ? "statement" : "sorry");
                    }
                }
                results.put(job.theory(), new IsabelleRunner.Result(true, proved, why, ""));
            }
            return results;
        }
    }

    private static ReflexVcg generate(Path source, Path out) throws IOException {
        Files.createDirectories(out);
        ReflexVcg generator = ReflexVcg.load(source);
        generator.generate(out);
        return generator;
    }

    private static VerificationGate.Verdict recheck(Path source, Path out, Kernel kernel) throws IOException {
        return ReflexVcg.load(source).recheck(out, 60, Optional.ofNullable(kernel));
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static ConditionStatus status(Path file) throws IOException {
        return ConditionStatus.read(read(file)).orElseThrow(() -> new AssertionError("no status in " + file));
    }

    @Test
    void aProofWrittenByHandIsCheckedAndItsStatusUpdated(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        List<VcWriter.Written> written = generate(LIGHTS, out).getWritten();
        Path file = out.resolve(written.get(1).name() + ".thy");
        List<String> parts = VcFile.read(file).parts().stream().map(VcFile.PartBlock::name).toList();
        assertTrue(parts.size() >= 2, "a cycle with several parts: " + parts);
        assertTrue(status(file).parts().values().stream().allMatch(p -> p == ConditionStatus.Part.OPEN), read(file));
        assertTrue(read(out.resolve(Statuses.FILE)).contains("options x="), read(out.resolve(Statuses.FILE)));

        IncrementalMutationTest.prove(file, Map.of(parts.get(0), "  by simp", parts.get(1), "  by auto"));
        StandIn isabelle = new StandIn();
        VerificationGate.Verdict verdict = recheck(LIGHTS, out, isabelle);
        assertFalse(verdict.verified());
        assertEquals(1, isabelle.jobs.size(), "only the file holding proofs is built");
        assertEquals(ConditionStatus.Part.ISABELLE, status(file).parts().get(parts.get(0)));
        assertEquals(ConditionStatus.Part.FAILED, status(file).parts().get(parts.get(1)));
        assertTrue(verdict.report().contains("2 checked now, 1 of them accepted"), verdict.report());
        assertTrue(verdict.report().contains(parts.get(1) + ": statement"), verdict.report());
        assertTrue(read(file).contains("  by simp") && read(file).contains("  by auto"), "the proofs stay as written");
        assertTrue(read(out.resolve(Statuses.FILE)).contains(parts.get(0) + "=isabelle"));

        // Again: the accepted part is kept, the failed one tried again on its own.
        recheck(LIGHTS, out, isabelle);
        assertEquals(2, isabelle.jobs.size());
        IsabelleRunner.Job second = isabelle.jobs.get(1);
        assertFalse(VcFile.parse(null, second.text()).part(parts.get(0)).hasProof(),
                "the part already proved is at sorry in the copy built: " + second.text());
        assertEquals(ConditionStatus.Part.ISABELLE, status(file).parts().get(parts.get(0)));

        // Mended: the file changed, so both are built, and then nothing more is.
        IncrementalMutationTest.prove(file, parts.get(1), "  by simp");
        recheck(LIGHTS, out, isabelle);
        assertEquals(3, isabelle.jobs.size());
        assertEquals(ConditionStatus.Part.ISABELLE, status(file).parts().get(parts.get(0)));
        assertEquals(ConditionStatus.Part.ISABELLE, status(file).parts().get(parts.get(1)));
        recheck(LIGHTS, out, isabelle);
        assertEquals(3, isabelle.jobs.size(), "nothing left to build in that file");

        // A plain generation keeps what was found of a file that did not change.
        generate(LIGHTS, out);
        assertEquals(ConditionStatus.Part.ISABELLE, status(file).parts().get(parts.get(1)));
        // --check believes none of it: without Isabelle, the proof is unchecked.
        VerificationGate.Verdict strict = VerificationGate.check(out, "TrafficLights", written, Map.of(),
                Optional.empty(), null, 0, 60);
        assertTrue(strict.standing().get(written.get(1).name()).stream()
                .allMatch(p -> p.status() == ConditionStatus.Part.UNCHECKED || p.status() == ConditionStatus.Part.OPEN),
                strict.report());
    }

    @Test
    void withoutIsabelleAProofIsUnchecked(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        List<VcWriter.Written> written = generate(LIGHTS, out).getWritten();
        Path file = out.resolve(written.get(1).name() + ".thy");
        String part = VcFile.read(file).parts().get(0).name();
        IncrementalMutationTest.prove(file, part, "  by simp");
        VerificationGate.Verdict verdict = recheck(LIGHTS, out, null);
        assertFalse(verdict.verified());
        assertEquals(ConditionStatus.Part.UNCHECKED, status(file).parts().get(part));
        assertTrue(verdict.report().contains("Isabelle    not found"), verdict.report());
    }

    @Test
    void aProofRunningMlIsNotBuilt(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        List<VcWriter.Written> written = generate(LIGHTS, out).getWritten();
        Path file = out.resolve(written.get(1).name() + ".thy");
        String part = VcFile.read(file).parts().get(0).name();
        IncrementalMutationTest.prove(file, part, "  apply (tactic \\<open>all_tac\\<close>) by simp");
        StandIn isabelle = new StandIn();
        VerificationGate.Verdict verdict = recheck(LIGHTS, out, isabelle);
        assertTrue(isabelle.jobs.isEmpty(), "nothing else in the file holds a proof");
        assertEquals(ConditionStatus.Part.FAILED, status(file).parts().get(part));
        assertTrue(verdict.report().contains("the proof runs ML (tactic)"), verdict.report());
    }

    @Test
    void aFolderThatIsNotWhatTheProgramGeneratesIsNotChecked(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        List<VcWriter.Written> written = generate(LIGHTS, out).getWritten();
        Path file = out.resolve(written.get(1).name() + ".thy");
        String part = VcFile.read(file).parts().get(0).name();
        IncrementalMutationTest.prove(file, part, "  by simp");
        String proved = read(file);
        StandIn isabelle = new StandIn();

        // A statement edited outside the proof blocks.
        String statement = VcFile.read(file).parts().get(0).statement();
        Files.writeString(file, proved.replace(statement, statement.replaceFirst("\"[^\"]*\"$", "\"True\"")),
                StandardCharsets.UTF_8);
        String edited = read(file);
        VerificationGate.Verdict verdict = recheck(LIGHTS, out, isabelle);
        assertFalse(verdict.verified());
        assertTrue(verdict.report().contains("NOT CHECKED"), verdict.report());
        assertTrue(verdict.report().contains(written.get(1).name()
                + ".thy: differs from the generated condition outside its proof blocks"), verdict.report());
        assertEquals(edited, read(file), "nothing is written");
        assertTrue(isabelle.jobs.isEmpty());
        Files.writeString(file, proved, StandardCharsets.UTF_8);

        // A requirement weakened beneath the conditions.
        Path requirements = out.resolve("Requirements.thy");
        String original = read(requirements);
        Files.writeString(requirements, original.replaceFirst("definition", "definition (* weakened *)"),
                StandardCharsets.UTF_8);
        verdict = recheck(LIGHTS, out, isabelle);
        assertTrue(verdict.report().contains("Requirements.thy: differs from what the program generates"),
                verdict.report());
        Files.writeString(requirements, original, StandardCharsets.UTF_8);

        // The program changed since the folder was generated.
        String program = read(LIGHTS);
        Path changed = dir.resolve("trafficLights.rcs");
        Files.writeString(changed, Mutations.once(program, "red_to_green = 0t5s", "red_to_green = 0t6s"), StandardCharsets.UTF_8);
        verdict = recheck(changed, out, isabelle);
        assertTrue(verdict.report().contains("NOT CHECKED"), verdict.report());
        assertTrue(isabelle.jobs.isEmpty());

        // As generated, it is checked.
        assertFalse(recheck(LIGHTS, out, isabelle).report().contains("NOT CHECKED"));
        assertEquals(1, isabelle.jobs.size());
    }

    @Test
    void theOptionsTheFolderWasGeneratedWithAreUsed(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        Files.createDirectories(out);
        ReflexVcg generator = ReflexVcg.load(LIGHTS);
        generator.setExtraInvariantSelection(Selection.none());
        generator.generate(out);
        ReflexVcg again = ReflexVcg.load(LIGHTS);
        VerificationGate.Verdict verdict = again.recheck(out, 60, Optional.empty());
        assertTrue(again.getRecheckNote().contains("x=none"), again.getRecheckNote());
        assertFalse(verdict.report().contains("NOT CHECKED"), verdict.report());
    }

    @Test
    void aConditionTheSolverProvedWholeStaysProved(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        ReflexVcg generator = generate(LIGHTS, out);
        List<VcWriter.Written> written = generator.getWritten();
        // As a run with the solver leaves it: the condition proved, its file not written.
        String name = written.get(0).name();
        Map<String, SmtDischarger.Outcome> outcomes = Map.of(name,
                new SmtDischarger.Outcome(name, SmtDischarger.Status.PROVED, "", 0, ""));
        Files.delete(out.resolve(name + ".thy"));
        VerificationGate.Verdict decided = VerificationGate.check(out, "TrafficLights", written, outcomes,
                Optional.empty(), null, 0, 0);
        Statuses.write(out, "TrafficLights", written, decided.standing(), generator.optionsDescription());
        assertTrue(read(out.resolve(Statuses.FILE)).contains(name + " proved fp="), read(out.resolve(Statuses.FILE)));

        VerificationGate.Verdict verdict = recheck(LIGHTS, out, new StandIn());
        assertFalse(verdict.report().contains("NOT CHECKED"), verdict.report());
        assertEquals(ConditionStatus.Part.SOLVER, verdict.standing().get(name).get(0).status());
    }
}
