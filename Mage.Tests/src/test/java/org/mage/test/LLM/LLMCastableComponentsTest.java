package org.mage.test.LLM;

import mage.cards.Card;
import mage.constants.PhaseStep;
import mage.constants.Zone;
import mage.util.CardUtil;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.serverside.base.CardTestPlayerBase;

import java.util.List;
import java.util.stream.Collectors;

/**
 * {@link CardUtil#getCastableComponents} must treat a
 * transforming double-faced card as its front face only.
 *
 * <p>A transforming DFC is cast as its front face; its back face is never a
 * separate spell, so it must not be listed as another castable component.
 * Amped Raptor builds its "cast by paying energy instead of mana" prompt by
 * joining every component's log name with " or "
 * ({@code AmpedRaptor.java:94-101}), which is how
 * "Ajani, Nacatl Pariah or Ajani, Nacatl Avenger" reached the prompt even
 * though only the front face was exiled. Modal DFCs (one spell per face) and
 * split cards must keep both halves.
 *
 * <p>Written for the parent gate: compile-only, not executed by the suite.
 */
public class LLMCastableComponentsTest extends CardTestPlayerBase {

    /**
     * Exactly the call Amped Raptor makes when building its prompt.
     */
    private List<Card> castableComponents(Card card) {
        return CardUtil.getCastableComponents(card, null, null, playerA, currentGame, null, false);
    }

    private static String names(List<Card> cards) {
        return cards.stream().map(Card::getName).collect(Collectors.joining(" or "));
    }

    private Card findInHand(String name) {
        return playerA.getHand().getCards(currentGame).stream()
                .filter(card -> name.equals(card.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("card must be in hand: " + name));
    }

    /**
     * Amped Raptor exiles Ajani, Nacatl Pariah (a transforming DFC). The exiled
     * card must yield a single castable component — the front face — so the
     * prompt cannot offer "Ajani, Nacatl Avenger" as a second candidate.
     */
    @Test
    public void testAmpedRaptorExilingTransformingDfcOffersFrontFaceOnly() {
        skipInitShuffling();

        addCard(Zone.BATTLEFIELD, playerA, "Mountain", 2);
        addCard(Zone.HAND, playerA, "Amped Raptor");
        addCard(Zone.LIBRARY, playerA, "Ajani, Nacatl Pariah");

        castSpell(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Amped Raptor");
        setChoice(playerA, false); // decline casting the card exiled by Amped Raptor

        setStopAt(1, PhaseStep.BEGIN_COMBAT);
        execute();

        assertExileCount(playerA, "Ajani, Nacatl Pariah", 1);
        Card ajani = currentGame.getExile().getAllCards(currentGame).stream()
                .filter(card -> "Ajani, Nacatl Pariah".equals(card.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Ajani, Nacatl Pariah must be exiled by Amped Raptor"));

        List<Card> parts = castableComponents(ajani);
        Assert.assertEquals("transforming DFC must expose the front face only (" + names(parts) + ")",
                1, parts.size());
        Assert.assertEquals("front face", "Ajani, Nacatl Pariah", parts.get(0).getName());
    }

    /**
     * A modal DFC has a separate spell per face, so both faces stay castable.
     * Valki, God of Lies // Tibalt, Cosmic Impostor: neither face is a land.
     */
    @Test
    public void testModalDfcStillOffersBothFaces() {
        addCard(Zone.HAND, playerA, "Valki, God of Lies");

        setStopAt(1, PhaseStep.UPKEEP);
        execute();

        List<Card> parts = castableComponents(findInHand("Valki, God of Lies"));
        Assert.assertEquals("modal DFC must expose both faces (" + names(parts) + ")",
                2, parts.size());
        Assert.assertTrue("front face: " + names(parts), parts.stream()
                .anyMatch(card -> "Valki, God of Lies".equals(card.getName())));
        Assert.assertTrue("back face: " + names(parts), parts.stream()
                .anyMatch(card -> "Tibalt, Cosmic Impostor".equals(card.getName())));
    }

    /**
     * A split card is cast as one or both halves, so both halves stay castable.
     */
    @Test
    public void testSplitCardStillOffersBothHalves() {
        addCard(Zone.HAND, playerA, "Fire // Ice");

        setStopAt(1, PhaseStep.UPKEEP);
        execute();

        List<Card> parts = castableComponents(findInHand("Fire // Ice"));
        Assert.assertEquals("split card must expose both halves (" + names(parts) + ")",
                2, parts.size());
        Assert.assertTrue("left half: " + names(parts), parts.stream()
                .anyMatch(card -> "Fire".equals(card.getName())));
        Assert.assertTrue("right half: " + names(parts), parts.stream()
                .anyMatch(card -> "Ice".equals(card.getName())));
    }
}
