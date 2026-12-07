package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The status line, the skeleton a printed file is compared by, and the refusal of ML. */
class ConditionStatusTest {

    private static final String FILE = """
            theory P_VC1
            \timports PTheory LoopInvariants Requirements
            begin
            (* GENERATED key=VC|x keyhash=0123456789abcdef fp=9f3c000000000000aaaa *)
            (* DEFS fixed=1 *)
            context
            fixes st0 st_final
            assumes base_req_0:"req_0 st0"
            begin

            (* PART req_0 sfp=00aa *)
            lemma part_req_0: "req_0 st_final"
            (* PROOF-BEGIN req_0 *)
              sorry
            (* PROOF-END req_0 *)

            (* PART req_1 sfp=00bb *)
            lemma part_req_1: "req_1 st_final"
            (* PROOF-BEGIN req_1 *)
              sorry
            (* PROOF-END req_1 *)

            end
            end
            """;

    private static ConditionStatus status(ConditionStatus.Part req0, ConditionStatus.Part req1) {
        Map<String, ConditionStatus.Part> parts = new LinkedHashMap<>();
        parts.put("req_0", req0);
        parts.put("req_1", req1);
        return new ConditionStatus("9f3c000000000000", "abcdef0123456789", parts);
    }

    @Test
    void theLineIsWrittenAfterBeginAndReadBack() {
        ConditionStatus status = status(ConditionStatus.Part.SOLVER, ConditionStatus.Part.UNCHECKED);
        String text = ConditionStatus.with(FILE, status);
        assertTrue(text.contains("begin\n(* STATUS open fp=9f3c000000000000 file=abcdef0123456789 smt=2 "
                + "req_0=solver req_1=unchecked *)\n(* GENERATED"), text);
        assertEquals(status, ConditionStatus.read(text).orElseThrow());
        // Written again, it replaces itself.
        ConditionStatus proved = status(ConditionStatus.Part.SOLVER, ConditionStatus.Part.ISABELLE);
        String again = ConditionStatus.with(text, proved);
        assertEquals(1, again.split("STATUS", -1).length - 1, again);
        assertTrue(again.contains("(* STATUS proved "), again);
        assertEquals(FILE, ConditionStatus.without(again));
        // The file still reads as the same condition.
        assertEquals(2, VcFile.parse(null, again).parts().size());
    }

    @Test
    void aGeneratedFileTakesTheLineItReplaces() {
        String old = ConditionStatus.with(FILE, status(ConditionStatus.Part.OPEN, ConditionStatus.Part.OPEN));
        assertEquals(old, ConditionStatus.carried(old, FILE));
        assertEquals(FILE, ConditionStatus.carried(null, FILE));
    }

    @Test
    void theFileHashIgnoresTheStatusAndTheSolversNoteButNotAProof() {
        String env = "env";
        String hash = ConditionStatus.fileHash(FILE, env);
        String noted = FILE.replace("begin\n(* GENERATED", "begin\n(* Proved by cvc5\n   in 10 ms. *)\n(* GENERATED");
        assertEquals(hash, ConditionStatus.fileHash(noted, env));
        assertEquals(hash, ConditionStatus.fileHash(ConditionStatus.with(noted,
                status(ConditionStatus.Part.OPEN, ConditionStatus.Part.OPEN)), env));
        assertNotEquals(hash, ConditionStatus.fileHash(FILE, "other theories"));
        String proved = ProofReplay.replaceBlock(FILE, "req_0", "  by simp");
        assertNotEquals(hash, ConditionStatus.fileHash(proved, env));
        // Something other than a comment before the header is part of the file.
        String ml = FILE.replace("begin\n(* GENERATED", "begin\nML \\<open>\\<close>\n(* GENERATED");
        assertNotEquals(hash, ConditionStatus.fileHash(ml, env));
    }

    @Test
    void theSkeletonForgetsTheProofsAndNothingElse() {
        String skeleton = VcFile.skeleton(FILE);
        String proved = ConditionStatus.with(ProofReplay.replaceBlock(FILE, "req_1", "  by (simp add: req_1_def)"),
                status(ConditionStatus.Part.OPEN, ConditionStatus.Part.UNCHECKED));
        assertEquals(skeleton, VcFile.skeleton(proved));
        assertNotEquals(skeleton, VcFile.skeleton(FILE.replace("\"req_1 st_final\"", "\"True\"")));
        assertNotEquals(skeleton, VcFile.skeleton(FILE.replace("assumes base_req_0:\"req_0 st0\"",
                "assumes base_req_0:\"False\"")));
        assertNotEquals(skeleton, VcFile.skeleton(FILE.replace("begin\n(* GENERATED",
                "begin\naxiomatization where ax: False\n(* GENERATED")));
    }

    @Test
    void aProofRunningMlIsFound() {
        assertTrue(ProofBlockCheck.runsMl("  by simp").isEmpty());
        assertTrue(ProofBlockCheck.runsMl("  (* ML would be refused *) using assms by (auto simp: setup_def)").isEmpty());
        assertEquals("local_setup", ProofBlockCheck.runsMl("  by simp\nlocal_setup \\<open>I\\<close>").orElseThrow());
        assertEquals("ML", ProofBlockCheck.runsMl("  by simp\nML \\<open>val x = 1\\<close>").orElseThrow());
        assertEquals("ML_prf", ProofBlockCheck.runsMl("  ML_prf \\<open>()\\<close> by simp").orElseThrow());
        assertEquals("tactic", ProofBlockCheck.runsMl("  apply (tactic \\<open>all_tac\\<close>) by simp").orElseThrow());
        assertEquals("ML", ProofBlockCheck.runsMl("  text \\<open>\\<^ML>\\<open>x\\<close>\\<close> by simp").orElseThrow());
        assertEquals("ML_structure", ProofBlockCheck.runsMl("  text \\<open>@{ML_structure \\<open>S\\<close>}\\<close>")
                .orElseThrow());
        assertFalse(ProofBlockCheck.runsMl(null).isPresent());
    }
}
