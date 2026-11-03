package su.nsk.iae.reflex.analysis;

import org.antlr.v4.runtime.BufferedTokenStream;
import org.junit.jupiter.api.Test;
import su.nsk.iae.reflex.analysis.Attributes.Change;
import su.nsk.iae.reflex.antlr.NewReflexParser;
import su.nsk.iae.reflex.frontend.AnnotationBinder;
import su.nsk.iae.reflex.frontend.AstBuilder;
import su.nsk.iae.reflex.ir.IrProgram;
import su.nsk.iae.reflex.ir.IrState;
import su.nsk.iae.reflex.ir.TimeRef;
import su.nsk.iae.reflex.preprocess.Preprocessor;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every rule {@link StaticAnalysis} implements, exercised directly against its public
 * entry points ({@code allowsState}, {@code allowsTimeout}, {@code allowsActivities})
 * with hand-built {@link PathState}s, rather than through a full path walk.
 *
 * <p>{@link StaticAnalysisRulesTest} checks the same rules end to end, through the CFG and
 * path enumerator; this file isolates each rule instead, so a change to how paths are
 * built cannot mask a change to what a rule decides. Each rule gets at least two
 * directions:
 * <ul>
 *   <li><b>discards</b> - a path the rule is meant to reject really is rejected;</li>
 *   <li><b>keeps</b> - a path that resembles one the rule rejects, but differs in the one
 *       detail the rule actually turns on, survives.</li>
 * </ul>
 *
 * <p>Facts that come from the program (reachability, group membership, first states) are
 * taken from small real programs parsed and preprocessed as usual; the path itself -
 * what was asserted or changed, and in what order - is built directly through
 * {@link PathState}, {@link Event} and {@link Attributes}, since that is what lets each
 * rule be pinned down without the other rules or the graph shape also having a say.
 *
 * <p>Coverage against IvReadings2026's own section numbers: 4.1 (excess states, 2 rules) -
 * {@code rule1_*}/{@code rule2_*}; 4.2 (timer reset) - {@code timeout_*}; 4.3 (status vs.
 * status, 6 pairs) and 4.4 (status vs. change) - both routed through the same
 * {@code contradicts}/{@code impliedStatus} machinery, exercised by {@code activities_*}
 * (all six pairs) and by the reconciliation case in {@code rule6_*}; 4.5 (state vs.
 * change, 3 rules) - {@code rule3_*}/{@code rule4_*}/{@code rule5_*}; 4.6 (state vs.
 * status) - {@code rule6_*}, including the fix this file's own note documents: the
 * printed rule lacks the "no intervening change reconciles it" qualifier that 4.3/4.4/4.5
 * all carry, and the implementation reads it as having one by analogy - see
 * {@code rule6_keepsAStateAfterAnInterveningChangeReconciles}; 4.7 (grouping, 4 rules) -
 * {@code group_*}.
 */
class StaticAnalysisRuleDirectionsTest {

    private static IrProgram parse(String source) {
        BufferedTokenStream tokens = AnnotationBinder.tokenize(source);
        NewReflexParser parser = new NewReflexParser(tokens);
        NewReflexParser.ProgramContext ctx = parser.program();
        assertEquals(0, parser.getNumberOfSyntaxErrors(), "source should parse");
        IrProgram program = new AstBuilder().build(ctx);
        Preprocessor.run(program);
        return program;
    }

    // ================================================================== rule 1: error

    private static final String NEVER_CHANGES = "program P {\n"
            + "  clock 100;\n"
            + "  bool a;\n"
            + "  node N { clock 100; }\n"
            + "  process Proc :: node N { state s { a = true; } }\n"
            + "}";

    /** 4.1: a process nothing ever errors cannot be observed in the error state. */
    @Test
    void rule1_discardsErrorWhenTheProcessCanNeverError() {
        StaticAnalysis analysis = new StaticAnalysis(parse(NEVER_CHANGES));
        assertFalse(analysis.allowsState(PathState.INITIAL, "Proc", "error"));
    }

    /**
     * Same shape of program, but the process errors itself - reachE becomes true and the
     * error state must survive.
     */
    @Test
    void rule1_keepsErrorWhenTheProcessCanError() {
        IrProgram program = parse("program P {\n"
                + "  clock 100;\n"
                + "  bool a;\n"
                + "  node N { clock 100; }\n"
                + "  process Proc :: node N { state s { error; } }\n"
                + "}");
        StaticAnalysis analysis = new StaticAnalysis(program);
        assertTrue(analysis.allowsState(PathState.INITIAL, "Proc", "error"));
    }

    // ================================================================== rule 2: stop

    /** 4.1: a process nothing ever stops, and that does not begin stopped, cannot be in stop. */
    @Test
    void rule2_discardsStopWhenUnreachableAndNotStartedThere() {
        StaticAnalysis analysis = new StaticAnalysis(parse(NEVER_CHANGES));
        assertFalse(analysis.allowsState(PathState.INITIAL, "Proc", "stop"));
    }

    /** Lookalike 1: the process stops itself, so stop is reachable even though it starts active. */
    @Test
    void rule2_keepsStopWhenReachableByAChange() {
        IrProgram program = parse("program P {\n"
                + "  clock 100;\n"
                + "  bool a;\n"
                + "  node N { clock 100; }\n"
                + "  process Proc :: node N { state s { stop; } }\n"
                + "}");
        StaticAnalysis analysis = new StaticAnalysis(program);
        assertTrue(analysis.allowsState(PathState.INITIAL, "Proc", "stop"));
    }

    /**
     * Lookalike 2: nothing ever stops the process, and nothing errors it either, yet stop
     * still has to survive, because a process declared after the first one begins stopped.
     * A rule reading only reachS (ignoring startS) would wrongly discard this.
     */
    @Test
    void rule2_keepsStopWhenTheProcessStartsStopped() {
        IrProgram program = parse("program P {\n"
                + "  clock 100;\n"
                + "  bool a;\n"
                + "  node N { clock 100; }\n"
                + "  process First :: node N { state x { a = true; } }\n"
                + "  process Second :: node N { state one { a = true; } state two { a = false; } }\n"
                + "}");
        StaticAnalysis analysis = new StaticAnalysis(program);
        assertTrue(analysis.allowsState(PathState.INITIAL, "Second", "stop"));
    }

    // ============================================================ rules 3-5: changed this cycle

    // "three" and "four" exist only so stop and error are reachable (rule 1/2 stay out of
    // the way); nothing ever transitions into them.
    private static final String CHANGE_TARGET = "program P {\n"
            + "  clock 100;\n"
            + "  bool a;\n"
            + "  node N { clock 100; }\n"
            + "  process Proc :: node N {\n"
            + "    state one { a = true; }\n"
            + "    state two { a = false; }\n"
            + "    state three { stop; }\n"
            + "    state four { error; }\n"
            + "  }\n"
            + "}";

    /** 4.3: started this cycle, so it has to be observed in its first state. */
    @Test
    void rule3_discardsANonFirstStateAfterBeingStartedThisCycle() {
        StaticAnalysis analysis = new StaticAnalysis(parse(CHANGE_TARGET));
        PathState afterStart = PathState.INITIAL.andThen(
                Attributes.change("Proc", Change.START, false, false, Set.of()));
        assertFalse(analysis.allowsState(afterStart, "Proc", "two"));
        assertTrue(analysis.allowsState(afterStart, "Proc", "one"), "the first state itself must survive");
    }

    /** Lookalike: the very same non-first state is fine when nothing started the process this cycle. */
    @Test
    void rule3_keepsANonFirstStateWithoutAStart() {
        StaticAnalysis analysis = new StaticAnalysis(parse(CHANGE_TARGET));
        assertTrue(analysis.allowsState(PathState.INITIAL, "Proc", "two"));
    }

    /** 4.3/4.4: stopped this cycle, so it has to be observed in the stop pseudo-state. */
    @Test
    void rule4_discardsANonStopStateAfterBeingStoppedThisCycle() {
        StaticAnalysis analysis = new StaticAnalysis(parse(CHANGE_TARGET));
        PathState afterStop = PathState.INITIAL.andThen(
                Attributes.change("Proc", Change.STOP, false, false, Set.of()));
        assertFalse(analysis.allowsState(afterStop, "Proc", "one"));
        assertTrue(analysis.allowsState(afterStop, "Proc", "stop"));
    }

    /** Lookalike: the same state is fine when nothing stopped the process this cycle. */
    @Test
    void rule4_keepsAnOrdinaryStateWithoutAStop() {
        StaticAnalysis analysis = new StaticAnalysis(parse(CHANGE_TARGET));
        assertTrue(analysis.allowsState(PathState.INITIAL, "Proc", "one"));
    }

    /** 4.3/4.4: errored this cycle, so it has to be observed in the error pseudo-state. */
    @Test
    void rule5_discardsANonErrorStateAfterErroringThisCycle() {
        StaticAnalysis analysis = new StaticAnalysis(parse(CHANGE_TARGET));
        PathState afterError = PathState.INITIAL.andThen(
                Attributes.change("Proc", Change.ERROR, false, false, Set.of()));
        assertFalse(analysis.allowsState(afterError, "Proc", "one"));
        assertTrue(analysis.allowsState(afterError, "Proc", "error"));
    }

    /** Lookalike: the same state is fine when nothing errored the process this cycle. */
    @Test
    void rule5_keepsAnOrdinaryStateWithoutAnError() {
        StaticAnalysis analysis = new StaticAnalysis(parse(CHANGE_TARGET));
        assertTrue(analysis.allowsState(PathState.INITIAL, "Proc", "one"));
    }

    // ================================================================== rule 6: contradiction

    private static final String WORKER = "program P {\n"
            + "  clock 100;\n"
            + "  bool a;\n"
            + "  node N { clock 100; }\n"
            + "  process Worker :: node N { state one { a = true; } state two { a = false; } }\n"
            + "}";

    /** 4.6: a state that contradicts a status the path already assumed is impossible. */
    @Test
    void rule6_discardsAStateContradictingAnAssumedStatus() {
        StaticAnalysis analysis = new StaticAnalysis(parse(WORKER));
        PathState assumedStopped = PathState.INITIAL.asserting(
                new Event.StatusAsserted("Worker", Term.Activity.STOP));
        assertFalse(analysis.allowsState(assumedStopped, "Worker", "one"));
        assertFalse(analysis.allowsState(assumedStopped, "Worker", "two"));
    }

    /**
     * Lookalike: an earlier assumption is not automatically a constraint on the exact
     * state - "active" is compatible with either ordinary state, not just one of them.
     */
    @Test
    void rule6_keepsAnyOrdinaryStateConsistentWithAnAssumedActiveStatus() {
        StaticAnalysis analysis = new StaticAnalysis(parse(WORKER));
        PathState assumedActive = PathState.INITIAL.asserting(
                new Event.StatusAsserted("Worker", Term.Activity.ACTIVE));
        assertTrue(analysis.allowsState(assumedActive, "Worker", "one"));
        assertTrue(analysis.allowsState(assumedActive, "Worker", "two"));
    }

    /**
     * Lookalike: a status asserted, then a change to that process before the state is
     * checked, reconciles what would otherwise look like a contradiction - the rule turns
     * on the <em>implied</em> status, not the first thing said about the process.
     */
    @Test
    void rule6_keepsAStateAfterAnInterveningChangeReconciles() {
        StaticAnalysis analysis = new StaticAnalysis(parse(WORKER));
        PathState reconciled = PathState.INITIAL
                .asserting(new Event.StatusAsserted("Worker", Term.Activity.STOP))
                .asserting(new Event.Changed("Worker", Change.START));
        assertTrue(analysis.allowsState(reconciled, "Worker", "one"));
    }

    // ================================================================== 4.2: timeout

    private static final String TIMEOUTS = "program P {\n"
            + "  clock 100;\n"
            + "  bool a;\n"
            + "  int32 delayVar;\n"
            + "  const int32 delayConst = 5;\n"
            + "  node N { clock 100; }\n"
            + "  process Proc :: node N {\n"
            + "    state s { reset timer; timeout delayConst { a = true; } }\n"
            + "    state t { reset timer; timeout delayVar { a = false; } }\n"
            + "  }\n"
            + "}";

    private static TimeRef durationOf(IrProgram program, String state) {
        IrState irState = program.findProcess("Proc").findState(state);
        return irState.getTimeout().getDuration();
    }

    /** A fixed (constant) duration cannot have elapsed on a path that reset the timer. */
    @Test
    void timeout_discardsExceededAfterResetWithAFixedDuration() {
        IrProgram program = parse(TIMEOUTS);
        StaticAnalysis analysis = new StaticAnalysis(program);
        PathState reset = PathState.INITIAL.asserting(new Event.TimerReset("Proc"));
        assertFalse(analysis.allowsTimeout(reset, "Proc", true, durationOf(program, "s")));
    }

    /** Lookalike 1: no reset on the path, so the same fixed-duration timeout may still fire. */
    @Test
    void timeout_keepsExceededWithoutAReset() {
        IrProgram program = parse(TIMEOUTS);
        StaticAnalysis analysis = new StaticAnalysis(program);
        assertTrue(analysis.allowsTimeout(PathState.INITIAL, "Proc", true, durationOf(program, "s")));
    }

    /**
     * Lookalike 2: the timer was reset, but the duration is held in a plain variable, which
     * could be zero - the exceeded branch stays possible even though it looks just like the
     * discarded case.
     */
    @Test
    void timeout_keepsExceededAfterResetWithAVariableDuration() {
        IrProgram program = parse(TIMEOUTS);
        StaticAnalysis analysis = new StaticAnalysis(program);
        PathState reset = PathState.INITIAL.asserting(new Event.TimerReset("Proc"));
        assertTrue(analysis.allowsTimeout(reset, "Proc", true, durationOf(program, "t")));
    }

    /** Lookalike 3: the branch that did not fire is never constrained, reset or not. */
    @Test
    void timeout_keepsTheNotExceededBranchEvenAfterAReset() {
        IrProgram program = parse(TIMEOUTS);
        StaticAnalysis analysis = new StaticAnalysis(program);
        PathState reset = PathState.INITIAL.asserting(new Event.TimerReset("Proc"));
        assertTrue(analysis.allowsTimeout(reset, "Proc", false, durationOf(program, "s")));
    }

    // ============================================================ allowsActivities (guard time)

    /**
     * A guard asserting a status that contradicts what the path already knows is
     * impossible before either of its branches is even entered.
     */
    @Test
    void activities_discardsAGuardContradictingAKnownStatus() {
        StaticAnalysis analysis = new StaticAnalysis(parse(WORKER));
        PathState assumedActive = PathState.INITIAL.asserting(
                new Event.StatusAsserted("Worker", Term.Activity.ACTIVE));
        List<Term> assertsStop = List.of(new Term.ProcessActivity("Worker", Term.Activity.STOP));
        assertFalse(analysis.allowsActivities(assumedActive, assertsStop));
    }

    /**
     * Lookalike: "active" and "nonstop" both exclude the same things about stop, but do not
     * exclude each other - a guard restating a compatible fact must not be pruned.
     */
    @Test
    void activities_keepsAGuardCompatibleWithAKnownStatus() {
        StaticAnalysis analysis = new StaticAnalysis(parse(WORKER));
        PathState assumedActive = PathState.INITIAL.asserting(
                new Event.StatusAsserted("Worker", Term.Activity.ACTIVE));
        List<Term> assertsNonstop = List.of(new Term.ProcessActivity("Worker", Term.Activity.NONSTOP));
        assertTrue(analysis.allowsActivities(assumedActive, assertsNonstop));
    }

    /**
     * The pair tables need a process that can be in every status: one that cannot be stopped
     * or failed is never inactive, whatever the earlier check (section 4.1 seeds the set).
     */
    private static final String WORKER_ANY_STATUS = String.join("\n",
            "program P {",
            "  clock 100;",
            "  bool a;",
            "  node N { clock 100; }",
            "  process Worker :: node N { state one { a = true; } state two { stop; } state three { error; } }",
            "}");

    private static void assertContradicts(StaticAnalysis analysis, Term.Activity known, Term.Activity asserted) {
        PathState path = PathState.INITIAL.asserting(new Event.StatusAsserted("Worker", known));
        List<Term> terms = List.of(new Term.ProcessActivity("Worker", asserted));
        assertFalse(analysis.allowsActivities(path, terms),
                known + " should exclude " + asserted);
    }

    private static void assertCompatible(StaticAnalysis analysis, Term.Activity known, Term.Activity asserted) {
        PathState path = PathState.INITIAL.asserting(new Event.StatusAsserted("Worker", known));
        List<Term> terms = List.of(new Term.ProcessActivity("Worker", asserted));
        assertTrue(analysis.allowsActivities(path, terms),
                known + " should not exclude " + asserted);
    }

    /**
     * 4.3 lists six status-pair rules, symmetric in code as a single {@code contradicts}
     * check reused by 4.3, 4.4 and 4.6 alike. {@code activities_discards/keepsA...} above
     * exercise only one of the six pairs (active/stop); this drives every pair the six
     * rules name, in the direction each rule discards.
     */
    @Test
    void activities_discardsEveryContradictingPairFromSection43() {
        StaticAnalysis analysis = new StaticAnalysis(parse(WORKER_ANY_STATUS));
        // 4.3.1: active excludes inactive, stop and error.
        assertContradicts(analysis, Term.Activity.ACTIVE, Term.Activity.INACTIVE);
        assertContradicts(analysis, Term.Activity.ACTIVE, Term.Activity.STOP);
        assertContradicts(analysis, Term.Activity.ACTIVE, Term.Activity.ERROR);
        // 4.3.2: inactive excludes active.
        assertContradicts(analysis, Term.Activity.INACTIVE, Term.Activity.ACTIVE);
        // 4.3.3: stop excludes active, nonstop and error.
        assertContradicts(analysis, Term.Activity.STOP, Term.Activity.ACTIVE);
        assertContradicts(analysis, Term.Activity.STOP, Term.Activity.NONSTOP);
        assertContradicts(analysis, Term.Activity.STOP, Term.Activity.ERROR);
        // 4.3.4: error excludes active, nonerror and stop.
        assertContradicts(analysis, Term.Activity.ERROR, Term.Activity.ACTIVE);
        assertContradicts(analysis, Term.Activity.ERROR, Term.Activity.NONERROR);
        assertContradicts(analysis, Term.Activity.ERROR, Term.Activity.STOP);
        // 4.3.5: nonstop excludes stop.
        assertContradicts(analysis, Term.Activity.NONSTOP, Term.Activity.STOP);
        // 4.3.6: nonerror excludes error.
        assertContradicts(analysis, Term.Activity.NONERROR, Term.Activity.ERROR);
    }

    /**
     * Lookalikes for the same matrix: pairs that share a status with one of the excluded
     * combinations above but do not themselves exclude each other, so a rule reading the
     * table too broadly (e.g. treating "mentions stop" as enough) would wrongly discard
     * these.
     */
    @Test
    void activities_keepsEveryPairSection43DoesNotExclude() {
        StaticAnalysis analysis = new StaticAnalysis(parse(WORKER_ANY_STATUS));
        assertCompatible(analysis, Term.Activity.ACTIVE, Term.Activity.NONSTOP);
        assertCompatible(analysis, Term.Activity.ACTIVE, Term.Activity.NONERROR);
        assertCompatible(analysis, Term.Activity.INACTIVE, Term.Activity.STOP);
        assertCompatible(analysis, Term.Activity.INACTIVE, Term.Activity.ERROR);
        assertCompatible(analysis, Term.Activity.INACTIVE, Term.Activity.NONSTOP);
        assertCompatible(analysis, Term.Activity.INACTIVE, Term.Activity.NONERROR);
        assertCompatible(analysis, Term.Activity.STOP, Term.Activity.NONERROR);
        assertCompatible(analysis, Term.Activity.ERROR, Term.Activity.NONSTOP);
        assertCompatible(analysis, Term.Activity.NONSTOP, Term.Activity.NONERROR);
    }

    // ==================================================================== group rules

    private static final String GROUPED = "program P {\n"
            + "  clock 100;\n"
            + "  bool a;\n"
            + "  node N { clock 100; }\n"
            + "  process First :: node N { state x { a = true; } }\n"
            + "  process Second :: node N { state one { set state two; } state two { a = false; } }\n"
            + "  process Third :: node N { state p { a = true; } state q { a = false; } }\n"
            + "}";

    private static StaticAnalysis groupedAnalysis() {
        IrProgram program = parse(GROUPED);
        StaticAnalysis analysis = new StaticAnalysis(program);
        // Precondition the rest of this section relies on: Second and Third fall in the
        // same group (neither is ever started, stopped or errored by anyone), and First -
        // which runs from the start - does not share it.
        int second = analysis.getFacts().of("Second").group();
        int third = analysis.getFacts().of("Third").group();
        int first = analysis.getFacts().of("First").group();
        assertEquals(second, third, "Second and Third should be grouped together");
        assertNotEquals(first, second, "First should not share their group");
        return analysis;
    }

    /** 4.7.2: processes in one group stop together: one in stop, the other not, is impossible. */
    @Test
    void group_discardsAMismatchedStopAcrossTheGroup() {
        StaticAnalysis analysis = groupedAnalysis();
        PathState thirdStopped = PathState.INITIAL.asserting(new Event.StateAsserted("Third", "stop"));
        assertFalse(analysis.allowsState(thirdStopped, "Second", "two"));
    }

    /** 4.7.1: the same rule for error - the other of the two group rules this file had missed. */
    @Test
    void group_discardsAMismatchedErrorAcrossTheGroup() {
        StaticAnalysis analysis = groupedAnalysis();
        PathState thirdErrored = PathState.INITIAL.asserting(new Event.StateAsserted("Third", "error"));
        assertFalse(analysis.allowsState(thirdErrored, "Second", "two"));
    }

    /** Lookalike: both members in ordinary (non-stop, non-error) states is perfectly consistent. */
    @Test
    void group_keepsBothMembersInOrdinaryStates() {
        StaticAnalysis analysis = groupedAnalysis();
        PathState thirdOrdinary = PathState.INITIAL.asserting(new Event.StateAsserted("Third", "p"));
        assertTrue(analysis.allowsState(thirdOrdinary, "Second", "two"));
    }

    /**
     * A group member observed in a first state it could only have just been started into
     * forces every other member to be in its own first state too.
     */
    @Test
    void group_discardsAMismatchedFirstStateAcrossTheGroup() {
        StaticAnalysis analysis = groupedAnalysis();
        // "one" always moves on (set state two;), so being seen there means Second was just
        // started - and if it was, Third must have been started along with it.
        PathState thirdNotFirst = PathState.INITIAL.asserting(new Event.StateAsserted("Third", "q"));
        assertFalse(analysis.allowsState(thirdNotFirst, "Second", "one"));
    }

    /** Lookalike 1: the same "just started" state is fine once the other member matches it. */
    @Test
    void group_keepsAMatchingFirstStateAcrossTheGroup() {
        StaticAnalysis analysis = groupedAnalysis();
        PathState thirdAtItsFirstState = PathState.INITIAL.asserting(new Event.StateAsserted("Third", "p"));
        assertTrue(analysis.allowsState(thirdAtItsFirstState, "Second", "one"));
    }

    /**
     * Lookalike 2: differing state names alone prove nothing - "two" is not a state Second
     * could only have just been started into (unlike "one", nothing here says it must have
     * just arrived), so a mismatched-looking pair of states is still fine.
     */
    @Test
    void group_keepsMismatchedStatesWhenNeitherLooksJustStarted() {
        StaticAnalysis analysis = groupedAnalysis();
        PathState thirdNotFirst = PathState.INITIAL.asserting(new Event.StateAsserted("Third", "q"));
        assertTrue(analysis.allowsState(thirdNotFirst, "Second", "two"));
    }
}
