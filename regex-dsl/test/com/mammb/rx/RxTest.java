package com.mammb.rx;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RxTest {

    @Test
    void find() {

        Rx date = Rx.seq(
            Rx.digit().times(4).named("year"), Rx.text("-"),
            Rx.digit().times(2).named("month"), Rx.text("-"),
            Rx.digit().times(2).named("day"));

        var match = date.find("Release: 2026-12-04, Deadline: 2027-01-15");
        assertTrue(match.isPresent());

        match.ifPresent(m -> {
            assertEquals("2026", m.group("year"));
            assertEquals("12", m.group("month"));
            assertEquals("04", m.group("day"));
        });
    }

    @Test
    void findAll() {

        Rx date = Rx.seq(
            Rx.digit().times(4).named("year"), Rx.text("-"),
            Rx.digit().times(2).named("month"), Rx.text("-"),
            Rx.digit().times(2).named("day"));

        var list = date.findAll("2026-12-04 and 2027-01-15").stream().map(Rx.Match::text).toList();
        assertEquals(2, list.size());
        assertEquals("2026-12-04", list.getFirst());
        assertEquals("2027-01-15", list.getLast());

    }

    @Nested
    class Literals {

        @Test
        void textEscapesMetaCharacters() {
            Rx dot = Rx.text("a.b");
            assertEquals("a\\.b", dot.toString());
            assertTrue(dot.matches("a.b"));
            assertFalse(dot.matches("axb"));
        }

        @Test
        void rawIsInsertedAsIs() {
            assertTrue(Rx.raw("a.c").matches("abc"));
        }
    }

    @Nested
    class Quantifiers {

        @Test
        void quantifierOnMultiCharExpressionIsWrapped() {
            Rx ab = Rx.text("ab").oneOrMore();
            assertEquals("(?:ab)+", ab.toString());
            assertTrue(ab.matches("ababab"));
            assertFalse(ab.matches("abb"));
        }

        @Test
        void quantifierOnQuantifiedExpressionDoesNotBecomeLazy() {
            // "a+" followed by "?" would mean lazy; the DSL must wrap it instead.
            Rx r = Rx.text("a").oneOrMore().optional();
            assertEquals("(?:a+)?", r.toString());
        }

        @Test
        void betweenAndTimes() {
            assertTrue(Rx.digit().times(4).matches("2026"));
            assertFalse(Rx.digit().times(4).matches("202"));
            assertTrue(Rx.digit().between(2, 3).matches("12"));
            assertFalse(Rx.digit().between(2, 3).matches("1234"));
        }

        @Test
        void lazyMatchesAsLittleAsPossible() {
            Rx tag = Rx.seq(Rx.text("<"), Rx.any().oneOrMore().lazy().named("name"), Rx.text(">"));
            List<String> names = tag.findAll("<b>bold</b>").stream()
                .map(m -> m.group("name"))
                .toList();
            assertEquals(List.of("b", "/b"), names);
        }

        @Test
        void lazyWithoutQuantifierIsRejected() {
            assertThrows(IllegalStateException.class, () -> Rx.digit().lazy());
        }

        @Test
        void invalidCountsAreRejected() {
            assertThrows(IllegalArgumentException.class, () -> Rx.digit().times(-1));
            assertThrows(IllegalArgumentException.class, () -> Rx.digit().between(3, 2));
        }
    }

    @Nested
    class CharacterClasses {

        @Test
        void unionOfClasses() {
            Rx id = Rx.anyOf(Rx.word(), Rx.text("-")).oneOrMore();
            assertEquals("[\\w\\-]+", id.toString());
            assertTrue(id.matches("foo-bar_1"));
            assertFalse(id.matches("foo bar"));
        }

        @Test
        void rangeAndNegation() {
            assertTrue(Rx.range('a', 'f').matches("c"));
            assertFalse(Rx.range('a', 'f').matches("g"));
            assertTrue(Rx.noneOf("abc").matches("d"));
            assertFalse(Rx.noneOf("abc").matches("a"));
        }

        @Test
        void negatedClassCannotBeUsedInUnion() {
            assertThrows(IllegalArgumentException.class, () -> Rx.anyOf(Rx.noneOf("a"), Rx.digit()));
        }

        @Test
        void japaneseScripts() {
            List<String> words = Rx.katakana().oneOrMore().findAll("これはテストとサンプルです").stream()
                .map(Rx.Match::text)
                .toList();
            assertEquals(List.of("テスト", "サンプル"), words);
            assertTrue(Rx.hiragana().oneOrMore().matches("ひらがな"));
            assertTrue(Rx.kanji().oneOrMore().matches("漢字"));
        }
    }

    @Nested
    class Groups {

        private final Rx date = Rx.seq(
            Rx.digit().times(4).named("year"), Rx.text("-"),
            Rx.digit().times(2).named("month"), Rx.text("-"),
            Rx.digit().times(2).named("day"));

        @Test
        void namedGroupsAreExposedOnMatch() {
            assertEquals("(?<year>\\d{4})-(?<month>\\d{2})-(?<day>\\d{2})", date.toString());

            Rx.Match m = date.find("Release: 2026-12-04, Deadline: 2027-01-15").orElseThrow();
            assertEquals("2026", m.group("year"));
            assertEquals("12", m.group("month"));
            assertEquals("04", m.group("day"));
            assertEquals("2026-12-04", m.group(0));
        }

        @Test
        void findAllReturnsEveryMatch() {
            List<String> all = date.findAll("2026-12-04 and 2027-01-15").stream()
                .map(Rx.Match::text)
                .toList();
            assertEquals(List.of("2026-12-04", "2027-01-15"), all);
        }

        @Test
        void unknownGroupNameIsRejected() {
            Rx.Match m = date.find("2026-12-04").orElseThrow();
            assertThrows(IllegalArgumentException.class, () -> m.group("nope"));
        }

        @Test
        void invalidGroupNameIsRejected() {
            assertThrows(IllegalArgumentException.class, () -> Rx.digit().named("my_group"));
            assertThrows(IllegalArgumentException.class, () -> Rx.digit().named("1abc"));
        }

        @Test
        void backReference() {
            Rx repeated = Rx.seq(
                Rx.word().oneOrMore().named("w"),
                Rx.space().oneOrMore(),
                Rx.sameAs("w")).wholeWord();
            assertEquals("the the", repeated.find("this is the the end").orElseThrow().text());
            assertTrue(repeated.find("this is the end").isEmpty());
        }
    }

    @Nested
    class RealWorldPatterns {

        private final Rx email = buildEmail();

        private static Rx buildEmail() {
            Rx localChar = Rx.anyOf(Rx.word(), Rx.anyOf("._%+-"));
            Rx label = Rx.anyOf(Rx.word(), Rx.text("-")).oneOrMore();
            Rx domain = Rx.seq(label, Rx.seq(Rx.text("."), label).oneOrMore());
            return Rx.seq(localChar.oneOrMore().named("local"), Rx.text("@"), domain.named("domain"));
        }

        @Test
        void emailAcceptsValidAddress() {
            assertTrue(email.matches("taro.yamada@example.co.jp"));
        }

        @Test
        void emailRejectsInvalidAddress() {
            assertFalse(email.matches("taro@localhost"));
            assertFalse(email.matches("@example.com"));
        }

        @Test
        void emailExposesDomain() {
            Rx.Match m = email.find("contact: hanako@example.com").orElseThrow();
            assertEquals("hanako", m.group("local"));
            assertEquals("example.com", m.group("domain"));
        }

        @Test
        void japanesePhoneNumber() {
            Rx phone = Rx.seq(
                Rx.text("0"), Rx.digit().between(1, 4), Rx.text("-"),
                Rx.digit().between(1, 4), Rx.text("-"),
                Rx.digit().times(4));
            assertEquals("0\\d{1,4}-\\d{1,4}-\\d{4}", phone.toString());
            assertTrue(phone.matches("090-1234-5678"));
            assertTrue(phone.matches("03-1234-5678"));
            assertFalse(phone.matches("090-1234-567"));
        }
    }

    @Nested
    class AlternationAndFlags {

        private final Rx color = Rx.oneOf("red", "green", "blue").wholeWord();

        @Test
        void oneOfGeneratesNonCapturingAlternation() {
            assertEquals("\\b(?:red|green|blue)\\b", color.toString());
        }

        @Test
        void wholeWordDoesNotMatchInsideAnotherWord() {
            assertTrue(color.containedIn("a red car"));
            assertFalse(color.containedIn("credit"));
        }

        @Test
        void ignoreCaseFlag() {
            assertFalse(color.containedIn("Paint it BLUE"));
            assertTrue(color.containedIn("Paint it BLUE", Rx.Flag.IGNORE_CASE));
        }

        @Test
        void orCombinesExpressions() {
            Rx r = Rx.digit().oneOrMore().or(Rx.letter().oneOrMore());
            assertTrue(r.matches("123"));
            assertTrue(r.matches("abc"));
            assertFalse(r.matches("a1"));
        }
    }

    @Nested
    class Lookaround {

        @Test
        void followedByAndNotFollowedBy() {
            Rx price = Rx.digit().oneOrMore().followedBy(Rx.text("円"));
            assertEquals(List.of("100"), texts(price.findAll("100円 200ドル")));

            // Possessive quantifier: without it, "10" of "100円" would match via backtracking.
            Rx notYen = Rx.digit().oneOrMore().possessive().notFollowedBy(Rx.text("円"));
            assertEquals(List.of("200"), texts(notYen.findAll("100円 200ドル")));
        }

        @Test
        void precededByAndNotPrecededBy() {
            Rx amount = Rx.digit().oneOrMore().precededBy(Rx.text("$"));
            assertEquals(List.of("30"), texts(amount.findAll("$30 and 40")));

            Rx plain = Rx.digit().oneOrMore().notPrecededBy(Rx.anyOf("$0123456789"));
            assertEquals(List.of("40"), texts(plain.findAll("$30 and 40")));
        }

        private List<String> texts(List<Rx.Match> matches) {
            return matches.stream().map(Rx.Match::text).toList();
        }
    }

    @Nested
    class Replace {

        @Test
        void replaceWithString() {
            Rx digits = Rx.digit().oneOrMore().group();
            assertEquals("No. <12345> and <678>", digits.replaceAll("No. 12345 and 678", "<$1>"));
        }

        @Test
        void replaceWithFunction() {
            Rx digits = Rx.digit().oneOrMore();
            String masked = digits.replaceAll("No. 12345 and 678", m -> "*".repeat(m.text().length()));
            assertEquals("No. ***** and ***", masked);
        }

        @Test
        void functionResultIsUsedLiterally() {
            // "$" and "\" in the returned text must not be treated as replacement syntax.
            String result = Rx.digit().oneOrMore().replaceAll("a1b", m -> "$1\\");
            assertEquals("a$1\\b", result);
        }

        @Test
        void splitByExpression() {
            Rx separator = Rx.anyOf(",;").then(Rx.space().zeroOrMore());
            assertEquals(List.of("a", "b", "c"), separator.split("a, b;c"));
        }
    }

    @Nested
    class Anchors {

        @Test
        void wholeInputRequiresFullMatchEvenWithFind() {
            Rx r = Rx.digit().oneOrMore().wholeInput();
            assertTrue(r.containedIn("123"));
            assertFalse(r.containedIn("123abc"));
        }

        @Test
        void startAndEndOfLineWithMultilineFlag() {
            Rx line = Rx.seq(Rx.startOfLine(), Rx.text("ab"), Rx.endOfLine());
            assertFalse(line.containedIn("x\nab\ny"));
            assertTrue(line.containedIn("x\nab\ny", Rx.Flag.MULTILINE));
        }
    }
}
