package org.mage.test.LLM;

import mage.player.llm.LLMAnswerParser;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Sideboard answers that put SEVERAL cards on one line.
 *
 * <p>Settled contract: when an answer line holds several cards — the
 * measured shape is
 * {@code IN: 2x Massacre 3x Duress Haywire Mite} — the parser splits it into
 * separate entries. Each piece is matched against the names that are legal for
 * THE DECK BEING EDITED, longest name first, and the counts are kept. The prompt
 * wording does not change: it still asks for one card per line.
 *
 * <p>Contract points asserted here:
 * <ul>
 *   <li>the three-card line becomes three entries with counts 2, 3 and 1;</li>
 *   <li>a legal name that contains a comma ("Boseiju, Who Endures") resolves as
 *       ONE name, never as two pieces;</li>
 *   <li>the longest legal name wins at each position ("Wasteland Strangler"
 *       before "Wasteland");</li>
 *   <li>a piece that does not match a deck-legal name leaves the WHOLE line
 *       unresolved exactly as today — the split never guesses and never emits a
 *       partial split;</li>
 *   <li>nothing outside the supplied deck-legal names can ever be produced;</li>
 *   <li>the existing single-line {@code Nx} handling is unchanged.</li>
 * </ul>
 */
public class LLMSideboardMultiCardLineTest {

    /**
     * The names legal for the deck being edited (maindeck + sideboard). Chosen
     * from the reported Legacy deck; "Wasteland" is a deliberate strict prefix
     * of "Wasteland Strangler" so longest-first matching is observable.
     */
    private static final List<String> DECK_LEGAL_NAMES = Arrays.asList(
            "Massacre",
            "Duress",
            "Haywire Mite",
            "Boseiju, Who Endures",
            "Ad Nauseam",
            "Giant's Boulder",
            "Grief",
            "Urza's Saga",
            "Wasteland",
            "Wasteland Strangler");

    private static List<String> rendered(List<LLMAnswerParser.CardListEntry> entries) {
        List<String> out = new ArrayList<>();
        for (LLMAnswerParser.CardListEntry entry : entries) {
            out.add(entry.toString());
        }
        return out;
    }

    /** The reported line: three cards, counts 2, 3 and 1. */
    @Test
    public void severalCardsOnOneLineBecomeSeparateEntriesWithCounts() {
        List<LLMAnswerParser.CardListEntry> entries = LLMAnswerParser.parseCardListEntries(
                "IN: 2x Massacre 3x Duress Haywire Mite", DECK_LEGAL_NAMES);

        Assert.assertEquals(Arrays.asList("2x Massacre", "3x Duress", "1x Haywire Mite"),
                rendered(entries));
        Assert.assertEquals("Massacre", entries.get(0).name());
        Assert.assertEquals(2, entries.get(0).copies());
        Assert.assertEquals("Duress", entries.get(1).name());
        Assert.assertEquals(3, entries.get(1).copies());
        Assert.assertEquals("Haywire Mite", entries.get(2).name());
        Assert.assertEquals(1, entries.get(2).copies());
    }

    /** The legacy name list repeats each copy, so the edit loop applies N swaps. */
    @Test
    public void parseCardListRepeatsEachCopyOfASplitLine() {
        Assert.assertEquals(
                Arrays.asList("Massacre", "Massacre", "Duress", "Duress", "Duress", "Haywire Mite"),
                LLMAnswerParser.parseCardList("IN: 2x Massacre 3x Duress Haywire Mite",
                        DECK_LEGAL_NAMES));
    }

    /** A count on only some of the cards on the line is kept per card. */
    @Test
    public void countsArePerCardNotPerLine() {
        Assert.assertEquals(Arrays.asList("1x Massacre", "3x Duress"),
                rendered(LLMAnswerParser.parseCardListEntries("Massacre 3x Duress",
                        DECK_LEGAL_NAMES)));
    }

    /**
     * A legal name carrying a comma is one name: the split must not stop at the
     * comma, and the whole name must survive in a line that holds more cards.
     */
    @Test
    public void commaBearingNameStaysOneNameOnAMultiCardLine() {
        Assert.assertEquals(Arrays.asList("2x Boseiju, Who Endures", "3x Duress"),
                rendered(LLMAnswerParser.parseCardListEntries(
                        "2x Boseiju, Who Endures 3x Duress", DECK_LEGAL_NAMES)));

        List<LLMAnswerParser.CardListEntry> alone =
                LLMAnswerParser.parseCardListEntries("1x Boseiju, Who Endures", DECK_LEGAL_NAMES);
        Assert.assertEquals(1, alone.size());
        Assert.assertEquals("Boseiju, Who Endures", alone.get(0).name());
        Assert.assertEquals(1, alone.get(0).copies());
    }

    /**
     * Longest name first: "Wasteland Strangler" must not be split into
     * "Wasteland" + "Strangler" even though "Wasteland" is also deck-legal.
     */
    @Test
    public void longestDeckLegalNameWinsAtEachPosition() {
        Assert.assertEquals(Arrays.asList("1x Wasteland Strangler", "1x Wasteland"),
                rendered(LLMAnswerParser.parseCardListEntries("Wasteland Strangler Wasteland",
                        DECK_LEGAL_NAMES)));

        Assert.assertEquals(Arrays.asList("1x Wasteland Strangler"),
                rendered(LLMAnswerParser.parseCardListEntries("Wasteland Strangler",
                        DECK_LEGAL_NAMES)));
    }

    /**
     * A piece that is not a deck-legal name makes the line unsplittable: it is
     * left unresolved EXACTLY as today (one entry, leading quantity kept as the
     * count) so the existing correction flow handles it. The split must never
     * guess and never emit a partial split.
     */
    @Test
    public void unknownPieceLeavesTheWholeLineUnresolvedAsToday() {
        String section = "2x Massacre 3x Not A Card Haywire Mite";

        Assert.assertEquals(
                rendered(LLMAnswerParser.parseCardListEntries(section)),
                rendered(LLMAnswerParser.parseCardListEntries(section, DECK_LEGAL_NAMES)));
        Assert.assertEquals(Arrays.asList("2x Massacre 3x Not A Card Haywire Mite"),
                rendered(LLMAnswerParser.parseCardListEntries(section, DECK_LEGAL_NAMES)));
    }

    /** A near-miss never resolves: no guessing, no partial match. */
    @Test
    public void nearMissesAreNotGuessed() {
        // plural of a deck-legal name: not the same name
        Assert.assertEquals(Arrays.asList("1x Massacres"),
                rendered(LLMAnswerParser.parseCardListEntries("Massacres", DECK_LEGAL_NAMES)));
        // the comma is part of the legal name, so this form is not that card
        Assert.assertEquals(Arrays.asList("1x Boseiju Who Endures"),
                rendered(LLMAnswerParser.parseCardListEntries("Boseiju Who Endures",
                        DECK_LEGAL_NAMES)));
        // a trailing piece that matches nothing must sink the whole split
        Assert.assertEquals(Arrays.asList("1x Duress Duress Extra"),
                rendered(LLMAnswerParser.parseCardListEntries("Duress Duress Extra",
                        DECK_LEGAL_NAMES)));
    }

    /** Existing single-line Nx cases are unchanged when deck names are supplied. */
    @Test
    public void singleLineQuantityCasesAreUnchangedWithDeckNames() {
        Assert.assertEquals(Arrays.asList("2x Massacre"),
                rendered(LLMAnswerParser.parseCardListEntries("2x Massacre", DECK_LEGAL_NAMES)));
        Assert.assertEquals(Arrays.asList("4x Giant's Boulder"),
                rendered(LLMAnswerParser.parseCardListEntries("4\u00d7 Giant's Boulder",
                        DECK_LEGAL_NAMES)));
        Assert.assertEquals(Arrays.asList("1x Duress"),
                rendered(LLMAnswerParser.parseCardListEntries("2. Duress", DECK_LEGAL_NAMES)));
    }

    /**
     * Without deck-legal names nothing is split — the caller owns the match set
     * and the default path keeps today's single-entry behavior for every line.
     */
    @Test
    public void withoutDeckNamesNothingIsSplit() {
        Assert.assertEquals(
                Arrays.asList("2x Massacre 3x Duress Haywire Mite"),
                rendered(LLMAnswerParser.parseCardListEntries(
                        "2x Massacre 3x Duress Haywire Mite")));
        Assert.assertEquals(
                rendered(LLMAnswerParser.parseCardListEntries("2x Massacre 3x Duress Haywire Mite")),
                rendered(LLMAnswerParser.parseCardListEntries(
                        "2x Massacre 3x Duress Haywire Mite", null)));
        Assert.assertEquals(1, LLMAnswerParser.parseCardListEntries(
                "2x Massacre 3x Duress Haywire Mite", new ArrayList<String>()).size());
    }

    /** The measured issue answer, sliced exactly as {@code applySideboardChanges} does. */
    @Test
    public void measuredIssueAnswerSplitsInBothSections() {
        String answer = "IN: 2x Massacre 3x Duress Haywire Mite Boseiju, Who Endures\n"
                + "OUT: Ad Nauseam 4x Giant's Boulder Wasteland Strangler";

        String upper = answer.toUpperCase();
        int inIdx = upper.indexOf("IN:");
        int outIdx = upper.indexOf("OUT:", inIdx >= 0 ? inIdx : 0);
        Assert.assertTrue(inIdx >= 0 && outIdx >= 0);

        List<LLMAnswerParser.CardListEntry> cardsIn = LLMAnswerParser.parseCardListEntries(
                answer.substring(inIdx + 3, outIdx).trim(), DECK_LEGAL_NAMES);
        List<LLMAnswerParser.CardListEntry> cardsOut = LLMAnswerParser.parseCardListEntries(
                answer.substring(outIdx + 4).trim(), DECK_LEGAL_NAMES);

        Assert.assertEquals(Arrays.asList("2x Massacre", "3x Duress", "1x Haywire Mite",
                "1x Boseiju, Who Endures"), rendered(cardsIn));
        Assert.assertEquals(Arrays.asList("1x Ad Nauseam", "4x Giant's Boulder",
                "1x Wasteland Strangler"), rendered(cardsOut));
        Assert.assertEquals("2 Massacre + 3 Duress + Haywire Mite + Boseiju = 7 cards",
                7, LLMAnswerParser.parseCardList(answer.substring(inIdx + 3, outIdx).trim(),
                        DECK_LEGAL_NAMES).size());
    }
}
