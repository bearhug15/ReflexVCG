package su.nsk.iae.reflex.incremental;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How a proof's names follow its condition, and which definitions a proof can see into. */
class ProofRenamingTest {

    @Test
    void aDefinitionThatOnlyMovedIsFoundByItsHash() {
        Map<String, String> before = Map.of("req_1", "a", "req_2", "b", "inv", "x");
        Map<String, String> now = Map.of("req_1", "a", "req_2", "n", "req_3", "b", "inv", "y");
        assertEquals(Map.of("req_2", "req_3"), ProofRenaming.definitions(before, now),
                "req_2 is now req_3; inv changed in place and moved nowhere");
    }

    @Test
    void aGuardInsertedInFrontRenumbersTheLabelsAfterIt() {
        List<String> before = List.of(
                "st1:\"st1=(setVarVal st0 ''inp_1'' [] (ValBool inp_1))\"",
                "st1_condition_0:\"(theBool (getVarVal st1 ''inp_1'' []))\"",
                "st2:\"st2=setPstate st1 ''P'' ''b''\"");
        List<String> now = List.of(
                "st1:\"st1=(setVarVal st0 ''inp_1'' [] (ValBool inp_1))\"",
                "st1_condition_0:\"(theBool (getVarVal st1 ''#x'' []))\"",
                "st1_condition_1:\"(theBool (getVarVal st1 ''inp_1'' []))\"",
                "st2:\"st2=setPstate st1 ''P'' ''b''\"");
        Map<String, String> renaming = ProofRenaming.of(Map.of(), before, now);
        assertEquals("st1_condition_1", renaming.get("st1_condition_0"));
        assertEquals("  using st1_condition_1 st2 by simp",
                ProofRenaming.apply("  using st1_condition_0 st2 by simp", renaming));
    }

    @Test
    void aStatementInsertedInFrontShiftsTheStatesAfterIt() {
        List<String> before = List.of(
                "st1:\"st1=(setVarVal st0 ''a'' [] (ValBool True))\"",
                "st2:\"st2=toEnv st1\"");
        List<String> now = List.of(
                "st1:\"st1=(setVarVal st0 ''b'' [] (ValBool False))\"",
                "st2:\"st2=(setVarVal st1 ''a'' [] (ValBool True))\"",
                "st3:\"st3=toEnv st2\"");
        Map<String, String> renaming = ProofRenaming.of(Map.of(), before, now);
        // The renaming is applied all at once: st1 to st2 and st2 to st3, not st1 to st3.
        assertEquals("have \"getVarVal st3 = getVarVal st2\"",
                ProofRenaming.apply("have \"getVarVal st2 = getVarVal st1\"", renaming));
    }

    @Test
    void anInputAddedAtTheHeadShiftsLabelsAndStates() {
        List<String> before = List.of(
                "base_constants:\"constants st0\"",
                "st1:\"st1=(setVarVal st0 ''inp_1'' [] (ValBool inp_1))\"",
                "st1_state:\"getPstate st1 ''Dryer''=''Wait''\"",
                "st1_condition_0:\"(theBool (getVarVal st1 ''inp_1'' []))\"",
                "st2:\"st2=toEnv st1\"");
        List<String> now = List.of(
                "base_constants:\"constants st0\"",
                "st1:\"st1=(setVarVal st0 ''inp_2'' [] (ValBool inp_2))\"",
                "st2:\"st2=(setVarVal st1 ''inp_1'' [] (ValBool inp_1))\"",
                "st2_state:\"getPstate st2 ''Dryer''=''Wait''\"",
                "st2_condition_0:\"(theBool (getVarVal st2 ''inp_1'' []))\"",
                "st3:\"st3=toEnv st2\"");
        Map<String, String> renaming = ProofRenaming.of(Map.of(), before, now);
        assertEquals("using base_constants st2 st2_state st2_condition_0 st3",
                ProofRenaming.apply("using base_constants st1 st1_state st1_condition_0 st2", renaming));
        assertEquals(List.of("st1"), ProofRenaming.inserted(Map.of(), before, now), "only the new input is new");
        assertFalse(renaming.containsKey("st0"), "st0 pairs with itself and with st1: it is left alone");
    }

    @Test
    void aMovedDefinitionRenamesTheFactsNamedAfterIt() {
        Map<String, String> renaming = ProofRenaming.of(Map.of("req_2", "req_3"), List.of(), List.of());
        assertEquals("using base_req_3 part_req_1 by (simp add: req_3_def req_2x)",
                ProofRenaming.apply("using base_req_2 part_req_1 by (simp add: req_2_def req_2x)", renaming));
    }

    @Test
    void aProofSeesTheDefinitionsItNames() {
        Set<String> definitions = Set.of("req_0", "req_1", "inv", "constants");
        Map<String, Set<String>> collections = Map.of("inv_defs", Set.of("inv", "req_0", "req_1"));
        assertEquals(Set.of("req_0"), ProofDependencies.of("by (simp add: req_0_def setVarVal_def)", definitions, collections));
        assertEquals(Set.of("inv", "req_0", "req_1"),
                ProofDependencies.of("unfolding Requirements.inv_defs by auto", definitions, collections));
        assertEquals(Set.of(), ProofDependencies.of("using assms by blast (* req_1_def *)", definitions, collections),
                "a comment unfolds nothing");
        assertEquals(ProofDependencies.ALL, ProofDependencies.of("by eval", definitions, collections),
                "evaluation unfolds without naming");
        assertEquals(Set.of(), ProofDependencies.of("by (simp add: setVarVal_def substate_refl)", definitions, collections),
                "the fixed theories are every proof's, through the fixed entry");
    }

    @Test
    void aProofFitsWhileWhatItNamesIsUnchanged() {
        Map<String, String> before = Map.of("req_0", "a", "req_1", "b", "fixed", "f");
        Map<String, String> now = Map.of("req_0", "a", "req_1", "c", "fixed", "f");
        assertTrue(ProofDependencies.unchanged(Set.of("req_0"), before, now, Set.of("fixed", "ltime")),
                "req_1 changed, and the proof does not look inside it; ltime is reached by neither");
        assertFalse(ProofDependencies.unchanged(Set.of("req_1"), before, now, Set.of("fixed")));
        assertFalse(ProofDependencies.unchanged(ProofDependencies.ALL, before, now, Set.of()));
    }
}
