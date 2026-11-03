package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.inv.Selection;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a fingerprint must take in (section 9.2 of incremental-vcgen-spec.md): change one
 * thing that bears on whether a condition holds, by as little as possible, and the
 * fingerprint of every condition it bears on must change. A fingerprint that stayed would
 * let a proof of one statement pass for another.
 *
 * <p>And the other way: what bears on nothing - a comment - changes nothing.
 */
class FingerprintTest {

    private static final Path LIGHTS = Path.of("src/test/resources/programs-case/trafficLights.rcs");
    private static final Path LOOPS = Path.of("src/test/resources/programs-new/loopSum.rcs");

    /** Fingerprints by key, for one version of a program. */
    private static Map<String, String> fingerprints(Path dir, String text, String file,
                                                    Consumer<ReflexVcg> configure) throws IOException {
        Files.createDirectories(dir);
        Path source = dir.resolve(file);
        Files.writeString(source, text, StandardCharsets.UTF_8);
        ReflexVcg generator = ReflexVcg.load(source);
        configure.accept(generator);
        Path out = dir.resolve("out");
        Files.createDirectories(out);
        generator.generate(out);
        Map<String, String> byKey = new LinkedHashMap<>();
        for (VcWriter.Written written : generator.getWritten()) {
            byKey.put(written.key(), written.fingerprint());
        }
        return byKey;
    }

    private static String read(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** Every condition of {@code before} that {@code after} has under its key changed. */
    private static void allChanged(Map<String, String> before, Map<String, String> after, String what) {
        assertEquals(before.keySet(), after.keySet(), what + " changes no key");
        before.forEach((key, fingerprint) ->
                assertNotEquals(fingerprint, after.get(key), what + " must change " + key));
    }

    @Test
    void whatBearsOnTheConditionsChangesTheirFingerprints(@TempDir Path dir) throws IOException {
        String original = read(LIGHTS);
        Map<String, String> base = fingerprints(dir.resolve("base"), original, "trafficLights.rcs", g -> { });

        // A requirement: inv changes, the text of every cycle condition does not.
        allChanged(base, fingerprints(dir.resolve("requirement"), Mutations.once(original,
                "//[invariant: !light]", "//[invariant: !light && !light]"), "trafficLights.rcs", g -> { }),
                "a requirement edited");
        // A constant's value: constants changes, and every condition reaches it through inv.
        allChanged(base, fingerprints(dir.resolve("constant"), Mutations.once(original,
                "const time green_time_limit = 0t30s;", "const time green_time_limit = 0t31s;"),
                "trafficLights.rcs", g -> { }), "a constant changed");
        // The clock: ltime counts in it.
        allChanged(base, fingerprints(dir.resolve("clock"), Mutations.once(original,
                "program TrafficLights {\n\tclock 100;", "program TrafficLights {\n\tclock 50;"),
                "trafficLights.rcs", g -> { }), "the clock changed");
        // The derived invariants asked for: what inv holds, and what each condition assumes.
        Map<String, String> mid = fingerprints(dir.resolve("extra"), original, "trafficLights.rcs",
                g -> g.setExtraInvariantSelection(Selection.parse("mid")));
        assertTrue(base.entrySet().stream().anyMatch(e -> mid.containsKey(e.getKey())
                && !mid.get(e.getKey()).equals(e.getValue())), "asking for more extra invariants changes conditions");
    }

    @Test
    void aStepOrAGuardChangesTheConditionsPassingIt(@TempDir Path dir) throws IOException {
        String original = read(LIGHTS);
        Map<String, String> base = fingerprints(dir.resolve("base"), original, "trafficLights.rcs", g -> { });
        Map<String, String> step = fingerprints(dir.resolve("step"), Mutations.once(original,
                "\t\t\t\tbpressed = false;", "\t\t\t\tbpressed = true;"), "trafficLights.rcs", g -> { });
        Map<String, String> guard = fingerprints(dir.resolve("guard"), Mutations.once(original,
                "\t\t\tif (button) {", "\t\t\tif (!button) {"), "trafficLights.rcs", g -> { });
        for (String key : base.keySet()) {
            if (key.contains("S:Controller.redToGreen/TO=T")) {
                assertNotEquals(base.get(key), step.get(key), key + " assigns bpressed");
            }
        }
        // The if's condition names it, so its decisions are new keys; what took it is gone.
        assertTrue(base.keySet().stream().anyMatch(k -> k.contains("S:Controller.minimalRed/IF:") && !guard.containsKey(k)));
    }

    @Test
    void aLoopInvariantChangesTheLoopsConditions(@TempDir Path dir) throws IOException {
        String original = read(LOOPS);
        String annotation = original.substring(original.indexOf("[invariant:"), original.indexOf(']',
                original.indexOf("[invariant:")) + 1);
        String weakened = annotation.replace("[invariant: ", "[invariant: true || ");
        Map<String, String> base = fingerprints(dir.resolve("base"), original, "loopSum.rcs", g -> { });
        Map<String, String> after = fingerprints(dir.resolve("loop"), Mutations.once(original, annotation, weakened),
                "loopSum.rcs", g -> { });
        for (String key : base.keySet()) {
            if (key.startsWith("LOOPENTRY") || key.startsWith("LOOPSTEP")) {
                assertNotEquals(base.get(key), after.get(key), key + " states the loop's invariant");
            }
        }
    }

    @Test
    void aCommentChangesNothing(@TempDir Path dir) throws IOException {
        String original = read(LIGHTS);
        Map<String, String> base = fingerprints(dir.resolve("base"), original, "trafficLights.rcs", g -> { });
        Map<String, String> commented = fingerprints(dir.resolve("comment"),
                "// a comment that moves every line down\n\n" + Mutations.once(original,
                        "\t\tstate green {", "\t\t// and one inside\n\t\tstate green {"), "trafficLights.rcs", g -> { });
        assertEquals(base, commented, "a comment bears on no condition");
    }

    @Test
    void theFixedTheoriesAndTheSchemeAreTakenIn() {
        Definitions one = new Definitions(List.of("ReflexTheory/ReflexBase.thy"));
        Definitions two = new Definitions(List.of("ReflexTheory/ReflexBase.thy", "ReflexTheory/ReflexLemmas.thy"));
        assertNotEquals(one.closureOf("inv"), two.closureOf("inv"), "a theory added is part of every fingerprint");

        one.define("inv", "definition inv where \"inv s = req s\"");
        one.define("req", "definition req where \"req s = True\"");
        String before = one.closureOf("lemma shows \"inv st\"");
        one.define("req", "definition req where \"req s = False\"");
        assertNotEquals(before, one.closureOf("lemma shows \"inv st\""), "a definition reached through another counts");
        one.define("other", "definition other where \"other s = True\"");
        String unrelated = one.closureOf("lemma shows \"inv st\"");
        one.define("other", "definition other where \"other s = False\"");
        assertEquals(unrelated, one.closureOf("lemma shows \"inv st\""), "a definition not reached does not");
    }

    @Test
    void boundNamesAndCommentsAreNotContent() {
        assertEquals(Canonical.of("(* note, line 7 *)\nlemma\nshows \"\\<forall> sa12. P sa12\""),
                Canonical.of("(* note, line 9 *)\nlemma\nshows \"\\<forall> sa3. P sa3\""));
        assertNotEquals(Canonical.of("shows \"\\<forall> sa1. \\<forall> sa2. P sa1 sa2\""),
                Canonical.of("shows \"\\<forall> sa1. \\<forall> sa2. P sa2 sa1\""), "the order they are bound in is content");
        assertEquals("lemma\n", Canonical.withoutComments("(* outer (* nested *) still *)\nlemma"));
    }
}
