package mage.filter.predicate.other;

import mage.abilities.keyword.PowerUpAbility;
import mage.filter.predicate.Predicate;
import mage.game.Game;
import mage.game.stack.StackObject;

/**
 * Retained for save compatibility only.
 * <p>
 * Upstream removed this predicate in 1.4.63V2 (the mechanic now uses
 * {@link AbilityClassPredicate} plus {@link PowerUpAbility}), but retained .game
 * saves can still carry the enum constant by name; deleting the type would make
 * those saves unloadable and would leave a manifest row that no longer resolves.
 *
 * TODO(shim): expires=2027-12-31 Delete this enum once no retained replay corpus contains it.
 */
public enum PowerUpAbilityPredicate implements Predicate<StackObject> {
    instance;

    @Override
    public boolean apply(StackObject input, Game game) {
        return input.getStackAbility() instanceof PowerUpAbility;
    }
}
