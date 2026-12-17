package org.mage.test.LLM;

import mage.abilities.Ability;
import mage.abilities.common.SimpleStaticAbility;
import mage.abilities.effects.common.GainLifeEffect;
import mage.cards.Card;
import mage.cards.Cards;
import mage.cards.CardsImpl;
import mage.constants.Outcome;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.filter.FilterCard;
import mage.filter.common.FilterCreatureCard;
import mage.game.Game;
import mage.game.permanent.Permanent;
import mage.player.llm.LLMClient;
import mage.player.llm.LLMConfig;
import mage.player.llm.LLMResponse;
import mage.target.common.TargetCardInLibrary;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Regression: the conversation-history compact summary
 * for a surveil must name the decision kind, not the hard-coded
 * {@code "Target: " + sourceName}.
 *
 * <p><b>Defect.</b> {@code presentTargetChoice} is shared by real targeting,
 * the legend rule, London-mulligan bottom picks and surveil. Its compact
 * summary was hard-coded {@code "Target: " + sourceName}
 * ({@code LLMPlayer.java:5730-5732} in the deployed build), which
 * {@code LLMClient.chatConversation} stores as the user turn replayed in the
 * conversation history ({@code LLMClient.java:498-500}). The model then quoted
 * "Target: Raucous Theater" back at a later priority prompt although a surveil
 * is not a targeting decision.</p>
 *
 * <p><b>Fixture.</b> PlayerB is the LLM seat; the test drives
 * {@code chooseTarget(Outcome, Cards, TargetCard, …)} directly so the reason
 * string is controlled ({@code "(Surveil)"} in leg 1). The stub records the
 * compact summary carried with each provider call. Leg 2 pins that a real
 * targeting decision keeps the exact {@code "Target: <source>"} label —
 * valid-path behavior must not change.</p>
 */
public class LLMTargetSummaryTest extends CardTestPlayerBaseLLM {

    /** Prompt + compact summary pair captured from one provider call. */
    static class Exchange {
        final String prompt;
        final String summary;

        Exchange(String prompt, String summary) {
            this.prompt = prompt;
            this.summary = summary;
        }
    }

    /** Records every exchange and answers "1" (all fixture lists have one card). */
    static class SummaryCapturingClient extends LLMClient {
        final List<Exchange> exchanges = new ArrayList<>();

        SummaryCapturingClient(LLMConfig config) {
            super(config);
        }

        @Override
        public LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                            String promptType, Integer turn, String phaseStep,
                                            String effortOverride) {
            return answerFor(fullPrompt, compactSummary);
        }

        @Override
        public LLMResponse chatConversationWithStop(String fullPrompt, String compactSummary,
                                                    String promptType, Integer turn, String phaseStep,
                                                    String effortOverride, String stopSequence) {
            return answerFor(fullPrompt, compactSummary);
        }

        private LLMResponse answerFor(String fullPrompt, String compactSummary) {
            exchanges.add(new Exchange(fullPrompt, compactSummary));
            // Pre-game mulligan (the only other LLM decision in this fixture).
            if (fullPrompt != null && fullPrompt.contains("=== MULLIGAN DECISION ===")) {
                return new LLMResponse("stub thinking", "keep");
            }
            return new LLMResponse("stub thinking", "1");
        }

        /** The compact summary of the direct library-search exchange (a surveil
         *  carries its own "=== SURVEIL ===" header — see LLMPlayer's surveil
         *  prompt fix — so both kinds are matched here). */
        String searchSummary() {
            for (Exchange exchange : exchanges) {
                if (exchange.prompt != null
                        && (exchange.prompt.contains("=== LIBRARY SEARCH ===")
                        || exchange.prompt.contains("=== SURVEIL ==="))) {
                    return exchange.summary;
                }
            }
            return null;
        }
    }

    private SummaryCapturingClient captureClient;

    @Override
    public List<String> getFullSimulatedPlayers() {
        // PlayerB = LLM seat: no priority on PlayerA's turn 1, so the only
        // decision under test is the direct chooseTarget() call.
        return Arrays.asList("PlayerB");
    }

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (getFullSimulatedPlayers().contains(name)) {
            TestLLMPlayer llmPlayer = new TestLLMPlayer(name, RangeOfInfluence.ONE, 0);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")  // fixture policy: flash, never pro
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(false);
            llmPlayer.reconnect();
            // Inject AFTER reconnect — reconnect() replaces the client wholesale.
            captureClient = new SummaryCapturingClient(llmPlayer.getLLMConfig());
            llmPlayer.injectTestClient(captureClient);
            TestPlayer testPlayer = new TestPlayer(llmPlayer);
            testPlayer.setAIPlayer(true);
            return testPlayer;
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    @BeforeClass
    public static void checkLLMAvailable() {
        // Stub-only: no live model call happens.
        Assume.assumeFalse("LLM tests skipped (set -Dxmage.llm.skip=false to run)",
                Boolean.getBoolean("xmage.llm.skip"));
    }

    private TestLLMPlayer llmSeat() {
        return (TestLLMPlayer) ((TestPlayer) playerB).getComputerPlayer();
    }

    private static Card findLibraryCard(Game game, UUID playerId, String name) {
        for (Card card : game.getPlayer(playerId).getLibrary().getCards(game)) {
            if (card.getName().equals(name)) {
                return card;
            }
        }
        return null;
    }

    /** A battlefield permanent as the ability source, so the summary names it. */
    private static Ability sourceHost(Game game, UUID llmId) {
        Permanent host = game.getBattlefield().getAllActivePermanents(llmId).stream()
                .filter(p -> p.getName().equals("Mountain")).findFirst().orElse(null);
        Assert.assertNotNull("setup: Mountain host must be on the LLM battlefield", host);
        Ability source = new SimpleStaticAbility(Zone.BATTLEFIELD, new GainLifeEffect(1));
        source.setSourceId(host.getId());
        return source;
    }

    private Cards singleCardList(Game game, UUID llmId) {
        Card card = findLibraryCard(game, llmId, "Silvercoat Lion");
        Assert.assertNotNull("setup: Silvercoat Lion must be in the LLM library", card);
        Cards cards = new CardsImpl();
        cards.add(card);
        return cards;
    }

    private void setUpBoard() {
        addCard(Zone.BATTLEFIELD, playerB, "Mountain");     // ability source host
        addCard(Zone.LIBRARY, playerB, "Silvercoat Lion");  // the only candidate
    }

    @Test
    public void testSurveilSummaryNamesTheDecisionKind() {
        setUpBoard();

        runCode("drive a surveil-shaped card pick on the LLM seat", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();

                    // Same shape the engine uses for Raucous Theater's surveil:
                    // a TargetCardInLibrary with the "(Surveil)" reason marker.
                    TargetCardInLibrary target = new TargetCardInLibrary(0, 1, new FilterCard());
                    target.withTargetName("up to one card to PUT into your GRAVEYARD (Surveil)");

                    boolean chosen = llm.chooseTarget(Outcome.Benefit, singleCardList(game, llmId),
                            target, sourceHost(game, llmId), game);
                    Assert.assertTrue("the surveil pick must complete", chosen);

                    String summary = captureClient.searchSummary();
                    Assert.assertNotNull("the library-search exchange must have been captured", summary);
                    Assert.assertFalse("a surveil must not be labelled as a targeting decision: "
                            + summary, summary.startsWith("Target: "));
                    Assert.assertTrue("the summary must name the surveil: " + summary,
                            summary.toLowerCase().contains("surveil"));
                    Assert.assertTrue("the summary must keep the source for context: " + summary,
                            summary.contains("Mountain"));
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }

    @Test
    public void testNormalTargetSummaryUnchanged() {
        setUpBoard();

        runCode("drive a creature search on the LLM seat", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, p, game) -> {
                    TestLLMPlayer llm = llmSeat();
                    UUID llmId = llm.getId();

                    TargetCardInLibrary target =
                            new TargetCardInLibrary(0, 1, new FilterCreatureCard("creature card"));
                    boolean chosen = llm.chooseTarget(Outcome.Benefit, singleCardList(game, llmId),
                            target, sourceHost(game, llmId), game);
                    Assert.assertTrue("the creature search must complete", chosen);

                    Assert.assertEquals("real targeting keeps the historical summary shape",
                            "Target: Mountain", captureClient.searchSummary());
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();
    }
}
