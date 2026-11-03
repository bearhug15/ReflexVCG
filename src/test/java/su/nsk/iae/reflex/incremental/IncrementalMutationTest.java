package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every mutation of the specification, put through an incremental run (section 9.1 of
 * incremental-vcgen-spec.md, the differential check, without the solver):
 *
 * <ol>
 *   <li>the original program is generated against a store, and a made-up proof written
 *       into every condition file it produced, as a person proving them would;</li>
 *   <li>the mutated program is generated into the same directory against the same store;</li>
 *   <li>the mutated program is generated again into an empty directory, with no store.</li>
 * </ol>
 *
 * <p>Then: the two runs of the mutated program produce the same conditions, key for key
 * and fingerprint for fingerprint (I5: nothing lost, nothing gained by the store); a proof
 * is kept exactly where its condition's fingerprint is unchanged; and every proof written
 * is still somewhere - in the condition it was written for, beside sorry in that
 * condition's new version, or in the archive (I7). What each mutation keeps of the keys and
 * fingerprints is measured, and written to target/incremental-mutations.txt; where a
 * mutation is local, that it changes nothing outside the place it touches is asserted.
 */
class IncrementalMutationTest {

    private static final List<String> MEASURED = new ArrayList<>();

    static Stream<Mutations.Mutation> mutations() {
        return Mutations.all().stream();
    }

    /** What one run produced: its conditions by key, and their files' contents by key. */
    record Run(Map<String, VcWriter.Written> byKey, Map<String, VcFile> files) {
        Set<String> keys() {
            return byKey.keySet();
        }

        String fingerprint(String key) {
            return byKey.get(key).fingerprint();
        }
    }

    static Run generate(Path source, Path out, Path store) throws IOException {
        Files.createDirectories(out);
        ReflexVcg generator = ReflexVcg.load(source);
        if (store != null) {
            generator.setStore(store, IncrementalRun.Mode.INCREMENTAL);
        }
        generator.generate(out);
        Map<String, VcWriter.Written> byKey = new LinkedHashMap<>();
        Map<String, VcFile> files = new LinkedHashMap<>();
        for (VcWriter.Written written : generator.getWritten()) {
            byKey.put(written.key(), written);
            files.put(written.key(), VcFile.read(out.resolve(written.name() + ".thy")));
        }
        return new Run(byKey, files);
    }

    static Path writeSource(Path dir, Path original, String text) throws IOException {
        Files.createDirectories(dir);
        Path source = dir.resolve(original.getFileName());
        Files.writeString(source, text, StandardCharsets.UTF_8);
        return source;
    }

    /** Writes a proof into the proof block of one part of a condition file, as a person would. */
    static void prove(Path file, String part, String proof) throws IOException {
        prove(file, Map.of(part, proof));
    }

    /** Writes the same proof into every part of a condition file. */
    static void prove(Path file, String proof) throws IOException {
        Map<String, String> proofs = new LinkedHashMap<>();
        VcFile.read(file).parts().forEach(part -> proofs.put(part.name(), proof));
        prove(file, proofs);
    }

    /** Writes proofs into the blocks of the named parts, the file read and written once. */
    static void prove(Path file, Map<String, String> proofs) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        for (Map.Entry<String, String> entry : proofs.entrySet()) {
            int begin = text.indexOf(VcFile.proofBegin(entry.getKey())) + VcFile.proofBegin(entry.getKey()).length();
            int end = text.indexOf(VcFile.proofEnd(entry.getKey()));
            text = text.substring(0, begin) + "\n" + entry.getValue() + "\n" + text.substring(end);
        }
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    /**
     * The made-up proof of one part: unique to it, and naming the definition of the
     * requirement it proves - as a real proof unfolding only what it needs would - so that
     * which proofs a definition change reaches can be checked.
     */
    static String proofOf(String key, String part) {
        String unique = "proof_" + VcFile.keyHash(key) + "_" + part;
        return part.startsWith("req_") || part.equals("constants")
                ? "  by (simp add: " + part + "_def " + unique + ")"
                : "  by (simp add: " + unique + ")";
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mutations")
    void mutation(Mutations.Mutation mutation, @TempDir Path dir) throws IOException {
        String original = Files.readString(mutation.program(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        String mutated = mutation.edit().apply(original);
        assertNotEquals(original, mutated);

        Path out = dir.resolve("out");
        Path store = dir.resolve("store");
        Run before = generate(writeSource(dir.resolve("a"), mutation.program(), original), out, store);

        // Somebody proves every part of every condition.
        Map<String, String> proofs = new LinkedHashMap<>();
        for (Map.Entry<String, VcFile> entry : before.files().entrySet()) {
            Map<String, String> ofFile = new LinkedHashMap<>();
            for (VcFile.PartBlock part : entry.getValue().parts()) {
                String proof = proofOf(entry.getKey(), part.name());
                ofFile.put(part.name(), proof);
                proofs.put(entry.getKey() + "#" + part.name(), proof);
            }
            prove(entry.getValue().path(), ofFile);
        }

        Path mutatedSource = writeSource(dir.resolve("b"), mutation.program(), mutated);
        Run after = generate(mutatedSource, out, store);
        Run fresh = generate(mutatedSource, dir.resolve("fresh"), null);

        // I5: the store neither loses nor adds a condition.
        assertEquals(pairs(fresh), pairs(after), "an incremental run produces what a full one does");

        // An unchanged condition keeps every proof; a changed one keeps a part's proof or
        // quotes it beside sorry, and never drops it.
        Set<String> provedFingerprints = before.byKey().values().stream()
                .map(VcWriter.Written::fingerprint).collect(Collectors.toSet());
        for (VcWriter.Written written : after.byKey().values()) {
            boolean unchanged = provedFingerprints.contains(written.fingerprint());
            VcFile file = after.files().get(written.key());
            for (ProofKeeper.PartDecision part : written.parts()) {
                VcFile.PartBlock block = file.part(part.part());
                if (unchanged) {
                    assertEquals(ProofKeeper.Status.KEPT, part.status(),
                            written.name() + " " + part.part() + ": an unchanged condition keeps its proofs");
                    assertEquals(proofs.get(written.key() + "#" + part.part()).strip(), block.proof().strip());
                }
                if (part.status() == ProofKeeper.Status.KEPT) {
                    // A proof written for this condition, its names renamed if they moved.
                    assertTrue(block.hasProof(), written.name() + " " + part.part());
                    assertTrue(block.proof().contains("proof_" + VcFile.keyHash(written.key()) + "_"),
                            written.name() + " " + part.part() + ": " + block.proof());
                } else if (part.status() == ProofKeeper.Status.STALE) {
                    assertTrue(block.proof().contains("STALE-PROOF"), written.name() + " " + part.part());
                    assertFalse(block.hasProof(), "a stale proof is not used as one");
                }
            }
        }

        // I7: every proof written is still somewhere.
        String everything = allText(out);
        for (Map.Entry<String, String> proof : proofs.entrySet()) {
            assertTrue(everything.contains(proof.getValue().strip()),
                    "the proof of " + proof.getKey() + " was lost");
        }

        expectations(mutation, before, after);
        measure(mutation, before, after);
    }

    /** The conditions of a run as (key, fingerprint) pairs. */
    private static Set<String> pairs(Run run) {
        Set<String> pairs = new LinkedHashSet<>();
        run.byKey().forEach((key, written) -> pairs.add(key + " " + written.fingerprint()));
        return pairs;
    }

    /** Every .thy file under a directory, the archive included, as one text. */
    private static String allText(Path out) throws IOException {
        StringBuilder text = new StringBuilder();
        try (Stream<Path> files = Files.walk(out)) {
            for (Path file : files.filter(f -> f.getFileName().toString().contains(".thy")).sorted().toList()) {
                text.append(Files.readString(file, StandardCharsets.UTF_8)).append('\n');
            }
        }
        return text.toString();
    }

    /**
     * What a local mutation must leave alone: the conditions whose path does not pass the
     * place it touches keep their key and their fingerprint.
     */
    private static void expectations(Mutations.Mutation mutation, Run before, Run after) {
        switch (mutation.id()) {
            case "M11" -> {
                // The else branch of heatUp's if (iHighTemp): only the paths taking it change.
                assertEquals(before.keys(), after.keys(), "M11 changes no key: the empty else was a branch already");
                String elseBranch = elseOf(before, "S:ForceSterilization.heatUp");
                unchangedAway(before, after, elseBranch);
                changedThrough(before, after, elseBranch);
            }
            case "M2", "M5" -> {
                // An assignment is no decision: no key changes.
                assertEquals(before.keys(), after.keys(), mutation.id() + " changes no key");
                unchangedAway(before, after, "S:ForceSterilization.heatUp");
                changedThrough(before, after, "S:ForceSterilization.heatUp");
            }
            case "M6", "M7" -> {
                assertEquals(before.keys(), after.keys(), mutation.id() + " changes no key");
                // A requirement added changes no proof, though it is numbered in front of one
                // and renames it; one strengthened changes only the proofs naming its
                // definition - here, those of its own parts. M6 adds the third program
                // requirement, req_2, and the old req_2 is now req_3; M7 strengthens req_1.
                for (VcWriter.Written written : after.byKey().values()) {
                    for (ProofKeeper.PartDecision part : written.parts()) {
                        ProofKeeper.Status expected = mutation.id().equals("M6") && part.part().equals("req_2")
                                ? ProofKeeper.Status.NEW
                                : mutation.id().equals("M7") && part.part().equals("req_1")
                                ? ProofKeeper.Status.STALE : ProofKeeper.Status.KEPT;
                        assertEquals(expected, part.status(), written.name() + " " + part.part());
                    }
                    if (mutation.id().equals("M6") && written.kind() == su.nsk.iae.reflex.vc.VerificationCondition.Kind.MAIN) {
                        String moved = after.files().get(written.key()).part("req_3").proof();
                        assertTrue(moved.contains("req_3_def") && moved.contains("_req_2)"),
                                "the old req_2's proof follows it to req_3, renamed: " + moved);
                    }
                }
                for (String key : before.keys()) {
                    VcWriter.Written was = before.byKey().get(key);
                    if (was.kind() == su.nsk.iae.reflex.vc.VerificationCondition.Kind.MAIN) {
                        assertNotEquals(was.fingerprint(), after.fingerprint(key),
                                key + ": inv changed, so every condition proving it did");
                        if (mutation.id().equals("M7")) {
                            // C1.2: the lemma's text is the same; only the definition it names
                            // changed. (Adding one, M6, adds a hypothesis and a part.)
                            assertEquals(before.files().get(key).canonicalLemma(),
                                    after.files().get(key).canonicalLemma(), key);
                        }
                    }
                }
            }
            case "M10" -> unchangedAway(before, after, "S:Controller.redAfterMinimalRed");
            case "M12" -> assertTrue(after.keys().containsAll(before.keys()),
                    "a case added keeps every key of the cases that were there");
            case "M3", "M4" -> assertTrue(after.keys().stream().anyMatch(k -> !before.keys().contains(k)),
                    mutation.id() + " makes paths possible that were not");
            default -> {
                // M1, M8, M9: global by nature; measured only.
            }
        }
    }

    /** The decision taking the else branch of the first if in a state, read off the keys. */
    private static String elseOf(Run run, String state) {
        for (String key : run.keys()) {
            String[] decisions = key.substring(key.indexOf('|') + 1).split("/");
            for (int i = 0; i + 1 < decisions.length; i++) {
                if (decisions[i].equals(state) && decisions[i + 1].startsWith("IF:")) {
                    // With the state in front: the same condition can be tested in another state.
                    return state + "/" + decisions[i + 1].replaceAll("=[TF]$", "=F");
                }
            }
        }
        throw new IllegalStateException("no if in " + state);
    }

    /** Conditions whose key does not pass {@code decision} are untouched, key and content. */
    private static void unchangedAway(Run before, Run after, String decision) {
        for (String key : before.keys()) {
            if (!key.contains(decision) && !key.startsWith("INIT|") && !key.startsWith("EXTRA|INIT")) {
                assertTrue(after.keys().contains(key), key + " does not pass " + decision + " and keeps its key");
                assertEquals(before.fingerprint(key), after.fingerprint(key),
                        key + " does not pass " + decision + " and keeps its fingerprint");
            }
        }
    }

    /** Cycle conditions passing {@code decision} changed. */
    private static void changedThrough(Run before, Run after, String decision) {
        for (String key : before.keys()) {
            if (key.startsWith("VC|") && key.contains(decision) && after.keys().contains(key)) {
                assertNotEquals(before.fingerprint(key), after.fingerprint(key), key + " passes " + decision);
            }
        }
    }

    private static void measure(Mutations.Mutation mutation, Run before, Run after) {
        long keysKept = before.keys().stream().filter(after.keys()::contains).count();
        long fingerprintsKept = before.keys().stream()
                .filter(k -> after.keys().contains(k) && before.fingerprint(k).equals(after.fingerprint(k))).count();
        long added = after.keys().stream().filter(k -> !before.keys().contains(k)).count();
        synchronized (MEASURED) {
            MEASURED.add(String.format("%-4s %-60s before %5d  after %5d  keys kept %5.1f%%  unchanged %5.1f%%  new %d",
                    mutation.id(), mutation.description(), before.keys().size(), after.keys().size(),
                    100.0 * keysKept / Math.max(1, before.keys().size()),
                    100.0 * fingerprintsKept / Math.max(1, before.keys().size()), added));
        }
    }

    @AfterAll
    static void report() throws IOException {
        List<String> lines = new ArrayList<>(MEASURED);
        lines.sort(String::compareTo);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/incremental-mutations.txt"), String.join("\n", lines) + "\n");
        lines.forEach(System.out::println);
    }
}
