package su.nsk.iae.reflex.incremental;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a condition's constants mean: every definition the generator writes, by name, and
 * the fixed theories it copies beside them.
 *
 * <p>Whether a lemma holds depends on its text and on the definitions of the constants it
 * names - {@code inv}, the requirements, {@code ltime} - and on theirs in turn. A requirement
 * edited, a constant's value changed, a clock changed: the text of a lemma stays the same
 * while what it says does not. So a fingerprint takes in, besides the text, the definitions
 * the text reaches. It takes them all transitively, and any name that is merely mentioned
 * counts as used; reading too much costs a needless re-proof, reading too little would let
 * a proof of one statement pass for another.
 *
 * <p>The theories copied from the resources - ReflexBase and the rest - are fixed for a
 * given generator and taken in whole by every fingerprint.
 */
public final class Definitions {

    /** Bumped whenever what goes into a fingerprint changes, so old ones never match new. */
    public static final String SCHEME = "VC2";

    /** The entry of a file's definition hashes standing for the theories copied unchanged. */
    public static final String FIXED = "fixed";
    /** The entry standing for definitions not taken apart by name. */
    public static final String EVERYWHERE = "everywhere";

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_']*");

    /** Canonical text of each definition, by the name it defines. */
    private final Map<String, String> bodies = new LinkedHashMap<>();
    /** Memoised closure hashes, by the set of names they start from. */
    private final Map<Set<String>, String> closures = new LinkedHashMap<>();
    /** Memoised: what each definition's text mentions, and its hash. Every condition asks. */
    private final Map<String, Set<String>> mentions = new java.util.HashMap<>();
    private final Map<String, String> hashes = new java.util.HashMap<>();
    private final Map<Set<String>, Set<String>> reachedFrom = new java.util.HashMap<>();
    private final String fixedTheories;
    /** Text every fingerprint takes in, whatever it mentions: definitions not taken apart by name. */
    private final StringBuilder everywhere = new StringBuilder();

    /** @param resources the theories every output carries unchanged, as resource paths */
    public Definitions(List<String> resources) {
        StringBuilder fixed = new StringBuilder(SCHEME).append('\n');
        for (String resource : resources) {
            fixed.append(resource).append(' ').append(Hashing.sha256(read(resource))).append('\n');
        }
        this.fixedTheories = Hashing.sha256(fixed.toString());
    }

    /**
     * Records one definition. Several names may share one text - a function and the lemmas
     * proved about it - and a later registration of a name replaces the earlier.
     */
    public void define(String name, String text) {
        bodies.put(name, Canonical.of(text));
        forget();
    }

    private void forget() {
        closures.clear();
        mentions.clear();
        hashes.clear();
        reachedFrom.clear();
    }

    /**
     * Records text that defines things this class cannot name - a theory fragment taken as
     * a whole. Every closure includes it.
     */
    public void defineEverywhere(String text) {
        everywhere.append(Canonical.of(text)).append('\n');
        forget();
    }

    public boolean isDefined(String name) {
        return bodies.containsKey(name);
    }

    /**
     * The hash of everything a text's meaning rests on beyond itself: the fixed theories,
     * and the definition of every name it reaches, each with its name.
     */
    public String closureOf(String text) {
        Set<String> seeds = new TreeSet<>(namesIn(text));
        return closures.computeIfAbsent(seeds, this::hashClosure);
    }

    /** The names a text reaches, itself not included: every definition it mentions, transitively. */
    public Set<String> reached(String text) {
        return reachedFrom(namesIn(text));
    }

    private Set<String> reachedFrom(Set<String> seeds) {
        return reachedFrom.computeIfAbsent(Set.copyOf(seeds), start -> {
            Set<String> reached = new TreeSet<>();
            Deque<String> pending = new ArrayDeque<>(start);
            while (!pending.isEmpty()) {
                String name = pending.pop();
                if (reached.add(name)) {
                    pending.addAll(mentions.computeIfAbsent(name, n -> namesIn(bodies.get(n))));
                }
            }
            return reached;
        });
    }

    /** Every name defined. */
    public Set<String> names() {
        return new TreeSet<>(bodies.keySet());
    }

    /**
     * A short hash of what a definition says, or null for a name not defined. Its own name
     * is left out - a definition's text names what it defines - so a requirement that only
     * moved to another number hashes as it did, which is how the move is recognised.
     */
    public String hashOf(String name) {
        String body = bodies.get(name);
        if (body == null) {
            return null;
        }
        return hashes.computeIfAbsent(name, n -> anonymousHash(n, body));
    }

    private static String anonymousHash(String name, String body) {
        String anonymous = body.replaceAll("(?<![A-Za-z0-9_'])" + java.util.regex.Pattern.quote(name)
                + "(?![A-Za-z0-9_'])", "§");
        return Hashing.sha256(anonymous).substring(0, 16);
    }

    /** A short hash of the theories copied unchanged and of the scheme. */
    public String fixedHash() {
        return fixedTheories.substring(0, 16);
    }

    /** A short hash of the definitions not taken apart by name. */
    public String everywhereHash() {
        return Hashing.sha256(everywhere.toString()).substring(0, 16);
    }

    /** The canonical text of a definition, or null. */
    public String bodyOf(String name) {
        return bodies.get(name);
    }

    private String hashClosure(Set<String> seeds) {
        StringBuilder closure = new StringBuilder(fixedTheories).append('\n')
                .append(Hashing.sha256(everywhere.toString())).append('\n');
        for (String name : reachedFrom(seeds)) {
            closure.append(name).append(' ').append(Hashing.sha256(bodies.get(name))).append('\n');
        }
        return Hashing.sha256(closure.toString());
    }

    /** The defined names a text mentions. */
    private Set<String> namesIn(String text) {
        Set<String> names = new TreeSet<>();
        Matcher matcher = IDENTIFIER.matcher(text);
        while (matcher.find()) {
            if (bodies.containsKey(matcher.group())) {
                names.add(matcher.group());
            }
        }
        return names;
    }

    private static String read(String resource) {
        try (InputStream input = Definitions.class.getClassLoader().getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing resource: " + resource);
            }
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
