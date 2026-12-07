package su.nsk.iae.reflex.cfg;

import su.nsk.iae.reflex.analysis.AttributePreparation;
import su.nsk.iae.reflex.ir.Annotation;
import su.nsk.iae.reflex.ir.IrDecl;
import su.nsk.iae.reflex.ir.IrCopier;
import su.nsk.iae.reflex.ir.IrExpr;
import su.nsk.iae.reflex.ir.IrProcess;
import su.nsk.iae.reflex.ir.IrProgram;
import su.nsk.iae.reflex.ir.IrState;
import su.nsk.iae.reflex.ir.IrStmt;
import su.nsk.iae.reflex.ir.IrType;
import su.nsk.iae.reflex.preprocess.TypeEnvironment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the control-flow graph of one execution cycle.
 *
 * <p>A Reflex cycle runs every process once, in declaration order, each in whichever
 * state it currently occupies, and then yields to the environment. The graph mirrors
 * that: it is a sequence of per-process fragments, where each fragment branches over the
 * states the process could be in, and every path through it is one possible cycle.
 *
 * <p>The graph is built from canonical IR, so it never has to deal with {@code wait},
 * {@code slice}, switch fall-through, or implicit conversions - preprocessing has already
 * removed them.
 */
public final class CfgBuilder {

    /** A subgraph with a single way in and a single way out. */
    private record Fragment(CfgNode entry, CfgNode exit) {
    }

    /**
     * Where a statement sits, for the ids of the nodes it produces: the path down to its
     * block, and how many statements of each kind the block has had so far.
     *
     * <p>A statement is named by what it is - an {@code if} by a hash of its condition, an
     * assignment by its target - and numbered only among its like in the same block. An edit
     * therefore renames nothing outside the statement it touches, except the later of two
     * look-alike siblings when one of them is added or removed.
     */
    private static final class Scope {
        private final String path;
        private final Map<String, Integer> seen = new HashMap<>();

        Scope(String path) {
            this.path = path;
        }

        /** The segment naming the next statement of this kind: {@code IF:3fa2b1}, then {@code IF:3fa2b1#1}. */
        String segment(String kind) {
            int before = seen.merge(kind, 1, Integer::sum) - 1;
            return before == 0 ? kind : kind + "#" + before;
        }

        String id(String segment) {
            return path + "/" + segment;
        }
    }

    private final IrProgram program;
    private final AttributePreparation attributes;
    /** Named as the loops are met, so the names are stable for a given program. */
    private final List<Cfg.LoopInvariant> loopInvariants = new ArrayList<>();
    /** How many loops each state has had so far, which numbers their invariants. */
    private final Map<String, Integer> loopsPerState = new HashMap<>();
    /** The state whose body is being built, which names the loops in it. */
    private String currentState;

    public CfgBuilder(IrProgram program) {
        this(program, null);
    }

    /**
     * @param attributes prepared attributes to attach to the nodes that change
     *                   something, so traversal can accumulate them; null to build a
     *                   graph without them
     */
    public CfgBuilder(IrProgram program, AttributePreparation attributes) {
        this.program = program;
        this.attributes = attributes;
    }

    public Cfg build() {
        CfgNode.Entry entry = new CfgNode.Entry();
        CfgNode current = entry;

        // A cycle begins by reading the hardware, so the inputs take their values before
        // any process runs. Nothing in the program decides them; the condition leaves
        // them free, and so holds whatever the environment supplies.
        for (IrDecl.PhysicalVariable input : program.inputVariables()) {
            CfgNode.InputChoice choice =
                    new CfgNode.InputChoice(input.getName(), input.getType());
            current.addSuccessor(choice);
            current = choice;
        }

        for (IrProcess process : program.getProcesses()) {
            Fragment fragment = buildProcess(process);
            current.addSuccessor(fragment.entry());
            current = fragment.exit();
        }

        CfgNode.ToEnv toEnv = new CfgNode.ToEnv();
        current.addSuccessor(toEnv);
        CfgNode.Exit exit = new CfgNode.Exit();
        toEnv.addSuccessor(exit);

        return new Cfg(entry, exit, program, loopInvariants);
    }

    /**
     * A process contributes a branch over its states: on any given cycle it is in exactly
     * one of them, so each is an alternative path.
     *
     * <p>The stop and error states are included even though the program does not declare
     * them - a stopped process still takes part in the cycle, doing nothing.
     */
    private Fragment buildProcess(IrProcess process) {
        CfgNode.Join entry = new CfgNode.Join("process " + process.getName());
        CfgNode.Join exit = new CfgNode.Join("process " + process.getName() + " end");

        String processId = "P:" + process.getName();
        for (IrState state : process.getStates()) {
            CfgNode.InState inState = new CfgNode.InState(process.getName(), state.getName());
            String stateId = processId + "/S:" + state.getName();
            inState.setOrigin(stateId, "S:" + process.getName() + "." + state.getName(),
                    lineOf(state.getSource()));
            entry.addSuccessor(inState);

            Fragment body = buildState(process, state, new Scope(stateId));
            inState.addSuccessor(body.entry());
            body.exit().addSuccessor(exit);
        }

        for (String inactive : List.of("stop", "error")) {
            CfgNode.InState inState = new CfgNode.InState(process.getName(), inactive);
            inState.setOrigin(processId + "/S:" + inactive, "S:" + process.getName() + "." + inactive, 0);
            entry.addSuccessor(inState);
            inState.addSuccessor(exit);
        }

        return new Fragment(entry, exit);
    }

    private Fragment buildState(IrProcess process, IrState state, Scope scope) {
        currentState = process.getName() + "_" + state.getName();
        CfgNode.Join entry = new CfgNode.Join("state " + state.getName());
        CfgNode current = entry;

        for (IrStmt statement : state.getStatements()) {
            Fragment fragment = buildStatement(process, statement, scope);
            current.addSuccessor(fragment.entry());
            current = fragment.exit();
        }

        if (state.getTimeout() != null) {
            current = buildTimeout(process, state, current, scope);
        }
        return new Fragment(entry, current);
    }

    /**
     * A timeout splits the path: either the time spent in the state has reached the
     * bound, and the timeout body runs, or it has not and the cycle continues.
     */
    private CfgNode buildTimeout(IrProcess process, IrState state, CfgNode current, Scope scope) {
        CfgNode.Join join = new CfgNode.Join("timeout end");
        int line = lineOf(state.getTimeout().getBody());

        CfgNode.TimeoutGuard reached =
                new CfgNode.TimeoutGuard(process.getName(), state.getTimeout().getDuration(), true);
        reached.setOrigin(scope.id("TO=T"), "TO=T", line);
        current.addSuccessor(reached);
        Fragment body = buildStatement(process, state.getTimeout().getBody(),
                new Scope(scope.id("TO=T")));
        reached.addSuccessor(body.entry());
        body.exit().addSuccessor(join);

        CfgNode.TimeoutGuard notReached =
                new CfgNode.TimeoutGuard(process.getName(), state.getTimeout().getDuration(), false);
        notReached.setOrigin(scope.id("TO=F"), "TO=F", line);
        current.addSuccessor(notReached);
        notReached.addSuccessor(join);

        return join;
    }

    // ------------------------------------------------------------------ statements

    private Fragment buildStatement(IrProcess process, IrStmt statement, Scope scope) {
        String segment = scope.segment(kindOf(statement));
        String id = scope.id(segment);
        Fragment fragment = buildStatementKind(process, statement, id, segment);
        stamp(fragment, id, lineOf(statement));
        return statement == null ? fragment : withChecks(statement, fragment, id);
    }

    /**
     * What names a statement among its siblings: its kind and what it is about, never its
     * body, so editing the body of an {@code if} leaves the {@code if} as it was.
     */
    private static String kindOf(IrStmt statement) {
        if (statement == null || statement instanceof IrStmt.Empty) {
            return "E";
        }
        if (statement instanceof IrStmt.Block) {
            return "B";
        }
        if (statement instanceof IrStmt.ExprStatement expr) {
            if (expr.getExpression() instanceof IrExpr.Assign assign) {
                return "AS:" + assign.getTarget();
            }
            return "EX:" + h6(String.valueOf(expr.getExpression()));
        }
        if (statement instanceof IrStmt.LocalVar local) {
            return "DL:" + local.getDeclaration().getName();
        }
        if (statement instanceof IrStmt.If ifStmt) {
            return "IF:" + h6(String.valueOf(ifStmt.getCondition()));
        }
        if (statement instanceof IrStmt.Switch switchStmt) {
            return "SW:" + h6(String.valueOf(switchStmt.getSelector()));
        }
        if (statement instanceof IrStmt.SetState) {
            return "ST";
        }
        if (statement instanceof IrStmt.ResetTimer) {
            return "RT";
        }
        if (statement instanceof IrStmt.ProcessControl control) {
            return "CT:" + control.getKind().name().toLowerCase() + ":"
                    + (control.targetsEnclosingProcess() ? "self" : control.getProcess());
        }
        if (statement instanceof IrStmt.For forStmt) {
            return "FOR:" + h6(String.valueOf(forStmt.getCondition()));
        }
        return statement.getClass().getSimpleName();
    }

    /** The first six hex digits of the SHA-256 of a text: an anchor short enough to read. */
    static String h6(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 3; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Gives every node of a statement's fragment that has no origin yet the statement's -
     * the effects it performs, the joins it opens. Nested statements were stamped first,
     * with their own.
     */
    private static void stamp(Fragment fragment, String id, int line) {
        Deque<CfgNode> pending = new ArrayDeque<>();
        Set<CfgNode> seen = new HashSet<>();
        pending.add(fragment.entry());
        while (!pending.isEmpty()) {
            CfgNode node = pending.pop();
            if (!seen.add(node)) {
                continue;
            }
            if (node.getId() == null) {
                node.setOrigin(id, node.getDecision(), line);
            }
            if (node != fragment.exit()) {
                pending.addAll(node.getSuccessors());
            }
        }
    }

    /** Assumes precede the statement; assertions follow it and retain its entry state. */
    private Fragment withChecks(IrStmt statement, Fragment fragment, String id) {
        CfgNode.StatementEntry entry = null;
        CfgNode first = fragment.entry();
        CfgNode last = fragment.exit();
        for (Annotation annotation : statement.getAnnotations()) {
            if (annotation.getKind() != Annotation.Kind.ASSERT) continue;
            if (entry == null) {
                entry = new CfgNode.StatementEntry();
                entry.setOrigin(id + "/@pre", null, annotation.getLine());
                entry.addSuccessor(first);
                first = entry;
            }
            CfgNode.Check check = new CfgNode.Check(annotation, entry);
            check.setOrigin(id + "/@assert:" + h6(annotation.getText()), null, annotation.getLine());
            last.addSuccessor(check);
            last = check;
        }
        List<Annotation> annotations = statement.getAnnotations();
        for (int i = annotations.size() - 1; i >= 0; i--) {
            Annotation annotation = annotations.get(i);
            if (annotation.getKind() != Annotation.Kind.ASSUME) continue;
            CfgNode.Check check = new CfgNode.Check(annotation);
            check.setOrigin(id + "/@assume:" + h6(annotation.getText()), null, annotation.getLine());
            check.addSuccessor(first);
            first = check;
        }
        return new Fragment(first, last);
    }

    private Fragment buildStatementKind(IrProcess process, IrStmt statement, String id,
                                        String segment) {
        if (statement == null || statement instanceof IrStmt.Empty) {
            CfgNode.Join node = new CfgNode.Join("empty statement");
            return new Fragment(node, node);
        }
        if (statement instanceof IrStmt.Block block) {
            CfgNode.Join entry = new CfgNode.Join("block");
            CfgNode current = entry;
            Scope inside = new Scope(id);
            for (IrStmt inner : block.getStatements()) {
                Fragment fragment = buildStatement(process, inner, inside);
                current.addSuccessor(fragment.entry());
                current = fragment.exit();
            }
            return new Fragment(entry, current);
        }
        if (statement instanceof IrStmt.ExprStatement expr) {
            return buildExpressionStatement(expr.getExpression(), id);
        }
        if (statement instanceof IrStmt.LocalVar local) {
            return buildLocalDeclaration(local.getDeclaration(), id);
        }
        if (statement instanceof IrStmt.If ifStmt) {
            return buildIf(process, ifStmt, id, segment);
        }
        if (statement instanceof IrStmt.Switch switchStmt) {
            return buildSwitch(process, switchStmt, id, segment);
        }
        if (statement instanceof IrStmt.SetState setState) {
            return carrying(statement, effect(
                    new CfgNode.SetState(process.getName(), setState.getState()),
                    new CfgNode.ResetTimer(process.getName())));
        }
        if (statement instanceof IrStmt.ResetTimer) {
            return carrying(statement, effect(new CfgNode.ResetTimer(process.getName())));
        }
        if (statement instanceof IrStmt.ProcessControl control) {
            return carrying(statement, buildProcessControl(process, control));
        }
        if (statement instanceof IrStmt.For forStmt) {
            return buildFor(process, forStmt, id);
        }
        if (statement instanceof IrStmt.CCode ccode) {
            return effect(new CfgNode.Unsupported("inline C",
                    "inline C is opaque to verification condition generation"));
        }
        if (statement instanceof IrStmt.Slice || statement instanceof IrStmt.Wait) {
            throw new IllegalStateException(
                    "wait/slice should have been removed by normalisation: " + statement);
        }
        throw new IllegalStateException("Unhandled statement: " + statement.getClass().getSimpleName());
    }

    /**
     * A loop is cut out of the enclosing path. The initialiser runs there, since it happens
     * once; past that the path knows the loop only through its invariant.
     *
     * <p>The update belongs to the body: what an iteration preserves is the invariant after
     * the body <em>and</em> the step that follows it, so the body graph built here runs both.
     * That graph is enumerated separately, by {@code PathEnumerator}, into the conditions
     * saying the invariant holds on entry and survives one iteration.
     */
    private Fragment buildFor(IrProcess process, IrStmt.For forStmt, String id) {
        // Every loop's invariant gets a name, whether or not one was written for it, so a
        // condition mentions the name rather than carrying the formula. The theory holding
        // the names defines it where an annotation says what it is, and leaves it
        // uninterpreted where nothing does. The name says which process and state the loop
        // is in, and which of that state's loops it is - loopInv_Pump_fill_0 - so a loop
        // added elsewhere renames none of them.
        Annotation invariant = loopInvariantOf(forStmt);
        String invariantName = "loopInv_" + currentState.replaceAll("[^A-Za-z0-9_]", "_") + "_"
                + (loopsPerState.merge(currentState, 1, Integer::sum) - 1);
        loopInvariants.add(new Cfg.LoopInvariant(invariantName, lineOf(forStmt), invariant));

        if (ExprLowering.writes(forStmt.getCondition())) {
            // The cut states the condition twice - negated past the loop, asserted inside
            // it - which only means anything if evaluating it changes nothing.
            return effect(new CfgNode.Unsupported("for",
                    "a loop condition that writes cannot be cut by its invariant, since the "
                            + "condition is stated both inside and past the loop"));
        }

        CfgNode.Join entry = new CfgNode.Join("for");
        CfgNode current = entry;
        for (IrDecl.Variable declaration : forStmt.getInitDeclarations()) {
            Fragment fragment = buildLocalDeclaration(declaration, id + "~init");
            current.addSuccessor(fragment.entry());
            current = fragment.exit();
        }
        if (forStmt.getInitExpression() != null) {
            Fragment fragment = buildExpressionStatement(forStmt.getInitExpression(), id + "~init");
            current.addSuccessor(fragment.entry());
            current = fragment.exit();
        }

        Fragment body = buildStatement(process, forStmt.getBody(), new Scope(id + "/body"));
        CfgNode bodyExit = body.exit();
        if (forStmt.getUpdate() != null) {
            Fragment update = buildExpressionStatement(forStmt.getUpdate(), id + "~update");
            bodyExit.addSuccessor(update.entry());
            bodyExit = update.exit();
        }
        bodyExit.addSuccessor(new CfgNode.Exit());

        CfgNode.LoopCut cut = new CfgNode.LoopCut(invariant, annotationOf(forStmt,
                Annotation.Kind.VARIANT), invariantName, forStmt.getCondition(), body.entry(),
                frameOf(body.entry()));
        cut.setOrigin(id, null, lineOf(forStmt));
        // The main path does not walk the body, so the cut carries what the body may do to
        // processes - for the static analysis, a change that may or may not have happened.
        if (attributes != null) {
            cut.setAttributes(attributes.of(forStmt));
        }
        current.addSuccessor(cut);
        return new Fragment(entry, cut);
    }

    /**
     * What a loop body leaves alone: every variable it never assigns and every process it
     * never moves. Writes are read off the body's own graph, nested loops included, so a
     * write anywhere in the body - inside a branch, in an expression, in an inner loop -
     * counts. A write to one element of an array counts as a write to the array.
     */
    private CfgNode.LoopCut.Frame frameOf(CfgNode bodyEntry) {
        Set<String> written = new LinkedHashSet<>();
        Set<String> moved = new LinkedHashSet<>();
        Set<CfgNode> seen = new LinkedHashSet<>();
        Deque<CfgNode> pending = new ArrayDeque<>();
        pending.add(bodyEntry);
        while (!pending.isEmpty()) {
            CfgNode node = pending.pop();
            if (!seen.add(node)) {
                continue;
            }
            if (node instanceof CfgNode.Assign assign) {
                written.add(assign.getTarget().getName());
            } else if (node instanceof CfgNode.SetState setState) {
                moved.add(setState.getProcess());
            } else if (node instanceof CfgNode.LoopCut inner) {
                pending.add(inner.getBodyEntry());
            }
            pending.addAll(node.getSuccessors());
        }

        List<String> variables = new ArrayList<>();
        for (String name : new TypeEnvironment(program).variableNames()) {
            if (!written.contains(name)) {
                variables.add(name);
            }
        }
        List<String> processes = new ArrayList<>();
        for (IrProcess process : program.getProcesses()) {
            if (!moved.contains(process.getName())) {
                processes.add(process.getName());
            }
        }
        return new CfgNode.LoopCut.Frame(variables, processes);
    }

    /**
     * {@code start}, {@code stop}, {@code error} and {@code restart}. Each moves a
     * process to a state; the ones targeting the enclosing process also reset its timer.
     */
    private Fragment buildProcessControl(IrProcess process, IrStmt.ProcessControl control) {
        String target = control.targetsEnclosingProcess() ? process.getName() : control.getProcess();
        String state = switch (control.getKind()) {
            case STOP -> "stop";
            case ERROR -> "error";
            case START, RESTART -> startStateOf(target);
        };

        List<CfgNode> effects = new ArrayList<>();
        effects.add(new CfgNode.SetState(target, state));
        if (target.equals(process.getName())) {
            effects.add(new CfgNode.ResetTimer(process.getName()));
        }
        return effect(effects.toArray(new CfgNode[0]));
    }

    private String startStateOf(String processName) {
        IrProcess target = program.findProcess(processName);
        if (target == null || target.getStartState() == null) {
            throw new IllegalStateException("no start state for process " + processName);
        }
        return target.getStartState().getName();
    }

    /** The invariant annotation attached to a loop, if it carries one. */
    private static Annotation loopInvariantOf(IrStmt.For loop) {
        return annotationOf(loop, Annotation.Kind.INVARIANT);
    }

    /** The annotation of one kind attached to a statement, if it carries one. */
    private static Annotation annotationOf(IrStmt statement, Annotation.Kind kind) {
        for (Annotation annotation : statement.getAnnotations()) {
            if (annotation.getKind() == kind) {
                return annotation;
            }
        }
        return null;
    }

    /**
     * Chains what one way of evaluating an expression does - its guards and its writes -
     * into a fragment. An expression that neither branches nor writes contributes nothing
     * but the join it starts with.
     */
    private Fragment stepsOf(ExprLowering.Outcome outcome) {
        CfgNode.Join entry = new CfgNode.Join("expression");
        CfgNode current = entry;
        for (CfgNode step : outcome.steps()) {
            current.addSuccessor(step);
            current = step;
        }
        return new Fragment(entry, current);
    }

    /**
     * An expression statement. Reflex takes C's semantics here, so the statement need not
     * be an assignment: whatever the expression is, its writes happen and its value is
     * then discarded. {@code f(x)}, {@code i++} and {@code a = b = c} are all ordinary
     * statements, and so is an expression that writes in several places.
     *
     * <p>An expression that can evaluate more than one way becomes a branch, since the
     * ways differ in what they write.
     */
    private Fragment buildExpressionStatement(IrExpr expr, String id) {
        List<ExprLowering.Outcome> outcomes = ExprLowering.lower(expr);
        if (outcomes.size() == 1) {
            return stepsOf(outcomes.get(0));
        }

        CfgNode.Join entry = new CfgNode.Join("expression");
        CfgNode.Join exit = new CfgNode.Join("expression end");
        for (int way = 0; way < outcomes.size(); way++) {
            Fragment fragment = stepsOf(outcomes.get(way));
            way(fragment, id, way);
            entry.addSuccessor(fragment.entry());
            fragment.exit().addSuccessor(exit);
        }
        return new Fragment(entry, exit);
    }

    private Fragment buildLocalDeclaration(IrDecl.Variable variable, String id) {
        if (variable.getInitializer() == null) {
            CfgNode.Join node = new CfgNode.Join("declaration");
            return new Fragment(node, node);
        }

        CfgNode.Join entry = new CfgNode.Join("declaration");
        CfgNode.Join exit = new CfgNode.Join("declaration end");
        List<ExprLowering.Outcome> outcomes = ExprLowering.lower(variable.getInitializer());
        for (int way = 0; way < outcomes.size(); way++) {
            ExprLowering.Outcome outcome = outcomes.get(way);
            IrExpr.VarRef target = new IrExpr.VarRef(variable.getName());
            target.setResultType(variable.getType());

            Fragment fragment = stepsOf(outcome);
            if (outcomes.size() > 1) {
                way(fragment, id, way);
            }
            CfgNode.Assign assign = new CfgNode.Assign(target, outcome.value());
            fragment.exit().addSuccessor(assign);
            entry.addSuccessor(fragment.entry());
            assign.addSuccessor(exit);
        }
        return new Fragment(entry, exit);
    }

    /**
     * Branches once per way the condition can be evaluated. Short-circuiting means
     * {@code a && b} has three: {@code a} false and {@code b} never evaluated, both true,
     * and {@code a} true with {@code b} false. An outcome whose value is already a
     * constant contributes only the branch it can actually take.
     */
    private Fragment buildIf(IrProcess process, IrStmt.If ifStmt, String id, String segment) {
        CfgNode.Join entry = new CfgNode.Join("if");
        CfgNode.Join exit = new CfgNode.Join("if end");

        List<ExprLowering.Outcome> outcomes = ExprLowering.lower(ifStmt.getCondition());
        for (int way = 0; way < outcomes.size(); way++) {
            ExprLowering.Outcome outcome = outcomes.get(way);
            // What evaluating the condition does happens once, before either branch.
            Fragment evaluated = stepsOf(outcome);
            if (outcomes.size() > 1) {
                way(evaluated, id, way);
            }
            entry.addSuccessor(evaluated.entry());

            if (!outcome.isConstant(false)) {
                addBranch(process, evaluated.exit(), exit,
                        IrCopier.copy(outcome.value()), ifStmt.getThenBranch(), id, segment, "T");
            }
            if (!outcome.isConstant(true)) {
                addBranch(process, evaluated.exit(), exit,
                        ExprLowering.not(outcome.value()), ifStmt.getElseBranch(), id, segment, "F");
            }
        }
        return new Fragment(entry, exit);
    }

    /**
     * Marks one of the ways an expression can evaluate, where there are several: the way is
     * the decision a path takes there, {@code ~w0}, {@code ~w1}, in the order the lowering
     * gives them.
     */
    private static void way(Fragment fragment, String id, int way) {
        String segment = id.substring(id.lastIndexOf('/') + 1);
        fragment.entry().setOrigin(id + "~w" + way, segment + "~w" + way, 0);
    }

    private void addBranch(IrProcess process, CfgNode entry, CfgNode exit,
                           IrExpr guardCondition, IrStmt body, String id, String segment,
                           String outcome) {
        CfgNode.Guard guard = new CfgNode.Guard(guardCondition);
        guard.setOrigin(id + "=" + outcome, segment + "=" + outcome, 0);
        entry.addSuccessor(guard);
        Fragment fragment = buildStatement(process, body, new Scope(id + "=" + outcome));
        guard.addSuccessor(fragment.entry());
        fragment.exit().addSuccessor(exit);
    }

    /**
     * Every case is independent after normalisation, so each becomes a branch guarded by
     * the selector matching its label. The default is guarded by the selector matching
     * none of them.
     */
    private Fragment buildSwitch(IrProcess process, IrStmt.Switch switchStmt, String id,
                                 String segment) {
        CfgNode.Join entry = new CfgNode.Join("switch");
        CfgNode.Join exit = new CfgNode.Join("switch end");

        // The selector is evaluated once, before any case is chosen, so its writes happen
        // once however many cases there are.
        List<ExprLowering.Outcome> outcomes = ExprLowering.lower(switchStmt.getSelector());
        for (int way = 0; way < outcomes.size(); way++) {
            ExprLowering.Outcome outcome = outcomes.get(way);
            Fragment evaluated = stepsOf(outcome);
            if (outcomes.size() > 1) {
                way(evaluated, id, way);
            }
            entry.addSuccessor(evaluated.entry());
            addCases(process, switchStmt, outcome.value(), evaluated.exit(), exit, id, segment);
        }
        return new Fragment(entry, exit);
    }

    /**
     * A case is named by its label, not its position, so the copies normalisation makes to
     * remove fall-through are told apart by the case they were copied into.
     */
    private void addCases(IrProcess process, IrStmt.Switch switchStmt, IrExpr selector,
                          CfgNode entry, CfgNode exit, String id, String segment) {
        List<IrExpr> labels = new ArrayList<>();
        boolean hasDefault = false;

        for (IrStmt.SwitchCase clause : switchStmt.getCases()) {
            IrExpr guard;
            if (clause.isDefault()) {
                hasDefault = true;
                guard = matchesNone(selector, labels);
            } else {
                guard = comparison(IrExpr.BinaryOp.EQ, selector, clause.getLabel());
                labels.add(clause.getLabel());
            }

            CfgNode.Guard guardNode = new CfgNode.Guard(guard);
            String outcome = clause.isDefault() ? "default" : "case:" + clause.getLabel();
            guardNode.setOrigin(id + "=" + outcome, segment + "=" + outcome, 0);
            entry.addSuccessor(guardNode);

            CfgNode current = guardNode;
            Scope inside = new Scope(id + "=" + outcome);
            for (IrStmt statement : clause.getStatements()) {
                Fragment fragment = buildStatement(process, statement, inside);
                current.addSuccessor(fragment.entry());
                current = fragment.exit();
            }
            current.addSuccessor(exit);
        }

        if (!hasDefault) {
            // With no default, matching nothing simply falls through the switch.
            CfgNode.Guard none = new CfgNode.Guard(matchesNone(selector, labels));
            none.setOrigin(id + "=none", segment + "=none", 0);
            entry.addSuccessor(none);
            none.addSuccessor(exit);
        }

        if (switchStmt.getCases().isEmpty()) {
            entry.addSuccessor(exit);
        }
    }

    private IrExpr matchesNone(IrExpr selector, List<IrExpr> labels) {
        if (labels.isEmpty()) {
            IrExpr trueLiteral = new IrExpr.Literal(IrExpr.Literal.Kind.BOOL, "true");
            trueLiteral.setResultType(IrType.BOOL);
            return trueLiteral;
        }
        IrExpr result = null;
        for (IrExpr label : labels) {
            IrExpr differs = comparison(IrExpr.BinaryOp.NE, selector, label);
            result = result == null ? differs : and(result, differs);
        }
        return result;
    }

    private IrExpr comparison(IrExpr.BinaryOp op, IrExpr left, IrExpr right) {
        IrExpr comparison = new IrExpr.Binary(op,
                IrCopier.copy(left), IrCopier.copy(right));
        comparison.setResultType(IrType.BOOL);
        return comparison;
    }

    private IrExpr and(IrExpr left, IrExpr right) {
        IrExpr conjunction = new IrExpr.Binary(IrExpr.BinaryOp.AND, left, right);
        conjunction.setResultType(IrType.BOOL);
        return conjunction;
    }

    @SuppressWarnings("unused")
    private IrExpr negate(IrExpr condition) {
        IrExpr negated = new IrExpr.Unary(IrExpr.UnaryOp.NOT,
                IrCopier.copy(condition));
        negated.setResultType(IrType.BOOL);
        return negated;
    }

    /**
     * Attaches a statement's attributes to the first node of its fragment. Only the
     * leading node carries them, so accumulating along a path counts each effect once.
     */
    private Fragment carrying(IrStmt statement, Fragment fragment) {
        if (attributes != null) {
            fragment.entry().setAttributes(attributes.of(statement));
        }
        return fragment;
    }

    /** The source line a statement came from, or 0 for one no source produced. */
    private static int lineOf(IrStmt statement) {
        return statement == null ? 0 : lineOf(statement.getSource());
    }

    private static int lineOf(org.antlr.v4.runtime.ParserRuleContext source) {
        return source == null ? 0 : source.getStart().getLine();
    }

    /** A straight-line fragment performing the given effects in order. */
    private Fragment effect(CfgNode... nodes) {
        CfgNode first = nodes[0];
        CfgNode current = first;
        for (int i = 1; i < nodes.length; i++) {
            current.addSuccessor(nodes[i]);
            current = nodes[i];
        }
        return new Fragment(first, current);
    }
}
