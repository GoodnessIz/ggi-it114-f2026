package Project.Client.Interfaces;

// ggi 12/08/2026 - Milestone 3: the two creator settings (project additions) as accepted by the server

/** Session settings used by the ready panel and by the choice buttons. */
public interface IGameSettingsEvents extends IClientEvents {
    /**
     * @param extended Lizard and Spock are enabled (project addition 1)
     * @param cooldown a player cannot repeat last round's pick (project addition 2)
     */
    void onSettingsChanged(boolean extended, boolean cooldown);
}
