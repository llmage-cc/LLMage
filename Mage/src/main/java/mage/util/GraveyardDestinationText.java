package mage.util;

import mage.cards.Card;
import mage.constants.Zone;

import java.util.Locale;
import java.util.UUID;

public final class GraveyardDestinationText {

    private GraveyardDestinationText() {
    }

    /**
     * Event-text destination phrase for {@link mage.players.PlayerImpl#moveCardToGraveyardWithInfo}.
     * Reports the zone the card ACTUALLY reached: a replacement effect can send
     * it to exile (Rest in Peace, Leyline of the Void, Dauthi Voidwalker) while
     * the move itself still succeeds, and the old fixed text claimed "into their
     * graveyard" for a card that never went there. Event text only.
     *
     * @param actualZone the card's zone after the move (null when unknown —
     *                   treated as the ordinary graveyard)
     */
    public static String text(Card card, UUID moverId, Zone actualZone) {
        if (actualZone == null || actualZone == Zone.GRAVEYARD) {
            return card.isOwnedBy(moverId)
                    ? "into their graveyard"
                    : "it into its owner's graveyard";
        }
        String destination = actualZone == Zone.EXILED
                ? "exile (a replacement effect sent it there instead of a graveyard)"
                : actualZone.toString().toLowerCase(Locale.ENGLISH)
                        + " (a replacement effect sent it there instead of a graveyard)";
        return (card.isOwnedBy(moverId) ? "into " : "it into ") + destination;
    }
}
