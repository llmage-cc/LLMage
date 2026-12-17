package mage.cards.s;

import mage.abilities.Ability;
import mage.abilities.common.SagaAbility;
import mage.abilities.dynamicvalue.common.OpponentsCount;
import mage.abilities.effects.OneShotEffect;
import mage.abilities.effects.common.CreateTokenEffect;
import mage.abilities.effects.common.SacrificeOpponentsEffect;
import mage.cards.CardImpl;
import mage.cards.CardSetInfo;
import mage.constants.CardType;
import mage.constants.Outcome;
import mage.constants.SagaChapter;
import mage.constants.SubType;
import mage.constants.Zone;
import mage.filter.StaticFilters;
import mage.filter.common.FilterCreatureCard;
import mage.game.Game;
import mage.game.permanent.token.KlingonWarriorToken;
import mage.players.Player;
import mage.target.TargetPlayer;

import java.util.UUID;

/**
 * @author jb
 */
public final class SinsOfTheFatherTRC extends CardImpl {

    public SinsOfTheFatherTRC(UUID ownerId, CardSetInfo setInfo) {
        super(ownerId, setInfo, new CardType[]{CardType.ENCHANTMENT}, "{3}{B}{R}");

        this.subtype.add(SubType.SAGA);

        // (As this Saga enters and after your draw step, add a lore counter. Sacrifice after III.)
        SagaAbility sagaAbility = new SagaAbility(this);

        // I -- Each opponent sacrifices a nontoken creature of their choice.
        sagaAbility.addChapterEffect(
                this, SagaChapter.CHAPTER_I, SagaChapter.CHAPTER_I,
                new SacrificeOpponentsEffect(StaticFilters.FILTER_CREATURE_NON_TOKEN)
        );

        // II -- For each opponent, you create a 2/1 red Klingon Warrior creature token with haste.
        sagaAbility.addChapterEffect(
                this, SagaChapter.CHAPTER_II, SagaChapter.CHAPTER_II,
                new CreateTokenEffect(new KlingonWarriorToken(), OpponentsCount.instance)
                        .setText("for each opponent, create a 2/1 red Klingon Warrior creature token with haste")
        );

        // III -- Exile target player's graveyard. Each opponent loses life equal to the number of creature cards exiled this way.
        sagaAbility.addChapterEffect(
                this, SagaChapter.CHAPTER_III, SagaChapter.CHAPTER_III,
                new SinsOfTheFatherTRCEffect(), new TargetPlayer()
        );

        this.addAbility(sagaAbility);
    }

    private SinsOfTheFatherTRC(final SinsOfTheFatherTRC card) {
        super(card);
    }

    @Override
    public SinsOfTheFatherTRC copy() {
        return new SinsOfTheFatherTRC(this);
    }
}

class SinsOfTheFatherTRCEffect extends OneShotEffect {

    private static final FilterCreatureCard filter = new FilterCreatureCard();

    SinsOfTheFatherTRCEffect() {
        super(Outcome.Detriment);
        staticText = "exile target player's graveyard. Each opponent loses life "
                + "equal to the number of creature cards exiled this way";
    }

    private SinsOfTheFatherTRCEffect(final SinsOfTheFatherTRCEffect effect) {
        super(effect);
    }

    @Override
    public SinsOfTheFatherTRCEffect copy() {
        return new SinsOfTheFatherTRCEffect(this);
    }

    @Override
    public boolean apply(Game game, Ability source) {
        Player controller = game.getPlayer(source.getControllerId());
        Player targetPlayer = game.getPlayer(this.getTargetPointer().getFirst(game, source));
        if (controller == null || targetPlayer == null) {
            return false;
        }
        int creatureCards = targetPlayer.getGraveyard().count(filter, game);
        controller.moveCards(targetPlayer.getGraveyard(), Zone.EXILED, source, game);
        for (UUID opponentId : game.getOpponents(source.getControllerId())) {
            Player opponent = game.getPlayer(opponentId);
            if (opponent != null) {
                opponent.loseLife(creatureCards, game, source, false);
            }
        }
        return true;
    }
}
