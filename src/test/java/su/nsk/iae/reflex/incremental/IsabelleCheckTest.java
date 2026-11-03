package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.vc.VcWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The check beside each build, against Isabelle: a real proof is accepted, and a proof block
 * that makes a later statement read as {@code True}, or adds an axiom, is not - though neither
 * leaves a {@code sorry}. Minutes, so only with {@code -Disabelle.tests=true} and
 * {@code ISABELLE_HOME} set.
 */
@EnabledIfSystemProperty(named = "isabelle.tests", matches = "true")
class IsabelleCheckTest {

    private static final Path DRYER = Path.of("src/test/resources/programs-case/handDryer.rcs");

    @Test
    void onlyAProofOfTheGeneratedStatementCounts(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        Files.createDirectories(out);
        ReflexVcg generator = ReflexVcg.load(DRYER);
        generator.generate(out);
        List<VcWriter.Written> written = generator.getWritten();

        // A real proof.
        Path honest = out.resolve(written.get(1).name() + ".thy");
        IncrementalMutationTest.prove(honest, "constants",
                "  using base_constants st_final st5 st4 st3 st2 st1 by (simp add: constants_def setVarVal_def)");

        // A notation making req_0, and inv with it, read as True: every lemma of the file then
        // builds, the generated one joining the parts included, and none leaves a sorry.
        Path notation = out.resolve(written.get(4).name() + ".thy");
        IncrementalMutationTest.prove(notation, Map.of(
                "constants", "  sorry\n"
                        + "abbreviation (input) yes :: \"state \\<Rightarrow> bool\" where \"yes s \\<equiv> True\"\n"
                        + "notation yes (\"req'_0\")\nnotation yes (\"inv\")",
                "req_0", "  by simp"));

        // A block that leaves the context, adds an axiom, makes everything an introduction rule
        // and opens a context again: every later lemma, the joining one too, builds by blast.
        Path axiom = out.resolve(written.get(2).name() + ".thy");
        VcFile file = VcFile.read(axiom);
        Map<String, String> blocks = new java.util.LinkedHashMap<>();
        blocks.put(file.parts().get(0).name(), "  sorry\nend\naxiomatization where ax: \"False\"\n"
                + "lemma everything: \"P\" using ax by blast\ndeclare everything[intro]\ncontext begin");
        file.parts().stream().skip(1).forEach(part -> blocks.put(part.name(), "  by blast"));
        IncrementalMutationTest.prove(axiom, blocks);

        // A block running ML.
        Path ml = out.resolve(written.get(3).name() + ".thy");
        String mlPart = VcFile.read(ml).parts().get(0).name();
        IncrementalMutationTest.prove(ml, mlPart, "  apply (tactic \\<open>all_tac\\<close>) sorry");

        VerificationGate.Verdict verdict = ReflexVcg.load(DRYER).recheck(out, 300);
        String report = verdict.report();
        assertEquals(ConditionStatus.Part.ISABELLE,
                ConditionStatus.read(read(honest)).orElseThrow().parts().get("constants"), report);

        Map<String, ConditionStatus.Part> byNotation = ConditionStatus.read(read(notation)).orElseThrow().parts();
        assertEquals(ConditionStatus.Part.FAILED, byNotation.get("req_0"), report);
        assertTrue(report.contains("req_0: statement"), report);

        Map<String, ConditionStatus.Part> byAxiom = ConditionStatus.read(read(axiom)).orElseThrow().parts();
        byAxiom.forEach((part, status) -> assertNotEquals(ConditionStatus.Part.ISABELLE, status, part + ": " + report));
        assertTrue(report.contains(": axiom "), report);

        assertEquals(ConditionStatus.Part.FAILED, ConditionStatus.read(read(ml)).orElseThrow().parts().get(mlPart));
        assertTrue(report.contains("the proof runs ML (tactic)"), report);
        assertFalse(verdict.verified());
        System.out.println(report);
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
