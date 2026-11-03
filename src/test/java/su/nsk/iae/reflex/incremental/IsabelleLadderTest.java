package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The replay ladder and the gate, against Isabelle: a proof that lists its facts survives an
 * input added at the head of the cycle, which shifts every state, and a wrong proof is
 * neither replayed nor counted. Minutes, so only with {@code -Disabelle.tests=true} and
 * {@code ISABELLE_HOME} set.
 */
@EnabledIfSystemProperty(named = "isabelle.tests", matches = "true")
class IsabelleLadderTest {

    private static final Path DRYER = Path.of("src/test/resources/programs-case/handDryer.rcs");

    @Test
    void aShiftedProofIsReplayedAndAWrongOneIsNot(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("out");
        Files.createDirectories(out);
        ReflexVcg.load(DRYER).generate(out);
        Path file = out.resolve("HandDryer_VC1.thy");
        String text = Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
        text = ProofReplay.replaceBlock(text, "constants",
                "  using base_constants st_final st5 st4 st3 st2 st1 by (simp add: constants_def setVarVal_def)");
        text = ProofReplay.replaceBlock(text, "req_Dryer_Wait_0", "  by (simp add: nonsense_fact)");
        Files.writeString(file, text, StandardCharsets.UTF_8);

        String program = Files.readString(DRYER, StandardCharsets.UTF_8).replace("\r\n", "\n");
        String hands = "\tbool hands as (read = inp, bit = 1);\n";
        Path edited = dir.resolve("handDryer.rcs");
        Files.writeString(edited, program.replace(hands, hands + "\tbool button as (read = inp, bit = 2);\n"),
                StandardCharsets.UTF_8);
        ReflexVcg generator = ReflexVcg.load(edited);
        generator.setReplaySeconds(120);
        generator.setCheckSeconds(120);
        generator.generate(out);

        String after = Files.readString(file, StandardCharsets.UTF_8);
        VcFile vc = VcFile.read(file);
        assertTrue(vc.part("constants").proof().contains("replayed: renamed"), after);
        assertTrue(vc.part("constants").proof().contains("st6"), "the states moved up by one: " + after);
        assertFalse(vc.part("req_Dryer_Wait_0").hasProof(), "a wrong proof is not put back: " + after);

        String report = generator.getVerdict().report();
        assertFalse(generator.getVerdict().verified(), report);
        assertTrue(report.contains("constants=isabelle"), report);
        assertTrue(report.contains("req_Dryer_Wait_0=OPEN"), report);
    }
}
