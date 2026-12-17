package org.mage.test.LLM;

import mage.player.llm.LLMAnswerParser;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/**
 * Sideboard quantity-prefix regression.
 *
 * <p>Earlier normaliser behavior: it stripped markdown, list markers and
 * IN:/OUT: labels but not a leading {@code Nx}/{@code N×} quantity.
 * {@code 2x Massacre} therefore resolved to nothing, one seat's answer left
 * three tokens unresolved and the whole deck was rejected as 59 main / 16 SB.
 *
 * <p>Contract: strip the quantity before resolution and KEEP it as the number of
 * copies to edit; the comma fallback stays a fallback — the whole entry is tried
 * first, so a card name containing a comma is never blind-split.
 */
public class LLMSideboardQuantityPrefixTest {

    @Test
    public void quantityPrefixIsStrippedAndKeptAsTheEditCount() {
        String section = "2x Massacre\n3x Duress\nHaywire Mite\n1x Boseiju, Who Endures";
        List<LLMAnswerParser.CardListEntry> entries = LLMAnswerParser.parseCardListEntries(section);

        Assert.assertEquals(4, entries.size());
        Assert.assertEquals("Massacre", entries.get(0).name());
        Assert.assertEquals("2x Massacre means two copies", 2, entries.get(0).copies());
        Assert.assertEquals("Duress", entries.get(1).name());
        Assert.assertEquals(3, entries.get(1).copies());
        Assert.assertEquals("Haywire Mite", entries.get(2).name());
        Assert.assertEquals(1, entries.get(2).copies());
        Assert.assertEquals("a comma-bearing card name survives the quantity strip",
                "Boseiju, Who Endures", entries.get(3).name());
        Assert.assertEquals(1, entries.get(3).copies());
    }

    /** The legacy name list repeats each copy, so the edit loop applies N swaps. */
    @Test
    public void parseCardListRepeatsEachCopy() {
        List<String> names = LLMAnswerParser.parseCardList("IN:\n2x Massacre\n1x Duress");
        Assert.assertEquals(Arrays.asList("Massacre", "Massacre", "Duress"), names);
    }

    /** Both the letter x and the multiplication sign are accepted. */
    @Test
    public void multiplicationSignIsAccepted() {
        List<LLMAnswerParser.CardListEntry> entries =
                LLMAnswerParser.parseCardListEntries("4\u00d7 Giant's Boulder");
        Assert.assertEquals(1, entries.size());
        Assert.assertEquals("Giant's Boulder", entries.get(0).name());
        Assert.assertEquals(4, entries.get(0).copies());
    }

    /**
     * Negative test for a card name containing a comma: the WHOLE entry is tried
     * first, so it is never split just because it carries a comma.
     */
    @Test
    public void commaBearingCardNameIsNotSplitByTheQuantityNormaliser() {
        List<LLMAnswerParser.CardListEntry> entries =
                LLMAnswerParser.parseCardListEntries("1x Kess, Dissident Mage");
        Assert.assertEquals(1, entries.size());
        Assert.assertEquals("Kess, Dissident Mage", entries.get(0).name());

        List<String> candidates = LLMAnswerParser.cardNameCandidates(entries.get(0).name());
        Assert.assertEquals("the whole name must be the first candidate",
                "Kess, Dissident Mage", candidates.get(0));
        Assert.assertEquals("the comma parts are fallbacks only",
                Arrays.asList("Kess", "Dissident Mage"), candidates.subList(1, candidates.size()));
    }

    /** A bare integer list marker is not a quantity ("2. Duress" = one copy). */
    @Test
    public void listMarkerIsNotAQuantity() {
        List<LLMAnswerParser.CardListEntry> entries = LLMAnswerParser.parseCardListEntries("2. Duress");
        Assert.assertEquals(1, entries.size());
        Assert.assertEquals("Duress", entries.get(0).name());
        Assert.assertEquals(1, entries.get(0).copies());
    }

    /** The real answer shape: IN/OUT sections with mixed quantity styles. */
    @Test
    public void realAnswerShapeResolvesEveryEntry() {
        String answer = "IN:\n2x Massacre\n3x Duress\nHaywire Mite\nBoseiju, Who Endures\n"
                + "OUT:\nAd Nauseam\n4x Giant's Boulder\nSkateboard\nUrza's Saga";
        String upper = answer.toUpperCase();
        int inIdx = upper.indexOf("IN:");
        int outIdx = upper.indexOf("OUT:", inIdx >= 0 ? inIdx : 0);
        Assert.assertTrue(inIdx >= 0 && outIdx >= 0);

        List<String> cardsIn = LLMAnswerParser.parseCardList(answer.substring(inIdx + 3, outIdx).trim());
        List<String> cardsOut = LLMAnswerParser.parseCardList(answer.substring(outIdx + 4).trim());

        Assert.assertEquals("2 Massacre + 3 Duress + Haywire Mite + Boseiju = 7 entries", 7, cardsIn.size());
        Assert.assertTrue(cardsIn.containsAll(Arrays.asList("Massacre", "Massacre",
                "Duress", "Duress", "Duress", "Haywire Mite")));
        Assert.assertTrue("the comma-bearing name is intact",
                cardsIn.contains("Boseiju, Who Endures"));
        Assert.assertTrue(cardsOut.contains("Giant's Boulder"));
        Assert.assertEquals(7, cardsOut.size());
    }
}
