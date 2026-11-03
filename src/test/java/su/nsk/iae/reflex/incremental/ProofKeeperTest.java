package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proofs written into condition files, across regenerations (C2.2 of the incremental
 * specification), and the files the generator leaves alone.
 */
class ProofKeeperTest {

    private static final Path LIGHTS = Path.of("src/test/resources/programs-case/trafficLights.rcs");

    private static List<VcWriter.Written> generate(Path source, Path out, VcWriter.Naming naming) throws IOException {
        Files.createDirectories(out);
        ReflexVcg generator = ReflexVcg.load(source);
        generator.setNaming(naming);
        generator.generate(out);
        return generator.getWritten();
    }

    private static Path copy(Path dir, String text) throws IOException {
        Files.createDirectories(dir);
        Path source = dir.resolve("trafficLights.rcs");
        Files.writeString(source, text, StandardCharsets.UTF_8);
        return source;
    }

    private static String read(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void generatingAgainUnchangedTouchesNoFile(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        generate(LIGHTS, out, VcWriter.Naming.NUMBERED);
        Path first = out.resolve("TrafficLights_VC1.thy");
        IncrementalMutationTest.prove(first, "  by simp");
        // The proof written in changes what the file's status says of it, once.
        generate(LIGHTS, out, VcWriter.Naming.NUMBERED);
        assertTrue(read(first).contains("=unchecked"), read(first));
        Map<Path, FileTime> times = new LinkedHashMap<>();
        FileTime old = FileTime.fromMillis(0);
        try (Stream<Path> files = Files.list(out)) {
            for (Path file : files.toList()) {
                Files.setLastModifiedTime(file, old);
                times.put(file, old);
            }
        }
        List<VcWriter.Written> again = generate(LIGHTS, out, VcWriter.Naming.NUMBERED);
        times.forEach((file, time) -> {
            try {
                assertEquals(time, Files.getLastModifiedTime(file), file + " was rewritten unchanged");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(read(first).contains("  by simp"), "the proof is where it was");
        assertEquals(ProofKeeper.Status.KEPT, again.stream()
                .filter(w -> w.name().equals("TrafficLights_VC1")).findFirst().orElseThrow().proof());
    }

    @Test
    void aProofFollowsItsConditionWhenTheNumberingShifts(@TempDir Path dir) throws IOException {
        String original = read(LIGHTS);
        Path out = dir.resolve("out");
        List<VcWriter.Written> before = generate(copy(dir.resolve("a"), original), out, VcWriter.Naming.NUMBERED);
        VcWriter.Written last = before.get(before.size() - 1);
        IncrementalMutationTest.prove(out.resolve(last.name() + ".thy"), "  by (simp add: the_last_one)");

        // A new branch early in the program adds conditions ahead of the last one.
        String mutated = Mutations.once(original, "\t\t\tif (button) {\n\t\t\t\tbpressed = true;\n\t\t\t}",
                "\t\t\tif (button) {\n\t\t\t\tbpressed = true;\n\t\t\t} else if (bpressed) {\n\t\t\t\tbpressed = true;\n\t\t\t}");
        List<VcWriter.Written> after = generate(copy(dir.resolve("b"), mutated), out, VcWriter.Naming.NUMBERED);
        VcWriter.Written moved = after.stream().filter(w -> w.key().equals(last.key())).findFirst().orElseThrow();
        assertEquals(ProofKeeper.Status.KEPT, moved.proof());
        assertTrue(read(out.resolve(moved.name() + ".thy")).contains("the_last_one"),
                "the proof is in the file of the condition it was written for, now " + moved.name());
    }

    @Test
    void stableNamesKeepAConditionInItsFile(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        List<VcWriter.Written> written = generate(LIGHTS, out, VcWriter.Naming.STABLE);
        for (VcWriter.Written w : written) {
            assertTrue(w.name().matches("TrafficLights_[A-Z]+_[0-9a-f]{12}"), w.name());
            assertEquals(w.name(), "TrafficLights_" + w.name().split("_")[1] + "_" + Hashing.prefix(w.key(), 12));
        }
    }

    private static final Path LOOPS = Path.of("src/test/resources/programs-new/loopSum.rcs");

    /**
     * The one-lemma shape of an earlier generator, as export-case-study.sh wrote it: no
     * header, no markers, the proof after shows. Built here from a condition's hypotheses and
     * goal, which for a condition about a loop body are what that generator printed.
     */
    private static String oneLemma(String theory, VcFile current, String proof) {
        String goal = current.part("condition").statement();
        goal = goal.substring(goal.indexOf(": \"") + 2);
        return "theory " + theory + "\n\timports LoopSumTheory LoopInvariants Requirements\nbegin\n"
                + "lemma\nassumes " + String.join("\n\tand ", ProofKeeper.assumptions(current.context()))
                + "\nshows " + goal + "\n" + proof + "\nend";
    }

    @Test
    void aProofOfAFileFromBeforeKeysIsMigratedByItsLemma(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        List<VcWriter.Written> written = generate(LOOPS, out, VcWriter.Naming.NUMBERED);
        VcWriter.Written step = written.stream()
                .filter(w -> w.kind() == su.nsk.iae.reflex.vc.VerificationCondition.Kind.LOOP_PRESERVED)
                .findFirst().orElseThrow();
        Path file = out.resolve(step.name() + ".thy");
        VcFile current = VcFile.read(file);
        Path old = out.resolve("LoopSum_VC99.thy");
        Files.delete(file);
        Files.writeString(old, oneLemma("LoopSum_VC99", current, "  by (auto simp add: legacy)"));
        VcFile read = VcFile.read(old);
        assertNotNull(read);
        assertEquals(0, read.version());

        List<VcWriter.Written> again = generate(LOOPS, out, VcWriter.Naming.NUMBERED);
        VcWriter.Written migrated = again.stream().filter(w -> w.name().equals(step.name())).findFirst().orElseThrow();
        assertEquals(ProofKeeper.Status.MIGRATED, migrated.proof());
        assertTrue(VcFile.read(file).part("condition").proof().contains("by (auto simp add: legacy)"));
        assertFalse(Files.exists(old), "the old file is gone");
        assertTrue(Files.exists(dir.resolve("out/archive")), "but a copy of it is archived");
    }

    /**
     * A file of the earlier keyed shape - one lemma, one proof - for a condition that now has
     * parts: the whole proof cannot be placed in any one part unseen, so each part quotes it
     * beside sorry, for Isabelle to try.
     */
    @Test
    void aWholeLemmaProofIsOfferedToEveryPart(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        List<VcWriter.Written> written = generate(LIGHTS, out, VcWriter.Naming.NUMBERED);
        VcWriter.Written cycle = written.get(1);
        Path file = out.resolve(cycle.name() + ".thy");
        Files.writeString(file, "theory " + cycle.name() + "\n\timports TrafficLightsTheory LoopInvariants Requirements\n"
                + "begin\n(* GENERATED key=" + cycle.key() + " keyhash=" + VcFile.keyHash(cycle.key()) + " fp=00 *)\n"
                + "lemma\nassumes base_inv:\"inv(st0)\"\nshows \"inv(st_final)\"\n"
                + VcFile.PROOF_BEGIN + "\n  using assms by (auto simp add: whole)\n" + VcFile.PROOF_END + "\nend");
        assertEquals(1, VcFile.read(file).version());

        VcWriter.Written again = generate(LIGHTS, out, VcWriter.Naming.NUMBERED).get(1);
        assertEquals(ProofKeeper.Status.STALE, again.proof());
        VcFile now = VcFile.read(file);
        for (VcFile.PartBlock part : now.parts()) {
            assertEquals("  using assms by (auto simp add: whole)", ProofKeeper.quotedProof(part.proof()), part.name());
            assertFalse(part.hasProof());
        }
    }

    @Test
    void aProofWhoseConditionIsGoneIsArchived(@TempDir Path dir) throws IOException {
        String original = read(LIGHTS);
        Path out = dir.resolve("out");
        List<VcWriter.Written> before = generate(copy(dir.resolve("a"), original), out, VcWriter.Naming.STABLE);
        VcWriter.Written through = before.stream()
                .filter(w -> w.key().contains("S:Controller.redAfterMinimalRed")).findFirst().orElseThrow();
        IncrementalMutationTest.prove(out.resolve(through.name() + ".thy"), "  by (simp add: gone)");

        // The operands swapped: the if is another if, and the conditions through it new ones.
        generate(copy(dir.resolve("b"), Mutations.once(original, "if (bpressed || button)", "if (button || bpressed)")),
                out, VcWriter.Naming.STABLE);
        assertFalse(Files.exists(out.resolve(through.name() + ".thy")));
        try (Stream<Path> archived = Files.walk(out.resolve("archive"))) {
            assertTrue(archived.anyMatch(f -> f.getFileName().toString().equals(through.name() + ".thy")),
                    "the file of a condition that no longer exists is archived, proof and all");
        }
    }

    @Test
    void aStaleProofQuotesTheOldOne(@TempDir Path dir) {
        String block = "(* STALE-PROOF fp=00\n   The condition changed\n   It is kept here to be tried again, with comment markers spaced out:\n"
                + "  by (simp ( * a comment * ))\n*)\n  sorry";
        assertEquals("  by (simp (* a comment *))", ProofKeeper.quotedProof(block));
        assertFalse(VcFile.isProof(block), "a stale block is no proof");
        assertTrue(VcFile.isProof("  by simp"));
        assertFalse(VcFile.isProof("  (* nothing yet *)\n  sorry"));
    }
}
