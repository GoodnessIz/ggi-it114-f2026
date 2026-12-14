package Project.Client.Interfaces;

import Project.Common.User;
import java.util.List;

// ggi 12/08/2026 - Milestone 3: roster updates for the user list, ready count and control state

/** Public roster updates for the player list and game controls. */
public interface IPlayerEvents extends IClientEvents {
    /**
     * Deliver public User copies and the local ID. The list is already sorted: points high to low,
     * ties by client ID. Views read the copies for display and must not re-sort differently.
     */
    void onPlayersChanged(long clientId, List<User> players);
}
