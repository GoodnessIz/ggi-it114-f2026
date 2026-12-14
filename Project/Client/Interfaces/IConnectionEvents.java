package Project.Client.Interfaces;

// ggi 12/08/2026 - Milestone 3: lets the window switch between the connection screen and the game screen

/** Connection events used by the window to set its title and choose a screen. */
public interface IConnectionEvents extends IClientEvents {
    /** Report the accepted name on connection, or an empty name on disconnect. */
    void onConnectionChanged(boolean connected, String clientName);
}
