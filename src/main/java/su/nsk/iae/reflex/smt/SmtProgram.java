package su.nsk.iae.reflex.smt;

import su.nsk.iae.reflex.ir.IrDecl;
import su.nsk.iae.reflex.ir.IrProgram;
import su.nsk.iae.reflex.term.Term;
import su.nsk.iae.reflex.vc.IsabelleRenderer;
import su.nsk.iae.reflex.vc.VcStatement;
import su.nsk.iae.reflex.vc.VerificationCondition;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything a program's conditions are stated against, in SMT-LIB: ReflexBase.smt2, and
 * then the program's own theories - {@code ltime} on its clock, {@code constants},
 * {@code inv}, the loop invariants and the extra invariants - translated from the same terms
 * the Isabelle theories are printed from.
 *
 * <p>Built once per program; {@link #query} adds one condition to it.
 */
public final class SmtProgram {

    /** The lemma layers of mainOverview.tex that a query may include. */
    public enum Layer {
        /** The theory and the program's definitions only. */
        DEFINITIONS,
        /** And the base lemmas: facts of the state model proved in ReflexLemmas.thy. */
        BASE
    }

    /** A loop invariant: its name, and its formula over {@code t0} and {@code s}, or null. */
    public record LoopInvariant(String name, Term formula) {
    }

    /** An extra invariant: its name, and its formula over {@code s}. */
    public record ExtraInvariant(String name, Term formula) {
    }

    /** An invariant written on the program, a process or a state: its name, and its formula over {@code s}. */
    public record Requirement(String name, Term formula) {
    }

    private static final String BASE = resource("ReflexTheory/ReflexBase.smt2");
    private static final String LEMMAS = resource("ReflexTheory/ReflexLemmas.smt2");
    private static final String TEMPORAL = resource("ReflexTheory/ReflexTemporal.smt2");
    private static final String TEMPORAL_LEMMAS = resource("ReflexTheory/ReflexTemporalLemmas.smt2");

    private final long clock;
    private final boolean temporal;
    private final String definitions;
    private final String programLemmas;
    private final List<String> declarations;
    private final List<String> axioms;
    private final Map<String, String> axiomOwners;
    private final Map<String, Integer> predicates;
    private final int choicesUsed;
    /**
     * The conjuncts of {@code inv}, each a definition of its own under the name the Isabelle
     * theories give it, so a goal can be one of them and keeps its name when another
     * requirement is added.
     */
    private final List<String> invariantParts = new ArrayList<>();
    /** The extra invariants inv conjoins, then those making up the combined one, by their names. */
    private final List<String> highExtraNames = new ArrayList<>();
    private final List<String> selectedExtraNames = new ArrayList<>();
    private final String combinedName;
    /** For each extra invariant, how its symbol is found in a command: as a whole symbol. */
    private final Map<String, java.util.regex.Pattern> extraMentions = new LinkedHashMap<>();
    /**
     * A hypothesis that only applies one of the program's invariant predicates to a state -
     * a conjunct of inv, an extra invariant - which the core index leaves out.
     */
    private java.util.regex.Pattern invariantHypothesis;

    /**
     * @param globalInvariants the conjuncts of {@code inv} besides {@code constants}, over
     *                         {@code s}: the invariants written on the program, its processes
     *                         and their states
     * @param highExtras       the extra invariants {@code inv} also conjoins
     * @param selectedExtras   the mid and low ones, which make up {@code combinedName}
     */
    public SmtProgram(IrProgram program, long clock, List<Requirement> globalInvariants,
                      List<LoopInvariant> loopInvariants, List<ExtraInvariant> highExtras,
                      List<ExtraInvariant> selectedExtras, String combinedName) {
        this(program, clock, globalInvariants, loopInvariants, highExtras, selectedExtras, combinedName, false);
    }

    /**
     * @param temporal whether the annotations were translated with their temporal operators
     *                 applied, so ReflexTemporal.smt2 - and in the base layer its step lemmas -
     *                 is part of every query
     */
    public SmtProgram(IrProgram program, long clock, List<Requirement> globalInvariants,
                      List<LoopInvariant> loopInvariants, List<ExtraInvariant> highExtras,
                      List<ExtraInvariant> selectedExtras, String combinedName, boolean temporal) {
        this.clock = clock;
        this.temporal = temporal;
        this.predicates = new LinkedHashMap<>();
        loopInvariants.forEach(loop -> predicates.put(loop.name(), 2));
        highExtras.forEach(extra -> predicates.put(extra.name(), 1));
        selectedExtras.forEach(extra -> predicates.put(extra.name(), 1));
        predicates.put(combinedName, 1);
        this.combinedName = combinedName;
        highExtras.forEach(extra -> highExtraNames.add(extra.name()));
        selectedExtras.forEach(extra -> selectedExtraNames.add(extra.name()));
        for (String name : allExtraNames()) {
            extraMentions.put(name, mention(SmtRenderer.symbol(name)));
        }

        // One renderer per definition, so the functions a definition introduces - a choice, a
        // lambda - are named after it and numbered within it: a requirement added renames
        // nothing in the others, and the queries that do not reach it read as they did.
        Renderers renderers = new Renderers(predicates);
        StringBuilder body = new StringBuilder();
        body.append(constants(program, renderers.forDefinition("constants")));
        for (LoopInvariant loop : loopInvariants) {
            body.append(loopInvariant(loop, renderers.forDefinition(loop.name())));
        }
        List<ExtraInvariant> extras = new ArrayList<>(highExtras);
        extras.addAll(selectedExtras);
        for (ExtraInvariant extra : extras) {
            body.append("(define-fun ").append(SmtRenderer.symbol(extra.name())).append(" ((s State)) Bool ")
                    .append(overState(renderers.forDefinition(extra.name()), extra.formula())).append(")\n");
        }
        List<String> combined = new ArrayList<>();
        selectedExtras.forEach(extra -> combined.add("(" + SmtRenderer.symbol(extra.name()) + " s)"));
        body.append("(define-fun ").append(SmtRenderer.symbol(combinedName)).append(" ((s State)) Bool ")
                .append(and(combined)).append(")\n");

        invariantParts.add("constants");
        for (Requirement requirement : globalInvariants) {
            String part = SmtRenderer.symbol(requirement.name());
            body.append("(define-fun ").append(part).append(" ((s State)) Bool ")
                    .append(overState(renderers.forDefinition(requirement.name()), requirement.formula())).append(")\n");
            invariantParts.add(part);
        }
        highExtras.forEach(extra -> invariantParts.add(SmtRenderer.symbol(extra.name())));
        List<String> named = new ArrayList<>();
        for (String part : invariantParts) {
            named.add("(" + part + " s)");
        }
        body.append("(define-fun inv ((s State)) Bool ").append(and(named)).append(")\n");
        List<String> predicatesStated = new ArrayList<>(invariantParts);
        selectedExtras.forEach(extra -> predicatesStated.add(SmtRenderer.symbol(extra.name())));
        predicatesStated.add(SmtRenderer.symbol(combinedName));
        StringBuilder alternatives = new StringBuilder();
        for (String predicate : predicatesStated) {
            alternatives.append(alternatives.length() == 0 ? "" : "|").append(java.util.regex.Pattern.quote(predicate));
        }
        this.invariantHypothesis = java.util.regex.Pattern.compile(
                "^\\(assert \\(! \\((?:" + alternatives + ") [^ ()]+\\) :named h_[A-Za-z0-9_]+\\)\\)$");

        this.definitions = canonicalLines(body.toString());
        this.declarations = renderers.declarations();
        this.axioms = new ArrayList<>();
        Map<String, String> owners = new LinkedHashMap<>();
        renderers.axiomOwners().forEach((axiom, owner) -> {
            String canonical = canonicalLine(axiom);
            axioms.add(canonical);
            owners.put(canonical, owner);
        });
        this.axiomOwners = Map.copyOf(owners);
        this.choicesUsed = 0;
        this.programLemmas = "; ltime counts the clock from zero: it is a nat, and ltime_mult of the program theory\n"
                + "(assert (forall ((s State) (p String)) (! (and (>= (ltime s p) 0) (= (mod (ltime s p) "
                + clock + ") 0)) :pattern ((ltime s p)))))\n";
    }

    /** Every extra invariant: those inv conjoins, then the mid and low ones. */
    public List<String> allExtraNames() {
        List<String> all = new ArrayList<>(highExtraNames);
        all.addAll(selectedExtraNames);
        return all;
    }

    /** Whether an extra invariant is conjoined into inv - a high one - rather than into the combined one. */
    public boolean isInInv(String extra) {
        return highExtraNames.contains(extra);
    }

    /** A symbol as a whole, not as part of a longer one. */
    private static java.util.regex.Pattern mention(String symbol) {
        return java.util.regex.Pattern.compile("(?<![A-Za-z0-9_.'|])" + java.util.regex.Pattern.quote(symbol)
                + "(?![A-Za-z0-9_.'|])");
    }

    private static final java.util.regex.Pattern INV = mention("inv");

    /**
     * The extra invariants a text states: those it names, all the mid and low ones where it
     * names the combined one, and all the high ones where it names inv whole.
     */
    private java.util.Set<String> extrasMentioned(String text) {
        java.util.Set<String> named = new java.util.HashSet<>();
        extraMentions.forEach((name, pattern) -> {
            if (pattern.matcher(text).find()) {
                named.add(name);
            }
        });
        if (mention(SmtRenderer.symbol(combinedName)).matcher(text).find()) {
            named.addAll(selectedExtraNames);
        }
        if (INV.matcher(text).find()) {
            named.addAll(highExtraNames);
        }
        java.util.Set<String> ordered = new java.util.LinkedHashSet<>();
        for (String name : allExtraNames()) {
            if (named.contains(name)) {
                ordered.add(name);
            }
        }
        return ordered;
    }

    /**
     * The renderers of the program's definitions, one each, and what they declare between
     * them - a program function two definitions use is declared once.
     */
    private static final class Renderers {
        private final Map<String, Integer> predicates;
        private final List<SmtRenderer> all = new ArrayList<>();

        Renderers(Map<String, Integer> predicates) {
            this.predicates = predicates;
        }

        SmtRenderer forDefinition(String name) {
            SmtRenderer renderer = new SmtRenderer(predicates, 0, name.replaceAll("[^A-Za-z0-9_]", "_") + "_");
            all.add(renderer);
            return renderer;
        }

        List<String> declarations() {
            java.util.Set<String> declared = new java.util.LinkedHashSet<>();
            all.forEach(renderer -> declared.addAll(renderer.declarations()));
            return List.copyOf(declared);
        }

        /** Every axiom, in order, with the function it defines. */
        Map<String, String> axiomOwners() {
            Map<String, String> owners = new LinkedHashMap<>();
            for (SmtRenderer renderer : all) {
                for (String axiom : renderer.axioms()) {
                    owners.putIfAbsent(axiom, renderer.axiomOwners().get(axiom));
                }
            }
            return owners;
        }
    }

    /**
     * Each line of a text with the states the annotation translator binds renumbered from
     * one. Those names come from a counter running across the whole program, and every one
     * is bound within the command it is in, so renaming them changes nothing a solver reads
     * but the text - which is what a query's hash is of.
     */
    private static String canonicalLines(String text) {
        StringBuilder lines = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            lines.append(canonicalLine(line)).append('\n');
        }
        return lines.substring(0, lines.length() - 1);
    }

    private static String canonicalLine(String line) {
        return su.nsk.iae.reflex.incremental.Canonical.withCanonicalBoundNames(line);
    }

    /**
     * A condition translated once and asked about in parts.
     *
     * <p>What it shows is split at its top-level conjunctions - for a cycle, at the conjuncts
     * of {@code inv} - and each part is a query of its own, as {@code intro conjI} splits
     * the goal in Isabelle. The condition holds when every part does. Asked all at once the
     * solver has to refute a disjunction of quantified negations, which it does far worse
     * than each of them alone.
     */
    public final class Prepared {
        private final String body;
        /** The declarations and axioms of the condition's own names, ahead of its assertions. */
        private final String preamble;
        /** One named assertion per hypothesis, in order. */
        private final List<String> commands;
        private final List<String> goals;
        private final List<String> labels;
        private final Context context;
        /** The assignments among the commands, which slicing may generalise. */
        private List<Write> writes = List.of();

        private Prepared(String preamble, List<String> commands, List<String> goals, List<String> labels) {
            StringBuilder body = new StringBuilder(preamble);
            commands.forEach(command -> body.append(command).append('\n'));
            this.body = body.toString();
            this.preamble = preamble;
            this.commands = commands;
            this.goals = goals;
            this.labels = labels;
            this.context = context(this.body + String.join("\n", goals));
        }

        public int goalCount() {
            return goals.size();
        }

        /**
         * What is particular to this program and condition: the program's definitions - inv,
         * the loop and extra invariants - and the condition's assumptions and goals, without
         * the theory every program shares.
         */
        public String conditionText() {
            return context.text() + body + String.join("\n", goals);
        }

        /** What a part says, for the report: the conjunct of inv, or the formula's position. */
        public String label(int goal) {
            return labels.get(goal);
        }

        /** The extra invariants the hypotheses of this condition state, every one of them. */
        public List<String> extrasAssumed() {
            return List.copyOf(extrasMentioned(String.join("\n", commands)));
        }

        /** The extra invariants the named hypotheses state - those of an unsat core, say. */
        public List<String> extrasIn(List<String> hypotheses) {
            java.util.Set<String> wanted = new java.util.HashSet<>(hypotheses);
            StringBuilder stated = new StringBuilder();
            for (String command : commands) {
                java.util.regex.Matcher name = NAMED.matcher(command);
                if (name.find() && wanted.contains(name.group(1))) {
                    stated.append(command).append('\n');
                }
            }
            return List.copyOf(extrasMentioned(stated.toString()));
        }

        /** The extra invariants a part's goal states: the one it is, for a conjunct of inv. */
        public List<String> extrasInGoal(int goal) {
            return List.copyOf(extrasMentioned(goals.get(goal)));
        }

        /** The script asking whether a part can fail. Unsat means it holds. */
        public String script(Layer layer, int goal) {
            return fullQuery(layer, goal).script();
        }

        Query fullQuery(Layer layer, int goal) {
            return new Query(layer, goals.get(goal), preamble, commands, context);
        }

        /**
         * The script of a part with every assignment outside the part's cone of influence
         * generalised: the value written replaced by a fresh constant, about which nothing is
         * known (section 4.5 of incremental-vcgen-spec.md, generalising rather than removing).
         * Null when every assignment is in the cone.
         *
         * <p>Sound whatever the cone: the condition itself is the generalised one with each
         * fresh constant taken to be the value written, so where the generalised one holds,
         * the condition does. Removing the assignments instead would not be: the state is a
         * history, and a write that changes no value read still changes the state it makes.
         *
         * <p>The cone is every variable the part's goal reads, every variable a hypothesis
         * past the start reads, and, until nothing more is added, every variable read by an
         * assignment to one of those - read anywhere, at any state, since the goal speaks of
         * the history. The global invariant at the start is left out of it: it speaks of the
         * state before any assignment, so no assignment bears on it. An edit to what such an
         * assignment writes then leaves the part's query as it was.
         */
        public String slicedScript(Layer layer, int goal) {
            Query query = slicedQuery(layer, goal);
            return query == null ? null : query.script();
        }

        Query slicedQuery(Layer layer, int goal) {
            return slices.computeIfAbsent(new SliceKey(layer, goal), key -> buildSlice(key.layer(), key.goal())).query();
        }

        private record SliceKey(Layer layer, int goal) { }
        private record Slice(Query query, String refusal) { }
        private final java.util.concurrent.ConcurrentMap<SliceKey, Slice> slices = new java.util.concurrent.ConcurrentHashMap<>();

        /** Null means no refusal (including the ordinary case with no writes to generalise). */
        public String slicingRefusal(Layer layer, int goal) {
            slicedQuery(layer, goal);
            return slices.get(new SliceKey(layer, goal)).refusal();
        }

        private Slice buildSlice(Layer layer, int goal) {
            java.util.Set<Integer> writeIndices = new java.util.HashSet<>();
            writes.forEach(w -> writeIndices.add(w.index()));
            StringBuilder seed = new StringBuilder(goals.get(goal)).append('\n');
            for (int i = 0; i < commands.size(); i++) {
                if (!writeIndices.contains(i) && !onlyAtStart(commands.get(i))) {
                    seed.append(commands.get(i)).append('\n');
                }
            }
            java.util.Set<String> cone = literals(seed + context(seed.toString()).text());
            boolean grew = true;
            while (grew) {
                grew = false;
                for (Write write : writes) {
                    if (cone.contains(write.variable()) && cone.addAll(literals(write.value()
                            + context(write.value()).text()))) {
                        grew = true;
                    }
                }
            }
            List<String> sliced = new ArrayList<>(commands);
            List<Write> selected = new ArrayList<>();
            for (Write write : writes) {
                if (!cone.contains(write.variable())) selected.add(write);
            }
            if (selected.isEmpty()) return new Slice(null, null);
            try {
                // Remove the RHS before selecting reachable definitions. Nil is an existing Val
                // constructor, not a new symbol that could pull an unrelated definition back in.
                for (Write write : selected)
                    sliced.set(write.index(), SmtFreshNames.replaceValue(commands.get(write.index()), "Nil"));
                String formula = goals.get(goal);
                String erased = preamble + String.join("\n", sliced) + "\n" + goalAssertion(formula);
                Context available = context(erased);
                String skeleton = prelude(layer, available) + erased + CHECK_WITH_MODEL;
                List<String> names = SmtFreshNames.allocate(skeleton, selected.stream().map(Write::fresh).toList());
                StringBuilder fresh = new StringBuilder();
                for (int i = 0; i < selected.size(); i++) {
                    Write write = selected.get(i);
                    sliced.set(write.index(), SmtFreshNames.replaceValue(commands.get(write.index()), names.get(i)));
                    fresh.append("(declare-const ").append(names.get(i)).append(" Val)\n");
                }
                Query query = new Query(layer, formula, preamble + fresh, List.copyOf(sliced), available);
                SmtFreshNames.validate(skeleton, query.script(), names);
                return new Slice(query, null);
            } catch (IllegalArgumentException failure) {
                String reason = "SMT generalisation refused: " + failure.getMessage() + "; using full query.";
                System.err.println(reason);
                return new Slice(null, reason);
            }
        }

        /**
         * The script as it is sent when the hypotheses a proof used are wanted too: the same
         * assertions, the solver asked to track them, and asked for them once unsat.
         */
        public String scriptWithCore(Layer layer, int goal) {
            return fullQuery(layer, goal).scriptWithCore();
        }

        /**
         * What identifies a part apart from the invariants it starts from: the goal, the
         * condition's own declarations, and every hypothesis but those stating one of the
         * program's invariants of a state - the conjuncts of {@code inv} at the start, the
         * extra invariants assumed beside it. Changing a requirement, or which extra
         * invariants there are, leaves it as it was, which is where an earlier proof that did
         * not use them is looked for. The index only finds candidates: a core is reused only
         * where its script is the kept one, byte for byte.
         */
        public String coreIndex(Layer layer, int goal) {
            return fullQuery(layer, goal).coreIndex();
        }

        /**
         * The script of a part with only the named hypotheses given - those an unsat core
         * listed - and the definitions they reach. Null when the condition has no hypothesis of
         * one of those names. Every assertion of it is one of {@link #script}'s, so where it
         * is unsat, so is the whole.
         */
        public String coreScript(Layer layer, int goal, List<String> names) {
            return fullQuery(layer, goal).coreScript(names);
        }
    }

    private static final String CHECK_WITH_MODEL = "(check-sat)\n(get-model)\n";

    private static String goalAssertion(String goal) {
        return "(assert (! (not " + goal + ") :named goal))\n";
    }

    /** One part's full or generalized query at a particular layer. */
    final class Query {
        private final Layer layer;
        private final String goal;
        private final String preamble;
        private final List<String> hypotheses;
        private final Context available;
        private volatile String script;

        private Query(Layer layer, String goal, String preamble, List<String> hypotheses, Context available) {
            this.layer = layer;
            this.goal = goal;
            this.preamble = preamble;
            this.hypotheses = hypotheses;
            this.available = available;
        }

        String script() {
            String rendered = script;
            if (rendered == null) {
                rendered = prelude(layer, available) + preamble + String.join("\n", hypotheses)
                        + (hypotheses.isEmpty() ? "" : "\n") + goalAssertion(goal) + CHECK_WITH_MODEL;
                script = rendered;
            }
            return rendered;
        }

        String scriptWithCore() {
            return withCore(script());
        }

        String coreIndex() {
            StringBuilder index = new StringBuilder(layer.name()).append('\n').append(goal).append('\n')
                    .append(preamble);
            for (String hypothesis : hypotheses) {
                if (!hypothesis.contains(":named h_base_inv_") && !invariantHypothesis.matcher(hypothesis).matches()) {
                    index.append(hypothesis).append('\n');
                }
            }
            return index.toString();
        }

        String coreScript(List<String> names) {
            List<String> kept = new ArrayList<>();
            java.util.Set<String> wanted = new java.util.HashSet<>(names);
            for (String hypothesis : hypotheses) {
                java.util.regex.Matcher name = NAMED.matcher(hypothesis);
                if (name.find() && wanted.remove(name.group(1))) {
                    kept.add(hypothesis);
                }
            }
            if (!wanted.isEmpty()) {
                return null;
            }
            String assertion = goalAssertion(goal);
            // Fresh names were allocated against the original prelude. Restricting reachability to
            // its definitions prevents a fresh name from bringing an erased definition back in.
            Context reached = context(preamble + String.join("\n", kept) + "\n" + assertion,
                    available.declarations(), available.definitions(), available.axioms());
            StringBuilder script = new StringBuilder(prelude(layer, reached)).append(preamble);
            kept.forEach(hypothesis -> script.append(hypothesis).append('\n'));
            return script.append(assertion).append("(check-sat)\n").toString();
        }
    }

    /**
     * An assignment of a condition: where it is among the commands, the variable it writes
     * as SMT-LIB writes the name, the value it writes, and the preferred fresh name.
     */
    private record Write(int index, String variable, String value, String fresh) {
    }

    private static final java.util.regex.Pattern LITERAL = java.util.regex.Pattern.compile("\"(?:[^\"]|\"\")*\"");
    private static final java.util.regex.Pattern STATE_NAME = java.util.regex.Pattern.compile("\\b(st\\d+|st_final|t0)\\b");

    /** The string literals of a text, quotes included: the variable names it reads, and more. */
    private static java.util.Set<String> literals(String text) {
        java.util.Set<String> found = new java.util.HashSet<>();
        java.util.regex.Matcher matcher = LITERAL.matcher(text);
        while (matcher.find()) {
            found.add(matcher.group());
        }
        return found;
    }

    /** Whether a command speaks of the starting state alone. */
    private static boolean onlyAtStart(String command) {
        java.util.regex.Matcher matcher = STATE_NAME.matcher(command);
        boolean any = false;
        while (matcher.find()) {
            if (!matcher.group(1).equals("st0")) {
                return false;
            }
            any = true;
        }
        return any;
    }

    /** A script made to report the named assertions its unsat answer rests on. */
    static String withCore(String script) {
        String cored = script.replaceFirst("\\(set-option :produce-models true\\)\n",
                "(set-option :produce-models true)\n(set-option :produce-unsat-cores true)\n");
        return cored.replace("(check-sat)\n", "(check-sat)\n(get-unsat-core)\n");
    }

    /**
     * The hypothesis names in a solver's answer to {@code (get-unsat-core)} - a list of
     * names in parentheses - without the goal's.
     */
    public static List<String> coreNames(String detail) {
        // The core is the first parenthesised list that is neither an error nor a model, and
        // the solver may spread it over several lines.
        int at = 0;
        while ((at = detail.indexOf('(', at)) >= 0) {
            String rest = detail.substring(at + 1).stripLeading();
            if (rest.startsWith("error") || rest.startsWith("model") || rest.startsWith("define-fun")) {
                at++;
                continue;
            }
            int close = detail.indexOf(')', at);
            if (close < 0) {
                return null;
            }
            List<String> names = new ArrayList<>();
            for (String name : detail.substring(at + 1, close).trim().split("\\s+")) {
                if (name.startsWith("h_")) {
                    names.add(name);
                } else if (!name.isEmpty() && !name.equals("goal")) {
                    // Not a list of assertion names after all.
                    return null;
                }
            }
            return names;
        }
        return null;
    }

    /**
     * Translates a condition: its assumptions, and the parts of what it shows.
     *
     * @throws SmtRenderer.Untranslatable when something in it has no SMT reading
     */
    public Prepared prepare(VerificationCondition condition) {
        SmtRenderer renderer = new SmtRenderer(predicates, choicesUsed);
        Map<String, SmtRenderer.Sort> declared = new LinkedHashMap<>();
        // Every name a statement introduces first, so the terms rendered after know them.
        for (VcStatement statement : condition.getStatements()) {
            introduced(statement).forEach((name, sort) -> {
                declared.putIfAbsent(name, sort);
                renderer.declareFree(name, sort);
            });
        }
        declared.putIfAbsent(IsabelleRenderer.FINAL_STATE, SmtRenderer.Sort.STATE);
        renderer.declareFree(IsabelleRenderer.FINAL_STATE, SmtRenderer.Sort.STATE);

        List<String> commands = new ArrayList<>();
        List<Write> writes = new ArrayList<>();
        int counter = 0;
        for (VcStatement statement : condition.getStatements()) {
            if (statement instanceof VcStatement.Invariant s) {
                // One assertion per conjunct of inv rather than inv itself - the same claim,
                // as Isabelle's elim conjE has it - so an unsat core can say which
                // requirements a proof used, and a proof that used none of those changed
                // survives the change.
                for (String part : invariantParts) {
                    commands.add(assertion("base_inv_" + part, "(" + part + " " + s.state() + ")"));
                }
                commands.add(assertion(s.state() + "_boundary", "(toEnvP " + s.state() + ")"));
            } else if (statement instanceof VcStatement.Assumption s) {
                commands.add(assertion(s.label(), renderer.formula(s.formula())));
            } else if (statement instanceof VcStatement.OpaqueState s) {
                commands.add(assertion(s.target(), "(and (or (= " + s.target() + " " + s.source()
                        + ") (toLoopP " + SmtRenderer.string(s.loop()) + " " + s.target() + ")) (substate "
                        + s.source() + " " + s.target() + "))"));
            } else if (statement instanceof VcStatement.EmptyState s) {
                commands.add(assertion(s.target(), "(= " + s.target() + " emptyState)"));
            } else if (statement instanceof VcStatement.ProcessInState s) {
                commands.add(assertion(s.state() + "_state", "(= (getPstate " + s.state() + " "
                        + SmtRenderer.string(s.process()) + ") " + SmtRenderer.string(s.pstate()) + ")"));
            } else if (statement instanceof VcStatement.Condition s) {
                commands.add(assertion(s.state() + "_condition_" + counter++,
                        renderer.expression(s.expr(), SmtRenderer.symbol(s.state()))));
            } else if (statement instanceof VcStatement.Assign s) {
                String value = renderer.value(s.value(), s.variable().getResultType(), s.source());
                String write = "(setVarVal " + s.source() + " " + SmtRenderer.string(s.variable().getName()) + " "
                        + renderer.accessPathOf(s.variable(), s.source()) + " ";
                String fresh = "gen_" + s.target();
                writes.add(new Write(commands.size(), SmtRenderer.string(s.variable().getName()),
                        value, fresh));
                commands.add(assertion(s.target(), "(= " + s.target() + " " + write + value + "))"));
            } else if (statement instanceof VcStatement.InputChoice s) {
                if (SmtRenderer.sortOf(s.type()) == SmtRenderer.Sort.NAT) {
                    commands.add(assertion(s.variable() + "_nat",
                            "(>= " + SmtRenderer.symbol(s.variable()) + " 0)"));
                }
                commands.add(assertion(s.target(), "(= " + s.target() + " (setVarVal " + s.source() + " "
                        + SmtRenderer.string(s.variable()) + " pnil (" + SmtRenderer.constructor(s.type())
                        + " " + SmtRenderer.symbol(s.variable()) + ")))"));
            } else if (statement instanceof VcStatement.SetProcessState s) {
                commands.add(assertion(s.target(), "(= " + s.target() + " (setPstate " + s.source() + " "
                        + SmtRenderer.string(s.process()) + " " + SmtRenderer.string(s.pstate()) + "))"));
            } else if (statement instanceof VcStatement.ResetTimer s) {
                commands.add(assertion(s.target(), "(= " + s.target() + " (reset " + s.source() + " "
                        + SmtRenderer.string(s.process()) + "))"));
            } else if (statement instanceof VcStatement.ToEnv s) {
                commands.add(assertion(s.target(), "(= " + s.target() + " (toEnv " + s.source() + "))"));
            } else if (statement instanceof VcStatement.Final s) {
                commands.add(assertion(s.target(), "(= " + s.target() + " " + s.source() + ")"));
            } else if (statement instanceof VcStatement.TimeoutCheck s) {
                String comparison = s.exceeded() ? ">=" : "<";
                commands.add(assertion(s.state() + "_timeout_" + counter++, "(" + comparison + " (ltime "
                        + s.state() + " " + SmtRenderer.string(s.process()) + ") "
                        + renderer.duration(s.duration(), IsabelleRenderer.FINAL_STATE) + ")"));
            } else {
                throw new SmtRenderer.Untranslatable(
                        "no SMT reading of " + statement.getClass().getSimpleName());
            }
        }

        Term conclusion = condition.getConclusion();
        List<String> goals = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        if (conclusion == null) {
            String at = SmtRenderer.symbol(condition.getFinalState());
            for (String part : invariantParts) {
                goals.add("(" + part + " " + at + ")");
                labels.add(part);
            }
        } else {
            List<Term> parts = new ArrayList<>();
            conjuncts(conclusion, parts);
            for (int i = 0; i < parts.size(); i++) {
                goals.add(renderer.formula(parts.get(i)));
                labels.add("conjunct " + i);
            }
        }

        StringBuilder script = new StringBuilder();
        for (String name : renderer.undeclaredNames()) {
            if (!declared.containsKey(name)) {
                // A free name no statement introduced: a loop's entry state, most often.
                SmtRenderer.Sort sort = freeSort(name, condition, renderer);
                script.append("(declare-const ").append(SmtRenderer.symbol(name)).append(" ")
                        .append(SmtRenderer.smtSort(sort)).append(")\n");
                if (sort == SmtRenderer.Sort.NAT) {
                    script.append("(assert (>= ").append(SmtRenderer.symbol(name)).append(" 0))\n");
                }
            }
        }
        for (Map.Entry<String, SmtRenderer.Sort> entry : declared.entrySet()) {
            script.append("(declare-const ").append(SmtRenderer.symbol(entry.getKey())).append(" ")
                    .append(SmtRenderer.smtSort(entry.getValue())).append(")\n");
        }
        renderer.declarations().forEach(d -> script.append(d).append('\n'));
        renderer.axioms().forEach(a -> script.append(a).append('\n'));
        List<String> named = new ArrayList<>();
        uniquelyNamed(commands).forEach(command -> named.add(canonicalLine(command)));
        List<String> parts = new ArrayList<>();
        goals.forEach(goal -> parts.add(canonicalLine(goal)));
        Prepared prepared = new Prepared(canonicalLines(script.toString()), named, parts, labels);
        List<Write> canonical = new ArrayList<>();
        writes.forEach(w -> canonical.add(new Write(w.index(), w.variable(), canonicalLine(w.value()), w.fresh())));
        prepared.writes = List.copyOf(canonical);
        return prepared;
    }

    /**
     * The program's definitions a condition reaches - those it names, and those they name in
     * turn - and whether any of them, or the condition, uses a temporal operator. The rest is
     * left out of its queries: what is never mentioned cannot help, and the solver pays for
     * every quantified axiom it is given, enumerative instantiation most of all.
     */
    private record Context(List<String> declarations, List<String> definitions, List<String> axioms,
                           boolean temporal) {
        String text() {
            return String.join("\n", declarations) + String.join("\n", definitions) + String.join("\n", axioms);
        }
    }

    private static final java.util.regex.Pattern SYMBOL = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final java.util.Set<String> TEMPORAL_SYMBOLS = java.util.Set.of("Previously", "Next", "Once",
            "During", "On", "Cooldown", "Within", "WithinSince", "PrevState", "PastState", "Always",
            "holds1", "holds2", "Env", "Loop", "Pred1", "Pred2");
    private static final java.util.regex.Pattern DEFINED = java.util.regex.Pattern.compile("^\\((?:define-fun|declare-fun) (\\S+)");

    private Context context(String seed) {
        return context(seed, declarations, definitions.lines().filter(l -> !l.isBlank()).toList(), axioms);
    }

    private Context context(String seed, List<String> declarations, List<String> definitionLines, List<String> axioms) {
        // What each program-level name stands for: its definition or declaration, and axioms.
        Map<String, List<String>> texts = new LinkedHashMap<>();
        for (String line : declarations) {
            texts.computeIfAbsent(definedName(line), k -> new ArrayList<>()).add(line);
        }
        for (String line : definitionLines) {
            texts.computeIfAbsent(definedName(line), k -> new ArrayList<>()).add(line);
        }
        for (String axiom : axioms) {
            texts.computeIfAbsent(axiomOwners.getOrDefault(axiom, ""), k -> new ArrayList<>()).add(axiom);
        }
        java.util.Set<String> reached = new java.util.HashSet<>();
        java.util.Deque<String> pending = new java.util.ArrayDeque<>(symbols(seed));
        boolean usesTemporal = false;
        while (!pending.isEmpty()) {
            String name = pending.pop();
            if (TEMPORAL_SYMBOLS.contains(name)) {
                usesTemporal = true;
            }
            if (!texts.containsKey(name) || !reached.add(name)) {
                continue;
            }
            texts.get(name).forEach(text -> pending.addAll(symbols(text)));
        }
        List<String> keptDeclarations = declarations.stream().filter(l -> reached.contains(definedName(l))).toList();
        List<String> keptDefinitions = definitionLines.stream().filter(l -> reached.contains(definedName(l))).toList();
        List<String> keptAxioms = axioms.stream().filter(a -> reached.contains(axiomOwners.getOrDefault(a, ""))).toList();
        return new Context(keptDeclarations, keptDefinitions, keptAxioms, temporal && usesTemporal);
    }

    private static String definedName(String line) {
        java.util.regex.Matcher matcher = DEFINED.matcher(line);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static List<String> symbols(String text) {
        List<String> found = new ArrayList<>();
        java.util.regex.Matcher matcher = SYMBOL.matcher(text);
        while (matcher.find()) {
            found.add(matcher.group());
        }
        return found;
    }

    /** The whole condition as one query, every part at once. */
    public String query(VerificationCondition condition, Layer layer) {
        Prepared prepared = prepare(condition);
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < prepared.goals.size(); i++) {
            all.append(' ').append(prepared.goals.get(i));
        }
        String goal = prepared.goals.size() == 1 ? prepared.goals.get(0) : "(and" + all + ")";
        return prelude(layer, prepared.context) + prepared.body + "(assert (! (not " + goal + ") :named goal))\n(check-sat)\n";
    }

    private static void conjuncts(Term term, List<Term> parts) {
        if (term instanceof Term.Infix infix && infix.operator().equals("\\<and>")) {
            conjuncts(infix.left(), parts);
            conjuncts(infix.right(), parts);
        } else {
            parts.add(term);
        }
    }

    /** The names a statement brings into a condition, with their sorts. */
    private static Map<String, SmtRenderer.Sort> introduced(VcStatement statement) {
        Map<String, SmtRenderer.Sort> names = new LinkedHashMap<>();
        SmtRenderer.Sort state = SmtRenderer.Sort.STATE;
        if (statement instanceof VcStatement.Invariant s) {
            names.put(s.state(), state);
        } else if (statement instanceof VcStatement.OpaqueState s) {
            names.put(s.source(), state);
            names.put(s.target(), state);
        } else if (statement instanceof VcStatement.EmptyState s) {
            names.put(s.target(), state);
        } else if (statement instanceof VcStatement.ProcessInState s) {
            names.put(s.state(), state);
        } else if (statement instanceof VcStatement.Condition s) {
            names.put(s.state(), state);
        } else if (statement instanceof VcStatement.Assign s) {
            names.put(s.source(), state);
            names.put(s.target(), state);
        } else if (statement instanceof VcStatement.InputChoice s) {
            names.put(s.source(), state);
            names.put(s.target(), state);
            names.put(s.variable(), SmtRenderer.sortOf(s.type()));
        } else if (statement instanceof VcStatement.SetProcessState s) {
            names.put(s.source(), state);
            names.put(s.target(), state);
        } else if (statement instanceof VcStatement.ResetTimer s) {
            names.put(s.source(), state);
            names.put(s.target(), state);
        } else if (statement instanceof VcStatement.ToEnv s) {
            names.put(s.source(), state);
            names.put(s.target(), state);
        } else if (statement instanceof VcStatement.Final s) {
            names.put(s.source(), state);
            names.put(s.target(), state);
        } else if (statement instanceof VcStatement.TimeoutCheck s) {
            names.put(s.state(), state);
        }
        return names;
    }

    /** The theory, the lemmas the layer asks for, and the program's definitions a condition reaches. */
    private String prelude(Layer layer, Context context) {
        StringBuilder prelude = new StringBuilder();
        prelude.append("(set-option :produce-models true)\n");
        prelude.append("(set-logic ALL)\n");
        prelude.append(BASE).append('\n');
        if (context.temporal()) {
            prelude.append(TEMPORAL).append('\n');
        }
        prelude.append(ltime());
        context.declarations().forEach(d -> prelude.append(d).append('\n'));
        context.definitions().forEach(d -> prelude.append(d).append('\n'));
        context.axioms().forEach(a -> prelude.append(a).append('\n'));
        if (layer == Layer.BASE) {
            prelude.append(LEMMAS).append('\n');
            prelude.append(programLemmas);
            if (context.temporal()) {
                prelude.append(TEMPORAL_LEMMAS).append('\n');
            }
        }
        return prelude.toString();
    }

    private String ltime() {
        // One equation per constructor, as for the functions of ReflexBase.smt2.
        return "(declare-fun ltime (State String) Int)\n"
                + "(assert (forall ((s State) (k String) (p String)) (! (= (ltime (toLoop s k) p) (ltime s p)) :pattern ((ltime (toLoop s k) p)))))\n"
                + "(assert (forall ((p String)) (! (= (ltime emptyState p) 0) :pattern ((ltime emptyState p)))))\n"
                + "(assert (forall ((s State) (v String) (w Val) (p String))\n"
                + "  (! (= (ltime (setVar s v w) p) (ltime s p)) :pattern ((ltime (setVar s v w) p)))))\n"
                + "(assert (forall ((s State) (p String))\n"
                + "  (! (= (ltime (toEnv s) p) (+ (ltime s p) " + clock + ")) :pattern ((ltime (toEnv s) p)))))\n"
                + "(assert (forall ((s State) (q String) (r String) (p String))\n"
                + "  (! (= (ltime (setPstate s q r) p) (ite (= p q) 0 (ltime s p)))"
                + " :pattern ((ltime (setPstate s q r) p)))))\n"
                + "(assert (forall ((s State) (q String) (p String))\n"
                + "  (! (= (ltime (reset s q) p) (ite (= p q) 0 (ltime s p))) :pattern ((ltime (reset s q) p)))))\n";
    }

    /** A free name's sort, read off how the condition's terms use it. */
    private static SmtRenderer.Sort freeSort(String name, VerificationCondition condition,
                                             SmtRenderer renderer) {
        List<Term> terms = new ArrayList<>();
        for (VcStatement statement : condition.getStatements()) {
            if (statement instanceof VcStatement.Assumption s) {
                terms.add(s.formula());
            }
        }
        if (condition.getConclusion() != null) {
            terms.add(condition.getConclusion());
        }
        for (Term term : terms) {
            SmtRenderer.Sort sort = renderer.boundSort(name, term, new HashMap<>());
            if (sort != SmtRenderer.Sort.INT) {
                return sort;
            }
        }
        return SmtRenderer.Sort.INT;
    }

    // ------------------------------------------------------------------ program theories

    /** {@code constants s}: every constant has its declared value, as in the program theory. */
    private static String constants(IrProgram program, SmtRenderer renderer) {
        List<IrDecl.Constant> constants = new ArrayList<>(program.getConstants());
        program.getNodes().forEach(node -> constants.addAll(node.getConstants()));
        List<String> facts = new ArrayList<>();
        for (IrDecl.Constant constant : constants) {
            facts.add("(= (getVarVal s " + SmtRenderer.string(constant.getName()) + " pnil) "
                    + renderer.value(constant.getValue(), constant.getType(), "s") + ")");
        }
        return "(define-fun constants ((s State)) Bool " + and(facts) + ")\n";
    }

    /**
     * A loop invariant: defined where an annotation says what it is, uninterpreted where
     * nothing does - as in LoopInvariants.thy.
     */
    private static String loopInvariant(LoopInvariant loop, SmtRenderer renderer) {
        String name = SmtRenderer.symbol(loop.name());
        if (loop.formula() == null) {
            return "(declare-fun " + name + " (State State) Bool)\n";
        }
        return "(define-fun " + name + " ((t0 State) (s State)) Bool "
                + renderer.formulaOver(loop.formula(), "t0", "s") + ")\n";
    }

    private static String overState(SmtRenderer renderer, Term formula) {
        return renderer.formulaOver(formula, "s");
    }

    private static String and(List<String> parts) {
        if (parts.isEmpty()) {
            return "true";
        }
        return parts.size() == 1 ? parts.get(0) : "(and " + String.join(" ", parts) + ")";
    }

    private static String assertion(String label, String formula) {
        return "(assert (! " + formula + " :named h_" + label.replaceAll("[^A-Za-z0-9_]", "_") + "))";
    }

    private static final java.util.regex.Pattern NAMED = java.util.regex.Pattern.compile(":named (h_[A-Za-z0-9_]+)\\)\\)$");

    /**
     * Assertion names made unique. Two statements can share a label - two processes found
     * in their states at the same point both say {@code st4_state} - which Isabelle allows
     * and SMT-LIB does not.
     */
    private static List<String> uniquelyNamed(List<String> commands) {
        Map<String, Integer> seen = new HashMap<>();
        List<String> renamed = new ArrayList<>();
        for (String command : commands) {
            java.util.regex.Matcher matcher = NAMED.matcher(command);
            if (matcher.find()) {
                String name = matcher.group(1);
                int count = seen.merge(name, 1, Integer::sum);
                if (count > 1) {
                    command = command.substring(0, matcher.start(1)) + name + "_" + count
                            + command.substring(matcher.end(1));
                }
            }
            renamed.add(command);
        }
        return renamed;
    }

    private static String resource(String path) {
        try (InputStream input = SmtProgram.class.getClassLoader().getResourceAsStream(path)) {
            if (input == null) {
                throw new IllegalStateException("Missing resource: " + path);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
