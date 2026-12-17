package org.mage.test.LLM;

import mage.abilities.Ability;
import mage.abilities.common.SimpleStaticAbility;
import mage.abilities.effects.common.GainLifeEffect;
import mage.cards.Card;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.permanent.Permanent;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;


/**
 * Rest in Peace replacement-effect event text.
 *
 * <p><b>Defect.</b> {@code PlayerImpl.moveCardToGraveyardWithInfo} logs
 * "into their graveyard" unconditionally. A replacement effect (Rest in Peace,
 * Leyline of the Void, Dauthi Voidwalker) sends the card to exile while
 * {@code moveToZone(GRAVEYARD)} still reports success, so the transcript claimed
 * a destination the card never reached (board state was correct: both yards
 * empty, 12 cards in exile).
 *
 * <p><b>Contract.</b> Report the ACTUAL destination. Event text only — no rules
 * change. The engine's GameState game log is read here, which requires an LLM
 * seat in the game (its collector enables log accumulation); the stub client
 * never calls a provider.
 */
public class LLMRestInPeaceEventTextTest extends CardTestPlayerBaseLLM {

    /** Answers "0" to every priority prompt — no network. */
    static class PassLLMClient extends LLMClient {
        PassLLMClient(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return new LLMResponse("stub", "0");
        }
    }

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            llmPlayer.injectTestClient(new PassLLMClient(llmPlayer.getLLMConfig()));
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    @Test
    public void restInPeaceLogsExileNotGraveyard() {
        addCard(Zone.BATTLEFIELD, playerA, "Rest in Peace");
        addCard(Zone.BATTLEFIELD, playerB, "Silvercoat Lion");
        setStrictChooseMode(false);

        runCode("move a card to a replaced graveyard", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    Permanent lion = game.getBattlefield().getAllActivePermanents(playerB.getId())
                            .stream().filter(x -> x.getName().equals("Silvercoat Lion"))
                            .findFirst().orElse(null);
                    Assert.assertNotNull(lion);
                    Ability source = new SimpleStaticAbility(Zone.BATTLEFIELD, new GainLifeEffect(1));
                    source.setSourceId(lion.getId());
                    Card card = game.getCard(lion.getId());
                    boolean moved = playerA.moveCardToGraveyardWithInfo(card, source, game, Zone.BATTLEFIELD);
                    Assert.assertTrue("the replacement effect still runs the move", moved);
                    Assert.assertEquals("the card must really be in exile", Zone.EXILED,
                            game.getState().getZone(lion.getId()));

                    String text = mage.util.GraveyardDestinationText.text(
                            card, playerA.getId(), Zone.EXILED);
                    Assert.assertTrue("the event text must name the ACTUAL destination: " + text,
                            text.contains("exile"));
                    Assert.assertTrue("a non-owner mover keeps the owner-neutral wording: " + text,
                            text.startsWith("it into exile"));
                    Assert.assertTrue("a replacement effect must be named: " + text,
                            text.contains("replacement effect"));
                    Assert.assertFalse("the event text must not claim the graveyard: " + text,
                            text.contains("into their graveyard"));
                    Assert.assertFalse("the event text must not claim the owner's graveyard: " + text,
                            text.contains("owner's graveyard"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    /** Without a replacement effect the ordinary graveyard text must stay. */
    @Test
    public void ordinaryGraveyardMoveKeepsItsText() {
        addCard(Zone.BATTLEFIELD, playerB, "Silvercoat Lion");
        setStrictChooseMode(false);

        runCode("move a card to a real graveyard", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    Permanent lion = game.getBattlefield().getAllActivePermanents(playerB.getId())
                            .stream().filter(x -> x.getName().equals("Silvercoat Lion"))
                            .findFirst().orElse(null);
                    Assert.assertNotNull(lion);
                    Ability source = new SimpleStaticAbility(Zone.BATTLEFIELD, new GainLifeEffect(1));
                    source.setSourceId(lion.getId());
                    Card card = game.getCard(lion.getId());
                    // The OWNER moves its own card, so the "their graveyard" branch is used.
                    Assert.assertTrue(playerB.moveCardToGraveyardWithInfo(card, source, game, Zone.BATTLEFIELD));
                    String text = mage.util.GraveyardDestinationText.text(
                            card, playerB.getId(), game.getState().getZone(lion.getId()));
                    Assert.assertEquals("an unreplaced move keeps the exact graveyard text",
                            "into their graveyard", text);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }
}
