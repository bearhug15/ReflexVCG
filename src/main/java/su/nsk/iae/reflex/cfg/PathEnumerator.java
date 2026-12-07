package su.nsk.iae.reflex.cfg;

import su.nsk.iae.reflex.analysis.PathState;
import su.nsk.iae.reflex.analysis.StaticAnalysis;
import su.nsk.iae.reflex.ann.AnnTranslator;
import su.nsk.iae.reflex.ir.Annotation;
import su.nsk.iae.reflex.ir.IrCopier;
import su.nsk.iae.reflex.ir.IrExpr;
import su.nsk.iae.reflex.ir.IrType;
import su.nsk.iae.reflex.vc.IsabelleRenderer;
import su.nsk.iae.reflex.vc.VcStatement;
import su.nsk.iae.reflex.vc.VerificationCondition;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Enumerates the paths of a {@link Cfg}, turning each into verification conditions.
 *
 * <p>A plain depth-first walk, emitting on reaching the exit. The previous generator
 * extended jgrapht's AbstractGraphIterator while firing its own traversal events and
 * keeping the accumulated state in listener fields; here the recursion carries its own
 * state and nothing is shared.
 *
 * <p>State variables are numbered along the path: an effect consumes the current one and
 * produces the next, so a condition reads as a chain {@code st0, st1, ... st_final}.
 *
 * <p>A path may produce more than one condition. An annotation contributes an obligation
 * discharging it, and a loop contributes the conditions that its invariant holds on entry
 * and survives an iteration. Where a path leaves the scale of an invariant holding a
 * {@code within} - a loop, a process's state, a running process - it contributes the
 * condition that nothing of it is left pending there.
 */
public final class PathEnumerator {

    /** Guards against runaway enumeration if the graph ever contains a cycle. */
    private static final int MAX_PATHS = 500_000;

    /** Stands for the state a loop was entered at, in the conditions about its body. */
    private static final String LOOP_ENTRY_STATE = "t0";

    private final Cfg cfg;
    private final StaticAnalysis analysis;
    private final AnnTranslator annotations;
    private final List<VcStatement> preamble;
    private final List<ScaleInvariant> scaleInvariants;
    /**
     * Where the paths enumerated here are: empty for the cycle, {@code IN:<loop id>} for a
     * loop body. It begins the decisions of every key, so a condition inside a body is never
     * taken for one of the cycle's.
     */
    private final String scope;
    /** Whether an invariant owes anything at an exit, which does not depend on the exit. */
    private final Map<Annotation, Boolean> owesAtExit = new HashMap<>();
    private int emitted;
    private int pruned;
    private AnnTranslator fallbackTranslator;
    private List<String> enclosingLoops = List.of();

    public PathEnumerator(Cfg cfg) {
        this(cfg, null, null);
    }

    public PathEnumerator(Cfg cfg, StaticAnalysis analysis) {
        this(cfg, analysis, null);
    }

    /**
     * @param analysis    discards paths shown to be impossible; null keeps every path
     * @param annotations translates the annotations met along a path; null ignores them
     */
    public PathEnumerator(Cfg cfg, StaticAnalysis analysis, AnnTranslator annotations) {
        this(cfg, analysis, annotations, List.of(), List.of(), "");
    }

    /**
     * @param scaleInvariants the invariants written on processes and their states, whose
     *                        {@code within}s are owed where a path leaves their scale
     */
    public PathEnumerator(Cfg cfg, StaticAnalysis analysis, AnnTranslator annotations,
                          List<ScaleInvariant> scaleInvariants) {
        this(cfg, analysis, annotations, List.of(), scaleInvariants, "");
    }

    /**
     * An invariant on a process or one of its states: what a path leaving that scale has
     * to check.
     *
     * @param pstate the state for a state invariant, null for a process invariant
     */
    public record ScaleInvariant(Annotation annotation, AnnTranslator.Scale scale,
                                 String process, String pstate) {
    }

    /**
     * @param preamble what every path may assume before its first step - for a loop body,
     *                 the invariant and the condition, so that a condition derived inside
     *                 the body knows what the iteration knew
     */
    private PathEnumerator(Cfg cfg, StaticAnalysis analysis, AnnTranslator annotations,
                           List<VcStatement> preamble, List<ScaleInvariant> scaleInvariants,
                           String scope) {
        this.cfg = cfg;
        this.analysis = analysis;
        this.annotations = annotations;
        this.preamble = List.copyOf(preamble);
        this.scaleInvariants = List.copyOf(scaleInvariants);
        this.scope = scope;
    }

    /** How many times a subtree was abandoned because the path became impossible. */
    public int getPruned() {
        return pruned;
    }

    public int getEmitted() {
        return emitted;
    }

    /** Collects every condition. Convenient for tests and small programs. */
    public List<VerificationCondition> enumerate() {
        List<VerificationCondition> conditions = new ArrayList<>();
        forEach(conditions::add);
        return conditions;
    }

    /** Streams conditions to {@code sink}, so large programs need not be held in memory. */
    public void forEach(Consumer<VerificationCondition> sink) {
        emitted = 0;
        pruned = 0;
        walk(cfg.getEntry(), PathState.INITIAL, new ArrayList<>(), sink);
    }

    private void walk(CfgNode node, PathState state, List<CfgNode> path,
                      Consumer<VerificationCondition> sink) {
        if (emitted >= MAX_PATHS) {
            throw new IllegalStateException(
                    "path enumeration exceeded " + MAX_PATHS + " conditions; the graph may contain a cycle");
        }

        // Checked before descending, so an impossible path costs nothing beyond the node
        // that made it impossible - the whole subtree below is skipped.
        PathState next = analysis == null ? state : analysis.step(state, node);
        if (next == null) {
            pruned++;
            return;
        }

        path.add(node);
        if (node.isTerminal()) {
            for (VerificationCondition condition : build(path)) {
                sink.accept(condition);
                emitted++;
            }
        } else {
            for (CfgNode successor : node.getSuccessors()) {
                walk(successor, next, path, sink);
            }
        }
        path.remove(path.size() - 1);
    }

    // ------------------------------------------------------------------ conditions

    /** Numbers the states along one path and collects what it produces. */
    private static final class Builder {
        private final VerificationCondition main = new VerificationCondition();
        private final List<VerificationCondition> derived = new ArrayList<>();
        /** The decisions the path has taken so far: which successor it chose at each branch. */
        private final List<String> decisions = new ArrayList<>();
        /** Every state named so far, in order, so a read pinned to an earlier one resolves. */
        private final List<String> states = new ArrayList<>(List.of("st0"));
        /** Saved per statement and per path, never overwritten by a nested statement. */
        private final Map<CfgNode.StatementEntry, String> statementEntries = new IdentityHashMap<>();
        private int stateIndex;
        private int checks;
        private String current = "st0";
        /**
         * The state each process is known to be in at {@link #current}: from the branch the
         * path took over its states, and from the moves made since. A process another one
         * moved before its own turn, or a loop may have moved, is not known.
         */
        private final Map<String, String> known = new LinkedHashMap<>();

        String next() {
            String name = "st" + (++stateIndex);
            states.add(name);
            return name;
        }

        /**
         * The key of a condition stated here: what it is, what it belongs to, and the
         * decisions that led to it - {@code ASSERT@P:Pump/S:idle/AS:x/@assert:1a2b3c|S:idle}.
         */
        String key(String kind, String owner) {
            return kind + (owner == null ? "" : "@" + owner) + "|" + String.join("/", decisions);
        }

        void add(VcStatement statement, CfgNode node) {
            main.add(statement, origin(node));
        }

        /**
         * The state {@code stepsBack} before {@link #current}, which is what a read pinned
         * by {@code ExprLowering} names.
         */
        String stateBefore(int stepsBack) {
            int index = states.size() - 1 - stepsBack;
            if (index < 0) {
                throw new IllegalStateException(
                        "a read pinned " + stepsBack + " states back, but only "
                                + states.size() + " have been named");
            }
            return states.get(index);
        }

        /**
         * Names the states an expression's pinned reads refer to.
         *
         * <p>A graph node is shared by every path through it and the paths number their
         * states differently, so this copies rather than filling the node's own
         * expression in. An expression with no pins - anything without a write inside it -
         * is returned untouched.
         */
        IrExpr resolve(IrExpr expr) {
            return hasPins(expr) ? pin(expr) : expr;
        }

        private IrExpr pin(IrExpr expr) {
            if (expr instanceof IrExpr.At at) {
                IrExpr resolved = new IrExpr.At(pin(at.getOperand()), stateBefore(at.getStepsBack()));
                resolved.setResultType(at.getResultType());
                return resolved;
            }
            if (expr instanceof IrExpr.VarRef ref) {
                List<IrExpr.Access> path = new ArrayList<>();
                for (IrExpr.Access access : ref.getAccesses()) {
                    path.add(access instanceof IrExpr.IndexAccess index
                            ? new IrExpr.IndexAccess(pin(index.getIndex()))
                            : access);
                }
                IrExpr.VarRef resolved = new IrExpr.VarRef(ref.getName(), path);
                resolved.setResultType(ref.getResultType());
                return resolved;
            }
            if (expr instanceof IrExpr.Binary binary) {
                IrExpr resolved = new IrExpr.Binary(binary.getOp(),
                        pin(binary.getLeft()), pin(binary.getRight()));
                resolved.setResultType(binary.getResultType());
                return resolved;
            }
            if (expr instanceof IrExpr.Unary unary) {
                IrExpr resolved = new IrExpr.Unary(unary.getOp(), pin(unary.getOperand()));
                resolved.setResultType(unary.getResultType());
                return resolved;
            }
            if (expr instanceof IrExpr.Cast cast) {
                IrExpr resolved = new IrExpr.Cast(cast.getTargetType(), pin(cast.getOperand()),
                        cast.getPreType(), cast.isImplicit());
                resolved.setResultType(cast.getResultType());
                return resolved;
            }
            if (expr instanceof IrExpr.Call call) {
                List<IrExpr> arguments = new ArrayList<>();
                call.getArguments().forEach(a -> arguments.add(pin(a)));
                IrExpr resolved = new IrExpr.Call(call.getFunction(), arguments);
                resolved.setResultType(call.getResultType());
                return resolved;
            }
            return expr;
        }

        private static boolean hasPins(IrExpr expr) {
            if (expr == null) {
                return false;
            }
            if (expr instanceof IrExpr.At) {
                return true;
            }
            if (expr instanceof IrExpr.VarRef ref) {
                return ref.getAccesses().stream()
                        .anyMatch(access -> access instanceof IrExpr.IndexAccess index
                                && hasPins(index.getIndex()));
            }
            if (expr instanceof IrExpr.Binary binary) {
                return hasPins(binary.getLeft()) || hasPins(binary.getRight());
            }
            if (expr instanceof IrExpr.Unary unary) {
                return hasPins(unary.getOperand());
            }
            if (expr instanceof IrExpr.Cast cast) {
                return hasPins(cast.getOperand());
            }
            if (expr instanceof IrExpr.Call call) {
                return call.getArguments().stream().anyMatch(Builder::hasPins);
            }
            return false;
        }
    }

    /** Converts one path into the conditions describing it. */
    private List<VerificationCondition> build(List<CfgNode> path) {
        Builder builder = new Builder();
        if (!scope.isEmpty()) {
            builder.decisions.add(scope);
        }
        builder.main.add(new VcStatement.Invariant(builder.current));
        preamble.forEach(builder.main::add);

        CfgNode previous = null;
        for (CfgNode node : path) {
            if (previous != null && previous.getSuccessors().size() > 1) {
                builder.decisions.add(decisionOf(previous, node));
            }
            step(builder, node);
            previous = node;
        }

        builder.main.add(new VcStatement.Final(IsabelleRenderer.FINAL_STATE, builder.current));
        builder.main.setFinalState(IsabelleRenderer.FINAL_STATE);
        builder.main.setKey(builder.key("VC", null));

        List<VerificationCondition> conditions = new ArrayList<>();
        conditions.add(builder.main);
        conditions.addAll(builder.derived);
        return conditions;
    }

    /**
     * What taking {@code chosen} out of {@code branch} says. The graph labels every
     * alternative it builds; one it does not - the way out of an empty switch - is named by
     * its position, which is all that tells it from its siblings.
     */
    private static String decisionOf(CfgNode branch, CfgNode chosen) {
        return chosen.getDecision() != null
                ? chosen.getDecision()
                : "#" + branch.getSuccessors().indexOf(chosen);
    }

    /** Where a statement comes from, for explaining what changed: the node's id and line. */
    private static String origin(CfgNode node) {
        if (node.getId() == null) {
            return null;
        }
        return node.getLine() > 0 ? node.getId() + " (line " + node.getLine() + ")" : node.getId();
    }

    private void step(Builder builder, CfgNode node) {
        if (node instanceof CfgNode.InState inState) {
            builder.add(new VcStatement.ProcessInState(
                    builder.current, inState.getProcess(), inState.getState()), node);
            builder.known.put(inState.getProcess(), inState.getState());
        } else if (node instanceof CfgNode.Guard guard) {
            builder.add(new VcStatement.Condition(
                    builder.current, builder.resolve(guard.getCondition())), node);
        } else if (node instanceof CfgNode.TimeoutGuard timeout) {
            builder.add(new VcStatement.TimeoutCheck(builder.current, timeout.getProcess(),
                    timeout.getDuration(), timeout.isExceeded()), node);
        } else if (node instanceof CfgNode.Assign assign) {
            // Resolved before the write, since the value is read in the state before it.
            IrExpr value = builder.resolve(assign.getValue());
            IrExpr.VarRef into = (IrExpr.VarRef) builder.resolve(assign.getTarget());
            String target = builder.next();
            builder.add(new VcStatement.Assign(target, builder.current, into, value), node);
            builder.current = target;
        } else if (node instanceof CfgNode.InputChoice input) {
            String target = builder.next();
            builder.add(new VcStatement.InputChoice(
                    target, builder.current, input.getVariable(), input.getType()), node);
            builder.current = target;
        } else if (node instanceof CfgNode.SetState setState) {
            scaleExits(builder, setState);
            builder.known.put(setState.getProcess(), setState.getState());
            String target = builder.next();
            builder.add(new VcStatement.SetProcessState(
                    target, builder.current, setState.getProcess(), setState.getState()), node);
            builder.current = target;
        } else if (node instanceof CfgNode.ResetTimer reset) {
            String target = builder.next();
            builder.add(new VcStatement.ResetTimer(target, builder.current, reset.getProcess()), node);
            builder.current = target;
        } else if (node instanceof CfgNode.ToEnv) {
            String target = builder.next();
            builder.add(new VcStatement.ToEnv(target, builder.current), node);
            builder.current = target;
        } else if (node instanceof CfgNode.StatementEntry entry) {
            builder.statementEntries.put(entry, builder.current);
        } else if (node instanceof CfgNode.Check check) {
            annotationCheck(builder, check);
        } else if (node instanceof CfgNode.LoopCut cut) {
            loopCut(builder, cut);
        } else if (node instanceof CfgNode.Unsupported unsupported) {
            throw new UnsupportedConstructException(unsupported);
        }
        // Entry, Exit and Join carry no assumption.
    }

    /**
     * An annotation met along the path. Both kinds produce an obligation discharging the
     * formula at its check point; an {@code assume} additionally lets the rest of the
     * path rely on it.
     */
    private void annotationCheck(Builder builder, CfgNode.Check check) {
        if (annotations == null) {
            return;
        }
        Annotation annotation = check.getAnnotation();
        su.nsk.iae.reflex.term.Term state = new su.nsk.iae.reflex.term.Term.Var(builder.current);
        su.nsk.iae.reflex.term.Term formula = annotations.translateAt(annotation, state,
                new su.nsk.iae.reflex.term.Term.Var(check.getEntry() == null ? builder.current
                        : Objects.requireNonNull(builder.statementEntries.get(check.getEntry()),
                                "assertion reached without its statement entry")));

        VerificationCondition obligation = builder.main.copy();
        obligation.setKind(annotation.getKind() == Annotation.Kind.ASSUME
                ? VerificationCondition.Kind.ASSUME
                : VerificationCondition.Kind.ASSERT);
        obligation.setConclusion(formula);
        obligation.setFinalState(builder.current);
        obligation.setNote(annotation.getKind().name().toLowerCase()
                + " at line " + annotation.getLine() + ": " + annotation.getText());
        obligation.setKey(builder.key(annotation.getKind().name(), check.getId()));
        builder.derived.add(obligation);

        if (annotation.getKind() == Annotation.Kind.ASSUME) {
            builder.add(new VcStatement.Assumption(
                    builder.current + "_assume_" + builder.checks++, formula), check);
        }
    }

    /**
     * A loop, split by its invariant and its condition into three parts, as the loop
     * section of the specification has it:
     *
     * <ul>
     *   <li>the invariant holds on entry;</li>
     *   <li>assuming it and the loop condition, one iteration preserves it;</li>
     *   <li>the path continues past the loop knowing the invariant, and that the condition
     *       has become false.</li>
     * </ul>
     *
     * <p>The state after the loop is opaque: how many iterations ran is not known, so
     * nothing is claimed of it beyond the invariant.
     */
    private void loopCut(Builder builder, CfgNode.LoopCut cut) {
        AnnTranslator translator = translator();
        su.nsk.iae.reflex.term.Term preLoop = new su.nsk.iae.reflex.term.Term.Var(builder.current);
        String name = cut.getInvariantName();

        String afterLoop = builder.next();

        // The invariant holds when the loop is reached, the run starting there.
        VerificationCondition entry = builder.main.copy();
        entry.setKind(VerificationCondition.Kind.LOOP_ENTRY);
        entry.setConclusion(translator.loopInvariantAt(name, preLoop, preLoop));
        entry.setFinalState(builder.current);
        entry.setNote("loop invariant on entry, " + describe(cut));
        entry.setKey(builder.key("LOOPENTRY", cut.getId()));
        builder.derived.add(entry);

        // One iteration preserves it.
        builder.derived.addAll(preservationConditions(cut, name));

        // Past the loop.
        su.nsk.iae.reflex.term.Term after = new su.nsk.iae.reflex.term.Term.Var(afterLoop);
        builder.add(new VcStatement.OpaqueState(afterLoop, builder.current, name), cut);
        if (cut.getCondition() != null) {
            builder.add(new VcStatement.Assumption(afterLoop + "_zero_iterations",
                    su.nsk.iae.reflex.term.Terms.implication(
                            new su.nsk.iae.reflex.term.Term.Expr(negated(cut.getCondition()), builder.current,
                                    new IsabelleRenderer().renderExpression(negated(cut.getCondition()), builder.current)),
                            new su.nsk.iae.reflex.term.Term.Infix("=", after, preLoop))), cut);
        }
        // An opaque loop can contain its own and nested iterations, but no cycle
        // boundary or iteration end belonging to an enclosing loop.
        var point = new su.nsk.iae.reflex.term.Term.Var("loop_point");
        List<su.nsk.iae.reflex.term.Term> excluded = new ArrayList<>();
        excluded.add(new su.nsk.iae.reflex.term.Term.Prefix("\\<not>",
                su.nsk.iae.reflex.term.Terms.toEnvP(point)));
        for (String outer : enclosingLoops) {
            excluded.add(new su.nsk.iae.reflex.term.Term.Prefix("\\<not>",
                    new su.nsk.iae.reflex.term.Term.App("toLoopP", List.of(
                            new su.nsk.iae.reflex.term.Term.Quoted(outer), point))));
        }
        builder.add(new VcStatement.Assumption(afterLoop + "_history",
                su.nsk.iae.reflex.term.Terms.forall(point,
                        su.nsk.iae.reflex.term.Terms.implication(
                                su.nsk.iae.reflex.term.Terms.conjunction(List.of(
                                        su.nsk.iae.reflex.term.Terms.substate(preLoop, point),
                                        su.nsk.iae.reflex.term.Terms.substate(point, after),
                                        new su.nsk.iae.reflex.term.Term.Infix("\\<noteq>", point, preLoop))),
                                su.nsk.iae.reflex.term.Terms.conjunction(excluded)))), cut);
        builder.add(new VcStatement.Assumption(afterLoop + "_invariant",
                translator.loopInvariantUpTo(name, preLoop, after)), cut);
        su.nsk.iae.reflex.term.Term frame = frameOf(cut.getFrame(), preLoop, after);
        if (frame != null) {
            builder.add(new VcStatement.Assumption(afterLoop + "_frame", frame), cut);
        }
        builder.current = afterLoop;
        if (cut.getCondition() != null) {
            builder.add(new VcStatement.Condition(builder.current, negated(cut.getCondition())), cut);
        }
        // A process the body may move is no longer known to be where it was.
        builder.known.keySet().retainAll(cut.getFrame().processes());
        loopExit(builder, cut, preLoop, after);
    }

    /**
     * Leaving a loop: the run of its invariant ends here, so a {@code within} in it must not
     * be left pending. Stated where the path continues, knowing what the path past the loop
     * knows - the invariant, the frame, and that the condition has become false.
     */
    private void loopExit(Builder builder, CfgNode.LoopCut cut,
                          su.nsk.iae.reflex.term.Term preLoop, su.nsk.iae.reflex.term.Term after) {
        if (annotations == null || cut.getInvariant() == null) {
            return;
        }
        su.nsk.iae.reflex.term.Term owed = annotations.translateExit(
                cut.getInvariant(), after, AnnTranslator.Scale.FOR, null, null, preLoop, cut.getInvariantName());
        if (owed == null) {
            return;
        }
        VerificationCondition exit = builder.main.copy();
        exit.setKind(VerificationCondition.Kind.LOOP_EXIT);
        exit.setConclusion(owed);
        exit.setFinalState(builder.current);
        exit.setNote("nothing of the loop invariant pending when the loop ends, "
                + describe(cut) + ": " + cut.getInvariant().getText());
        exit.setKey(builder.key("LOOPEXIT", cut.getId()));
        builder.derived.add(exit);
    }

    /**
     * A process moved to another state: the scale of every invariant on the state it leaves
     * ends here, and so does the scale of its process invariants if it stops or fails. Each
     * invariant with a {@code within} gets the condition that none of it is left pending,
     * stated in the state just before the move.
     *
     * <p>Where the path says which state the process is in, an invariant of another state
     * is not left and gets nothing. Where it does not - another process moving this one
     * before its turn, or a loop that may have moved it - the obligation carries the scope as
     * its condition, and holds trivially if the process was elsewhere.
     */
    private void scaleExits(Builder builder, CfgNode.SetState move) {
        scaleExits(builder, move, move);
    }

    private void scaleExits(Builder builder, CfgNode.SetState move, CfgNode node) {
        if (annotations == null || scaleInvariants.isEmpty()) {
            return;
        }
        String process = move.getProcess();
        String target = move.getState();
        String from = builder.known.get(process);
        for (ScaleInvariant invariant : scaleInvariants) {
            if (!invariant.process().equals(process) || !leaves(invariant, from, target)
                    || !owesAtExit(invariant)) {
                continue;
            }
            su.nsk.iae.reflex.term.Term at = new su.nsk.iae.reflex.term.Term.Var(builder.current);
            su.nsk.iae.reflex.term.Term owed = annotations.translateExit(invariant.annotation(),
                    at, invariant.scale(), invariant.process(), invariant.pstate(), null);

            VerificationCondition exit = builder.main.copy();
            exit.setKind(VerificationCondition.Kind.SCALE_EXIT);
            exit.setConclusion(owed);
            exit.setFinalState(builder.current);
            exit.setNote("nothing pending when " + process + " moves to " + target
                    + (invariant.pstate() != null ? ", leaving " + invariant.pstate() : "")
                    + ", invariant at line " + invariant.annotation().getLine() + ": "
                    + invariant.annotation().getText());
            exit.setKey(builder.key("EXIT", node.getId() + "/" + invariant.process()
                    + (invariant.pstate() != null ? "." + invariant.pstate() : "")
                    + ":" + CfgBuilder.h6(invariant.annotation().getText())));
            builder.derived.add(exit);
        }
    }

    /**
     * Whether a move may end an invariant's scale: a state invariant's when the process
     * goes to another state, a process invariant's when it stops or fails. A move from a
     * state the path knows to be outside the scale ends nothing.
     *
     * @param from where the process is known to be, or null when the path does not say
     */
    private static boolean leaves(ScaleInvariant invariant, String from, String target) {
        if (invariant.scale() == AnnTranslator.Scale.PSTATE) {
            return !invariant.pstate().equals(target)
                    && (from == null || from.equals(invariant.pstate()));
        }
        if (invariant.scale() == AnnTranslator.Scale.PROCESS) {
            return isInactive(target) && (from == null || !isInactive(from));
        }
        return false;
    }

    private static boolean isInactive(String pstate) {
        return pstate.equals("stop") || pstate.equals("error");
    }

    private boolean owesAtExit(ScaleInvariant invariant) {
        return owesAtExit.computeIfAbsent(invariant.annotation(), a -> annotations.translateExit(a,
                new su.nsk.iae.reflex.term.Term.Var("e"), invariant.scale(), invariant.process(),
                invariant.pstate(), null) != null);
    }

    /**
     * What the state past a loop shares with the state before it: every variable the body
     * never writes reads the same, and every process the body never moves is in the same
     * state. Null when there is nothing to say.
     */
    private static su.nsk.iae.reflex.term.Term frameOf(
            CfgNode.LoopCut.Frame frame, su.nsk.iae.reflex.term.Term before,
            su.nsk.iae.reflex.term.Term after) {
        List<su.nsk.iae.reflex.term.Term> unchanged = new ArrayList<>();
        for (String variable : frame.variables()) {
            unchanged.add(new su.nsk.iae.reflex.term.Term.Infix("=",
                    rawValue(after, variable), rawValue(before, variable)));
        }
        for (String process : frame.processes()) {
            unchanged.add(new su.nsk.iae.reflex.term.Term.Infix("=",
                    su.nsk.iae.reflex.term.Terms.pstateOf(after, process),
                    su.nsk.iae.reflex.term.Terms.pstateOf(before, process)));
            // Nor where it last changed state: a loop that never moves a process cannot
            // move the state prevProcState finds for it either.
            unchanged.add(new su.nsk.iae.reflex.term.Term.Infix("=",
                    prevProcState(after, process), prevProcState(before, process)));
        }
        return unchanged.isEmpty() ? null : su.nsk.iae.reflex.term.Terms.conjunction(unchanged);
    }

    /** {@code prevProcState s ''p''}: the state just before the process last changed state. */
    private static su.nsk.iae.reflex.term.Term prevProcState(su.nsk.iae.reflex.term.Term state,
                                                             String process) {
        return new su.nsk.iae.reflex.term.Term.App("prevProcState",
                List.of(state, new su.nsk.iae.reflex.term.Term.Quoted(process)));
    }

    /** {@code getVarVal s ''v'' []}: the whole value, whatever its type or shape. */
    private static su.nsk.iae.reflex.term.Term rawValue(su.nsk.iae.reflex.term.Term state,
                                                        String variable) {
        return new su.nsk.iae.reflex.term.Term.App("getVarVal", List.of(state,
                new su.nsk.iae.reflex.term.Term.Quoted(variable),
                new su.nsk.iae.reflex.term.Term.ListTerm(List.of())));
    }

    /**
     * One condition per path through the loop body: it keeps the invariant.
     *
     * <p>The body is numbered from its own {@code st0}, so the invariant is instantiated
     * against those states rather than the enclosing path's - it is assumed up to where the
     * body starts and shown up to the environment step that ends the iteration.
     *
     * <p>Which iteration this is, and so which state the run began at, is not known here:
     * {@value #LOOP_ENTRY_STATE} stands for it, free in the condition and therefore
     * universally quantified, and the same state bounds the invariant on both sides.
     *
     * <p>The invariant and the condition seed every path through the body, so a condition
     * derived inside it - an annotation, or a loop nested in it - is stated knowing what
     * the iteration knew. A nested loop's own body is enumerated in its own frame and seeded
     * with its own invariant, so the two never mix.
     */
    private List<VerificationCondition> preservationConditions(
            CfgNode.LoopCut cut, String name) {

        List<VerificationCondition> conditions = new ArrayList<>();
        if (cut.getVariant() != null && annotations != null) {
            conditions.add(variantBound(cut, name));
        }
        su.nsk.iae.reflex.term.Term entry = new su.nsk.iae.reflex.term.Term.Var(LOOP_ENTRY_STATE);
        su.nsk.iae.reflex.term.Term bodyStart = new su.nsk.iae.reflex.term.Term.Var("st0");

        Cfg bodyGraph = new Cfg(cut.getBodyEntry(), null, cfg.getProgram());
        // No pruning inside the body: the analysis reasons about whole cycles.
        String inBody = "IN:" + cut.getId();
        PathEnumerator body = new PathEnumerator(bodyGraph, null, annotations,
                loopHypotheses(cut, name), scaleInvariants, inBody);
        body.enclosingLoops = new ArrayList<>(enclosingLoops);
        body.enclosingLoops.add(name);
        body.forEach(bodyPath -> {
            if (bodyPath.getKind() != VerificationCondition.Kind.MAIN) {
                // An annotation or a nested loop inside the body keeps its own obligation,
                // less the global invariant every path starts with - see loopHypotheses.
                conditions.add(withoutGlobalInvariant(bodyPath));
                return;
            }
            su.nsk.iae.reflex.term.Term afterIteration = new su.nsk.iae.reflex.term.Term.App("toLoop", List.of(
                    new su.nsk.iae.reflex.term.Term.Var(lastStateOf(bodyPath)),
                    new su.nsk.iae.reflex.term.Term.Quoted(name)));

            VerificationCondition preserved = withoutGlobalInvariant(bodyPath);
            preserved.setKind(VerificationCondition.Kind.LOOP_PRESERVED);
            preserved.setKey("LOOPSTEP" + bodyPath.getKey().substring(bodyPath.getKey().indexOf('|')));
            preserved.setNote("loop invariant preserved, " + describe(cut));
            preserved.setConclusion(translator().loopInvariantUpTo(name, entry, afterIteration));
            preserved.setFinalState(bodyPath.getFinalState());
            conditions.add(preserved);

            if (cut.getVariant() != null && annotations != null) {
                conditions.add(variantDecrease(cut, preserved, bodyStart, afterIteration));
            }
        });
        return conditions;
    }

    /**
     * A copy of a condition from inside a loop body without the global invariant its path
     * began with. Inside a body the boundaries below a state are the ends of iterations,
     * and the invariant was proved only at the ends of cycles, so it may not be assumed
     * there; its kind, note and conclusion are the caller's to set.
     */
    private static VerificationCondition withoutGlobalInvariant(VerificationCondition condition) {
        VerificationCondition copy = new VerificationCondition();
        copy.setKind(condition.getKind());
        copy.setKey(condition.getKey());
        copy.setNote(condition.getNote());
        copy.setConclusion(condition.getConclusion());
        copy.setFinalState(condition.getFinalState());
        for (int i = 0; i < condition.getStatements().size(); i++) {
            VcStatement statement = condition.getStatements().get(i);
            if (!(statement instanceof VcStatement.Invariant)) {
                copy.add(statement, condition.getOrigins().get(i));
            }
        }
        return copy;
    }

    /**
     * Half of what a {@code [variant: ...]} claims: wherever an iteration may start, the
     * measure is at or above zero. Nothing of the body is read, so there is one of these
     * per loop rather than one per path through it.
     *
     * <p>Together with {@link #variantDecrease} and the loop's entry and preservation
     * conditions, this is what an argument that the loop terminates rests on - and so what
     * lets a path past the loop rely on there being a state to continue from at all.
     */
    private VerificationCondition variantBound(CfgNode.LoopCut cut, String name) {
        su.nsk.iae.reflex.term.Term bodyStart = new su.nsk.iae.reflex.term.Term.Var("st0");

        VerificationCondition bounded = new VerificationCondition();
        bounded.setKind(VerificationCondition.Kind.LOOP_VARIANT_BOUND);
        bounded.setKey("LOOPBOUND|IN:" + cut.getId());
        bounded.setNote("loop variant stays at or above zero, " + describe(cut));
        loopHypotheses(cut, name).forEach(bounded::add);
        bounded.setConclusion(new su.nsk.iae.reflex.term.Term.Infix("\\<ge>",
                annotations.translateAt(cut.getVariant(), bodyStart, bodyStart),
                new su.nsk.iae.reflex.term.Term.Var("0")));
        bounded.setFinalState("st0");
        return bounded;
    }

    /**
     * What an iteration may assume where it starts: the invariant, up to the state the
     * body is numbered from, and the loop's condition, since an iteration only runs while
     * it holds.
     */
    private List<VcStatement> loopHypotheses(CfgNode.LoopCut cut, String name) {
        su.nsk.iae.reflex.term.Term entry = new su.nsk.iae.reflex.term.Term.Var(LOOP_ENTRY_STATE);
        su.nsk.iae.reflex.term.Term bodyStart = new su.nsk.iae.reflex.term.Term.Var("st0");
        List<VcStatement> hypotheses = new ArrayList<>();
        // The global invariant is not assumed here: it was proved at the ends of cycles,
        // and the boundaries this chain marks are the ends of iterations. What a body may
        // take from the program as a whole is the values of its constants.
        hypotheses.add(new VcStatement.Assumption("st0_constants",
                new su.nsk.iae.reflex.term.Term.App("constants", List.of(bodyStart))));
        hypotheses.add(new VcStatement.Assumption("st0_boundary",
                translator().loopBoundary(name, entry, bodyStart)));
        hypotheses.add(new VcStatement.Assumption("loop_invariant",
                translator().loopInvariantUpTo(name, entry, bodyStart)));
        if (cut.getCondition() != null) {
            hypotheses.add(new VcStatement.Condition("st0", cut.getCondition()));
        }
        return hypotheses;
    }

    /**
     * The other half: every iteration leaves the measure strictly smaller. It shares the
     * preservation condition's hypotheses, the body included, and compares the measure
     * where the iteration started with where it ended.
     */
    private VerificationCondition variantDecrease(
            CfgNode.LoopCut cut, VerificationCondition step,
            su.nsk.iae.reflex.term.Term bodyStart, su.nsk.iae.reflex.term.Term afterIteration) {

        VerificationCondition decreases = step.copy();
        decreases.setKind(VerificationCondition.Kind.LOOP_VARIANT_DECREASE);
        decreases.setKey("LOOPDECREASE" + step.getKey().substring(step.getKey().indexOf('|')));
        decreases.setNote("loop variant decreases, " + describe(cut));
        decreases.setConclusion(new su.nsk.iae.reflex.term.Term.Infix(">",
                annotations.translateAt(cut.getVariant(), bodyStart, bodyStart),
                annotations.translateAt(cut.getVariant(), afterIteration, afterIteration)));
        return decreases;
    }

    /**
     * Which loop a derived condition came from, for the note it carries. The name is
     * enough to find it: the theory declaring it says which loop it belongs to.
     */
    private static String describe(CfgNode.LoopCut cut) {
        return cut.getInvariant() != null
                ? cut.getInvariantName()
                : cut.getInvariantName() + ", which no invariant was written for";
    }

    /**
     * The translator to build terms with. A loop with no invariant needs one even when the
     * caller supplied none, since the placeholder is still a term; nothing of the program's
     * own annotations is read to build it.
     */
    private AnnTranslator translator() {
        if (annotations != null) {
            return annotations;
        }
        if (fallbackTranslator == null) {
            fallbackTranslator = new AnnTranslator(1);
        }
        return fallbackTranslator;
    }

    /** The last state a path actually reached, which its Final statement binds. */
    private static String lastStateOf(VerificationCondition condition) {
        for (VcStatement statement : condition.getStatements()) {
            if (statement instanceof VcStatement.Final last) {
                return last.source();
            }
        }
        return "st0";
    }

    private static IrExpr negated(IrExpr condition) {
        IrExpr result = new IrExpr.Unary(IrExpr.UnaryOp.NOT, IrCopier.copy(condition));
        result.setResultType(IrType.BOOL);
        return result;
    }

    /** Raised when a path reaches a construct VC generation does not support. */
    public static final class UnsupportedConstructException extends RuntimeException {
        private final transient CfgNode.Unsupported node;

        UnsupportedConstructException(CfgNode.Unsupported node) {
            super("This feature is not supported: " + node.getConstruct() + " - " + node.getDetail());
            this.node = node;
        }

        public CfgNode.Unsupported getNode() {
            return node;
        }
    }
}
