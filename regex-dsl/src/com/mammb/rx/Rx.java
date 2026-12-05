package com.mammb.rx;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A small, immutable DSL that wraps {@link java.util.regex} so that regular
 * expressions can be written as readable, composable Java code.
 *
 * <pre>{@code
 * Rx date = Rx.seq(
 *     Rx.digit().times(4).named("year"), Rx.text("-"),
 *     Rx.digit().times(2).named("month"), Rx.text("-"),
 *     Rx.digit().times(2).named("day"));
 *
 * date.find("today is 2026-12-04").ifPresent(m -> System.out.println(m.group("year")));
 * }</pre>
 *
 * Requires Java 17+.
 */
public final class Rx {

    // ------------------------------------------------------------------
    // Flags
    // ------------------------------------------------------------------

    public enum Flag {
        IGNORE_CASE(Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE),
        MULTILINE(Pattern.MULTILINE),
        DOT_ALL(Pattern.DOTALL),
        UNICODE_CLASSES(Pattern.UNICODE_CHARACTER_CLASS);

        private final int bits;

        Flag(int bits) {
            this.bits = bits;
        }
    }

    // ------------------------------------------------------------------
    // Internal state
    // ------------------------------------------------------------------

    /** Quantifier state; decides when an expression must be wrapped in (?:...). */
    private enum Q { NONE, QUANTIFIED, MODIFIED }

    private static final Pattern GROUP_NAME = Pattern.compile("[a-zA-Z][a-zA-Z0-9]*");
    private static final Pattern NAMED_GROUP_SCAN = Pattern.compile("\\(\\?<([a-zA-Z][a-zA-Z0-9]*)>");

    private final String source;
    /** True if the expression is a single unit (char, class, group) that a quantifier can bind to directly. */
    private final boolean atomic;
    private final Q quantifier;
    /** Non-null if this expression can be embedded inside a [...] character class. */
    private final String classBody;

    private Rx(String source, boolean atomic, Q quantifier, String classBody) {
        this.source = source;
        this.atomic = atomic;
        this.quantifier = quantifier;
        this.classBody = classBody;
    }

    private static Rx atom(String s) {
        return new Rx(s, true, Q.NONE, null);
    }

    private static Rx composite(String s) {
        return new Rx(s, false, Q.NONE, null);
    }

    /** A single token such as \d that is also valid inside a character class. */
    private static Rx token(String t) {
        return new Rx(t, true, Q.NONE, t);
    }

    // ------------------------------------------------------------------
    // Literals and escape hatch
    // ------------------------------------------------------------------

    /** Matches the given text literally (all metacharacters are escaped). */
    public static Rx text(String s) {
        Objects.requireNonNull(s, "s");
        boolean single = s.length() == 1;
        return new Rx(escape(s), single, Q.NONE, single ? escapeInClass(s) : null);
    }

    /** Inserts a raw regular expression as-is. Use only when the DSL has no equivalent. */
    public static Rx raw(String regex) {
        return composite(Objects.requireNonNull(regex, "regex"));
    }

    // ------------------------------------------------------------------
    // Character types
    // ------------------------------------------------------------------

    public static Rx any()      { return atom("."); }
    public static Rx digit()    { return token("\\d"); }
    public static Rx nonDigit() { return token("\\D"); }
    public static Rx word()     { return token("\\w"); }
    public static Rx space()    { return token("\\s"); }
    public static Rx letter()   { return token("\\p{L}"); }
    public static Rx upper()    { return token("\\p{Lu}"); }
    public static Rx lower()    { return token("\\p{Ll}"); }
    public static Rx hiragana() { return token("\\p{IsHiragana}"); }
    public static Rx katakana() { return token("\\p{IsKatakana}"); }
    public static Rx kanji()    { return token("\\p{IsHan}"); }
    public static Rx tab()      { return token("\\t"); }
    public static Rx newline()  { return atom("\\R"); }

    // ------------------------------------------------------------------
    // Character classes
    // ------------------------------------------------------------------

    /** Any one of the given characters, e.g. {@code anyOf("+-*")}. */
    public static Rx anyOf(String chars) {
        if (chars.isEmpty()) throw new IllegalArgumentException("chars must not be empty");
        String body = escapeInClass(chars);
        return new Rx("[" + body + "]", true, Q.NONE, body);
    }

    /** Union of class-like expressions, e.g. {@code anyOf(word(), text("-"))}. */
    public static Rx anyOf(Rx... classes) {
        String body = joinClassBodies(classes);
        return new Rx("[" + body + "]", true, Q.NONE, body);
    }

    /** Any character except the given ones. */
    public static Rx noneOf(String chars) {
        if (chars.isEmpty()) throw new IllegalArgumentException("chars must not be empty");
        return atom("[^" + escapeInClass(chars) + "]");
    }

    /** Any character except those matched by the given class-like expressions. */
    public static Rx noneOf(Rx... classes) {
        return atom("[^" + joinClassBodies(classes) + "]");
    }

    /** A character range, e.g. {@code range('a', 'z')}. */
    public static Rx range(char from, char to) {
        if (from > to) throw new IllegalArgumentException("from must be <= to");
        String body = escapeInClass(String.valueOf(from)) + "-" + escapeInClass(String.valueOf(to));
        return new Rx("[" + body + "]", true, Q.NONE, body);
    }

    private static String joinClassBodies(Rx[] classes) {
        if (classes.length == 0) throw new IllegalArgumentException("at least one class is required");
        StringBuilder sb = new StringBuilder();
        for (Rx r : classes) {
            if (r.classBody == null) {
                throw new IllegalArgumentException("Not usable inside a character class: " + r.source);
            }
            sb.append(r.classBody);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Anchors
    // ------------------------------------------------------------------

    public static Rx startOfLine()  { return atom("^"); }
    public static Rx endOfLine()    { return atom("$"); }
    public static Rx startOfInput() { return atom("\\A"); }
    public static Rx endOfInput()   { return atom("\\z"); }
    public static Rx wordBoundary() { return atom("\\b"); }

    // ------------------------------------------------------------------
    // Composition
    // ------------------------------------------------------------------

    /** Concatenation: all parts in order. */
    public static Rx seq(Rx... parts) {
        if (parts.length == 1) return parts[0];
        return composite(Arrays.stream(parts).map(p -> p.source).collect(Collectors.joining()));
    }

    public Rx then(Rx next) {
        return seq(this, next);
    }

    public Rx then(String literal) {
        return seq(this, text(literal));
    }

    /** Alternation: any one of the given expressions. */
    public static Rx oneOf(Rx... alternatives) {
        return atom("(?:" + Arrays.stream(alternatives).map(a -> a.source).collect(Collectors.joining("|")) + ")");
    }

    /** Alternation of literal strings. */
    public static Rx oneOf(String... literals) {
        return oneOf(Arrays.stream(literals).map(Rx::text).toArray(Rx[]::new));
    }

    public Rx or(Rx other) {
        return oneOf(this, other);
    }

    public Rx or(String literal) {
        return oneOf(this, text(literal));
    }

    // ------------------------------------------------------------------
    // Quantifiers
    // ------------------------------------------------------------------

    public Rx optional()        { return quantify("?"); }
    public Rx zeroOrMore()      { return quantify("*"); }
    public Rx oneOrMore()       { return quantify("+"); }
    public Rx times(int n)      { return quantify("{" + nonNegative(n) + "}"); }
    public Rx atLeast(int n)    { return quantify("{" + nonNegative(n) + ",}"); }

    public Rx between(int min, int max) {
        if (nonNegative(min) > nonNegative(max)) throw new IllegalArgumentException("min must be <= max");
        return quantify("{" + min + "," + max + "}");
    }

    /** Makes the preceding quantifier lazy (match as little as possible). */
    public Rx lazy() {
        return modify("?", "lazy");
    }

    /** Makes the preceding quantifier possessive (no backtracking). */
    public Rx possessive() {
        return modify("+", "possessive");
    }

    private Rx quantify(String q) {
        String base = (atomic && quantifier == Q.NONE) ? source : "(?:" + source + ")";
        return new Rx(base + q, false, Q.QUANTIFIED, null);
    }

    private Rx modify(String suffix, String name) {
        if (quantifier != Q.QUANTIFIED) {
            throw new IllegalStateException(name + "() must directly follow a quantifier such as oneOrMore()");
        }
        return new Rx(source + suffix, false, Q.MODIFIED, null);
    }

    private static int nonNegative(int n) {
        if (n < 0) throw new IllegalArgumentException("count must be >= 0");
        return n;
    }

    // ------------------------------------------------------------------
    // Groups and back references
    // ------------------------------------------------------------------

    /** Capturing group (numbered). */
    public Rx group() {
        return atom("(" + source + ")");
    }

    /** Named capturing group. Names must be alphanumeric and start with a letter (Java rule). */
    public Rx named(String name) {
        if (!GROUP_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid group name (letters and digits only): " + name);
        }
        return atom("(?<" + name + ">" + source + ")");
    }

    /** Refers to the text previously captured by the named group. */
    public static Rx sameAs(String groupName) {
        return atom("\\k<" + groupName + ">");
    }

    // ------------------------------------------------------------------
    // Lookaround and sugar
    // ------------------------------------------------------------------

    public Rx followedBy(Rx r)    { return composite(source + "(?=" + r.source + ")"); }
    public Rx notFollowedBy(Rx r) { return composite(source + "(?!" + r.source + ")"); }
    public Rx precededBy(Rx r)    { return composite("(?<=" + r.source + ")" + source); }
    public Rx notPrecededBy(Rx r) { return composite("(?<!" + r.source + ")" + source); }

    /** Surrounds the expression with word boundaries. */
    public Rx wholeWord() {
        return seq(wordBoundary(), this, wordBoundary());
    }

    /** Anchors the expression to the start and end of the whole input. */
    public Rx wholeInput() {
        return seq(startOfInput(), this, endOfInput());
    }

    // ------------------------------------------------------------------
    // Execution
    // ------------------------------------------------------------------

    public Pattern toPattern(Flag... flags) {
        int bits = 0;
        for (Flag f : flags) bits |= f.bits;
        return Pattern.compile(source, bits);
    }

    /** True if the entire input matches. */
    public boolean matches(String input, Flag... flags) {
        return toPattern(flags).matcher(input).matches();
    }

    /** True if the pattern occurs anywhere in the input. */
    public boolean containedIn(String input, Flag... flags) {
        return toPattern(flags).matcher(input).find();
    }

    /** First occurrence, if any. */
    public Optional<Match> find(String input, Flag... flags) {
        Matcher m = toPattern(flags).matcher(input);
        return m.find() ? Optional.of(toMatch(m)) : Optional.empty();
    }

    /** All non-overlapping occurrences. */
    public List<Match> findAll(String input, Flag... flags) {
        Matcher m = toPattern(flags).matcher(input);
        List<Match> result = new ArrayList<>();
        while (m.find()) result.add(toMatch(m));
        return result;
    }

    /** Replaces every match; the replacement may use $1 or ${name}. */
    public String replaceAll(String input, String replacement, Flag... flags) {
        return toPattern(flags).matcher(input).replaceAll(replacement);
    }

    /** Replaces every match with the result of the function (returned text is used literally). */
    public String replaceAll(String input, Function<Match, String> fn, Flag... flags) {
        Matcher m = toPattern(flags).matcher(input);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(fn.apply(toMatch(m))));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public List<String> split(String input, Flag... flags) {
        return Arrays.asList(toPattern(flags).split(input));
    }

    /** The generated regular expression, handy for debugging. */
    @Override
    public String toString() {
        return source;
    }

    // ------------------------------------------------------------------
    // Match result
    // ------------------------------------------------------------------

    /** An immutable snapshot of one match. Unmatched optional groups are null. */
    public record Match(int start, int end, String text, List<String> groups, Map<String, String> named) {

        /** Group by index; 0 is the whole match. */
        public String group(int index) {
            return groups.get(index);
        }

        /** Group by name; null if the group did not participate in the match. */
        public String group(String name) {
            if (!named.containsKey(name)) {
                throw new IllegalArgumentException("No such group: " + name);
            }
            return named.get(name);
        }
    }

    private Match toMatch(Matcher m) {
        List<String> groups = new ArrayList<>();
        for (int i = 0; i <= m.groupCount(); i++) groups.add(m.group(i));

        Map<String, String> named = new LinkedHashMap<>();
        Matcher scan = NAMED_GROUP_SCAN.matcher(source);
        while (scan.find()) named.put(scan.group(1), m.group(scan.group(1)));

        return new Match(m.start(), m.end(), m.group(),
            Collections.unmodifiableList(groups), Collections.unmodifiableMap(named));
    }

    // ------------------------------------------------------------------
    // Escaping
    // ------------------------------------------------------------------

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if ("\\.[]{}()*+?^$|".indexOf(c) >= 0) sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }

    private static String escapeInClass(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if ("\\[]^-&".indexOf(c) >= 0) sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }
}
