package Project.Client.Interfaces;

// ggi 12/08/2026 - Milestone 3: this player's private choice state (never sent to anyone else)

/** Private pick state used by the Rock/Paper/Scissors buttons. */
public interface IGameChoiceEvents extends IClientEvents {
    /**
     * @param myChoice   the option this player locked in this round, or null
     * @param blocked    the option the pick cooldown blocks this round, or null
     * @param sittingOut true when this player is skipped for the current round (away)
     */
    void onChoiceStateChanged(String myChoice, String blocked, boolean sittingOut);
}
