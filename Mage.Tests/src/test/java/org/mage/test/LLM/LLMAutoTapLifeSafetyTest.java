package org.mage.test.LLM;

import mage.abilities.Ability;
import mage.abilities.costs.mana.ManaCost;
import mage.cards.Card;
import mage.constants.PhaseStep;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.permanent.Permanent;
import org.junit.Assert;
import org.junit.Test;
import org.mage.test.player.TestLLMPlayer;
import org.mage.test.player.TestPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The NO-PLAN auto-tap must never pay life the seat cannot
 * afford.
 *
 * <p>Bug (observed in one game on a deployed engine): the model
 * chose a cast, its mana plan ({@code 1 mana:L1}) lived only in the promoted
 * reasoning and never reached {@code pendingManaPlan}, so
 * {@code LLMPlayer.playMana} fell through to {@code ComputerPlayer}'s heuristic
 * tapper. That tapper orders producers by cost-fit only — it has no notion of a
 * source that costs life — and picked {@code Ancient Tomb} at 1 life. The damage
 * effect killed the seat on a cast the model had every right to make.
 *
 * <p>Contract pinned here:
 * <ul>
 *   <li>{@link #castsThroughTheBasicLandNotAncientTombAtOneLife()}: with a basic
 *       land that can pay the pip, the auto-tap uses it; Ancient Tomb stays
 *       untapped and the seat keeps its 1 life.</li>
 *   <li>{@link #declinesTheCastWhenOnlyAncientTombCanPayAtOneLife()}: with no
 *       non-lethal source able to pay, the cast is <b>declined</b>
 *       ({@code playMana} returns false → the engine rolls the cast back) rather
 *       than auto-killing the seat.</li>
 *   <li>{@link #explicitPlanStillWinsAtOneLife()} and
 *       {@link #explicitPlanMayStillNameAncientTomb()} {@code pendingManaPlan}
 *       is untouched by the safety pass: a plan is honoured as before, including
 *       one that names Ancient Tomb when the payment is survivable.</li>
 * </ul>
 *
 * <p>No product code is changed by this test; it drives the production cast path
 * ({@code PlayerImpl.playCard} → {@code ManaCostsImpl.pay} → {@code playMana}).
 */
public class LLMAutoTapLifeSafetyTest extends CardTestPlayerBaseLLM {

    /** {1} artifact — a single GENERIC pip, so both lands can pay it. */
    private static final String SPELL = "Bonesplitter";
    /** "{T}: Add {C}{C}. Ancient Tomb deals 2 damage to you." */
    private static final String TOMB = "Ancient Tomb";
    /** "{T}: Add {G}." (green pays a generic pip) */
    private static final String BASIC = "Forest";

    /** One line per playMana call: which branch ran, and what it left behind. */
    static final List<String> trace = new ArrayList<>();
    /** Result of the production cast call. */
    static Boolean castReturned = null;

    /**
     * LLM seat that exposes the protected {@code pendingManaPlan} (documented as
     * "protected for test-subclass access") and records the playMana branch, so a
     * test can tell the plan path from the new no-plan safety pass.
     */
    static class LifeSafeLLMPlayer extends TestLLMPlayer {

        LifeSafeLLMPlayer(String name) {
            super(name, RangeOfInfluence.ONE, 0);
        }

        /** Production cast path with an explicit mana plan armed (or null = no plan). */
        boolean castForTest(Card card, List<UUID> plan, Game game) {
            pendingManaPlan = plan == null ? null : new ArrayList<>(plan);
            try {
                return playCard(card, game, false, null);
            } finally {
                pendingManaPlan = null;
            }
        }

        @Override
        public boolean playMana(Ability ability, ManaCost unpaid, String promptText, Game game) {
            boolean hasPlan = pendingManaPlan != null && !pendingManaPlan.isEmpty();
            trace.add((hasPlan ? "plan" : "no-plan") + " unpaid=[" + unpaid + "] life=" + getLife());
            boolean paid = super.playMana(ability, unpaid, promptText, game);
            trace.add("  -> paid=" + paid + " life=" + getLife() + " tapped=[" + tappedLands(game) + "]");
            return paid;
        }

        private String tappedLands(Game game) {
            return game.getBattlefield().getAllActivePermanents(getId()).stream()
                    .filter(p -> p.isLand(game) && p.isTapped())
                    .map(Permanent::getName)
                    .collect(Collectors.joining(", "));
        }
    }

    @Override
    protected TestPlayer createPlayer(String name, RangeOfInfluence rangeOfInfluence) {
        if (name.equals("PlayerA")) {
            LifeSafeLLMPlayer llmPlayer = new LifeSafeLLMPlayer(name);
            llmPlayer.getLLMConfig()
                    .apiEndpoint("http://localhost:11434/v1/chat/completions")
                    .model("deepseek-v4-flash:cloud")
                    .temperature(0.0)
                    .maxTokens(65536)
                    .timeoutSeconds(120)
                    .deckAssessmentEnabled(false)
                    .verboseLogging(true);
            llmPlayer.reconnect();
            llmPlayer.injectTestClient(new PassLLMClient(llmPlayer.getLLMConfig()));
            // NOT setAIPlayer(true): no LLM priority decisions, only the scripted
            // casts below, so the run is deterministic and network-free.
            return new TestPlayer(llmPlayer);
        }
        return super.createPlayer(name, rangeOfInfluence);
    }

    /** Answers "0" (pass priority) to everything — no network. */
    static class PassLLMClient extends mage.player.llm.LLMClient {
        PassLLMClient(mage.player.llm.LLMConfig config) { super(config); }

        @Override
        public mage.player.llm.LLMResponse chatConversation(String fullPrompt, String compactSummary,
                                                            String promptType, Integer turn, String phaseStep,
                                                            String effortOverride) {
            return new mage.player.llm.LLMResponse("stub", "0");
        }
    }

    private static LifeSafeLLMPlayer llm(TestPlayer p) {
        return (LifeSafeLLMPlayer) p.getComputerPlayer();
    }

    private static Card findInHand(TestPlayer player, Game game, String name) {
        for (Card card : player.getHand().getCards(game)) {
            if (name.equals(card.getName())) {
                return card;
            }
        }
        return null;
    }

    private static Permanent findPermanent(Game game, UUID playerId, String name) {
        for (Permanent permanent : game.getBattlefield().getAllActivePermanents(playerId)) {
            if (name.equals(permanent.getName())) {
                return permanent;
            }
        }
        return null;
    }

    private boolean isTapped(String name) {
        Permanent permanent = findPermanent(currentGame, playerA.getId(), name);
        return permanent != null && permanent.isTapped();
    }

    private long onBattlefield(String name) {
        return currentGame.getBattlefield().getAllActivePermanents(playerA.getId()).stream()
                .filter(p -> name.equals(p.getName()))
                .count();
    }

    // ------------------------------------------------------------------
    // 1. A safe source exists: pay from it, never from Ancient Tomb.
    // ------------------------------------------------------------------
    @Test
    public void castsThroughTheBasicLandNotAncientTombAtOneLife() {
        setLife(playerA, 1);
        addCard(Zone.BATTLEFIELD, playerA, TOMB, 1);
        addCard(Zone.BATTLEFIELD, playerA, BASIC, 1);
        addCard(Zone.HAND, playerA, SPELL, 1);

        setStrictChooseMode(false);  // the cast itself is scripted; nothing else to answer
        trace.clear();
        castReturned = null;

        runCode("cast " + SPELL + " with no mana plan", 1, PhaseStep.PRECOMBAT_MAIN, playerA,
                (info, player, game) -> {
                    Card spell = findInHand(playerA, game, SPELL);
                    Assert.assertNotNull("test setup: " + SPELL + " must be in hand", spell);
                    castReturned = llm(playerA).castForTest(spell, null, game);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        String state = "castReturned=" + castReturned + " life=" + playerA.getLife()
                + " tombTapped=" + isTapped(TOMB) + " basicTapped=" + isTapped(BASIC)
                + " battlefield=" + onBattlefield(SPELL) + " trace=" + trace;

        Assert.assertEquals("the {1} must be paid from the basic land, not declined: " + state,
                Boolean.TRUE, castReturned);
        Assert.assertFalse("Ancient Tomb must stay untapped — tapping it at 1 life deals 2 "
                + "damage and the seat loses the game. " + state, isTapped(TOMB));
        Assert.assertEquals("the seat must still be at 1 life — the auto-tap must not pay life "
                + "it cannot afford. " + state, 1, playerA.getLife());
        Assert.assertTrue("the basic land must be the source that paid the pip. " + state,
                isTapped(BASIC));
        Assert.assertEquals(SPELL + " must have resolved onto the battlefield. " + state,
                1, onBattlefield(SPELL));
    }

    // ------------------------------------------------------------------
    // 2. Only a lethal source can pay: decline the cast.
    // ------------------------------------------------------------------
    @Test
    public void declinesTheCastWhenOnlyAncientTombCanPayAtOneLife() {
        setLife(playerA, 1);
        addCard(Zone.BATTLEFIELD, playerA, TOMB, 1);
        addCard(Zone.HAND, playerA, SPELL, 1);

        setStrictChooseMode(false);
        trace.clear();
        castReturned = null;

        runCode("cast " + SPELL + " with Ancient Tomb as the only source", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, player, game) -> {
                    Card spell = findInHand(playerA, game, SPELL);
                    Assert.assertNotNull("test setup: " + SPELL + " must be in hand", spell);
                    castReturned = llm(playerA).castForTest(spell, null, game);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        String state = "castReturned=" + castReturned + " life=" + playerA.getLife()
                + " tombTapped=" + isTapped(TOMB) + " inHand=" + (findInHand(playerA, currentGame, SPELL) != null)
                + " battlefield=" + onBattlefield(SPELL) + " trace=" + trace;

        Assert.assertEquals("with Ancient Tomb as the only source at 1 life the seat must DECLINE "
                + "the cast (playMana returns false and the engine rolls it back), not pay 2 life "
                + "it does not have. " + state, Boolean.FALSE, castReturned);
        Assert.assertFalse("Ancient Tomb must stay untapped — paying 2 life at 1 life loses the "
                + "game. " + state, isTapped(TOMB));
        Assert.assertEquals("the seat must still be at 1 life. " + state, 1, playerA.getLife());
        Assert.assertNotNull("the declined cast must leave the card in hand. " + state,
                findInHand(playerA, currentGame, SPELL));
        Assert.assertEquals("the declined cast must not resolve. " + state, 0, onBattlefield(SPELL));
    }

    // ------------------------------------------------------------------
    // 3. An explicit plan still wins: the plan path is not the safety pass.
    // ------------------------------------------------------------------
    @Test
    public void explicitPlanStillWinsAtOneLife() {
        setLife(playerA, 1);
        addCard(Zone.BATTLEFIELD, playerA, TOMB, 1);
        addCard(Zone.BATTLEFIELD, playerA, BASIC, 1);
        addCard(Zone.HAND, playerA, SPELL, 1);

        setStrictChooseMode(false);
        trace.clear();
        castReturned = null;

        runCode("cast " + SPELL + " with the plan naming the basic land", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, player, game) -> {
                    Card spell = findInHand(playerA, game, SPELL);
                    Assert.assertNotNull("test setup: " + SPELL + " must be in hand", spell);
                    Permanent basic = findPermanent(game, playerA.getId(), BASIC);
                    Assert.assertNotNull("test setup: " + BASIC + " must be on the battlefield", basic);
                    List<UUID> plan = new ArrayList<>();
                    plan.add(basic.getId());
                    castReturned = llm(playerA).castForTest(spell, plan, game);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        String state = "castReturned=" + castReturned + " life=" + playerA.getLife()
                + " tombTapped=" + isTapped(TOMB) + " basicTapped=" + isTapped(BASIC)
                + " trace=" + trace;

        Assert.assertEquals("a cast backed by an explicit mana plan must still succeed: " + state,
                Boolean.TRUE, castReturned);
        Assert.assertTrue("the explicit plan must be the branch that ran, not the no-plan safety "
                + "pass. " + state, !trace.isEmpty() && trace.get(0).startsWith("plan"));
        Assert.assertTrue("the plan's land must be the one tapped. " + state, isTapped(BASIC));
        Assert.assertFalse("Ancient Tomb must stay untapped. " + state, isTapped(TOMB));
        Assert.assertEquals("the seat must still be at 1 life. " + state, 1, playerA.getLife());
    }

    // ------------------------------------------------------------------
    // 4. The plan path may still choose a life source — it is unchanged.
    // ------------------------------------------------------------------
    @Test
    public void explicitPlanMayStillNameAncientTomb() {
        setLife(playerA, 3);  // Ancient Tomb's 2 damage is survivable here
        addCard(Zone.BATTLEFIELD, playerA, TOMB, 1);
        addCard(Zone.BATTLEFIELD, playerA, BASIC, 1);
        addCard(Zone.HAND, playerA, SPELL, 1);

        setStrictChooseMode(false);
        trace.clear();
        castReturned = null;

        runCode("cast " + SPELL + " with the plan naming Ancient Tomb", 1, PhaseStep.PRECOMBAT_MAIN,
                playerA, (info, player, game) -> {
                    Card spell = findInHand(playerA, game, SPELL);
                    Assert.assertNotNull("test setup: " + SPELL + " must be in hand", spell);
                    Permanent tomb = findPermanent(game, playerA.getId(), TOMB);
                    Assert.assertNotNull("test setup: " + TOMB + " must be on the battlefield", tomb);
                    List<UUID> plan = new ArrayList<>();
                    plan.add(tomb.getId());
                    castReturned = llm(playerA).castForTest(spell, plan, game);
                });

        setStopAt(1, PhaseStep.END_TURN);
        execute();

        String state = "castReturned=" + castReturned + " life=" + playerA.getLife()
                + " tombTapped=" + isTapped(TOMB) + " basicTapped=" + isTapped(BASIC)
                + " trace=" + trace;

        Assert.assertEquals("the explicit plan path is unchanged and must still cast: " + state,
                Boolean.TRUE, castReturned);
        Assert.assertTrue("the plan's Ancient Tomb must be the source tapped — the safety pass "
                + "must not substitute its own choice for an explicit plan. " + state,
                isTapped(TOMB));
        Assert.assertFalse("the basic land must not be tapped. " + state, isTapped(BASIC));
        Assert.assertEquals("Ancient Tomb's 2 damage must be paid from the 3 starting life. "
                + state, 1, playerA.getLife());
    }
}
