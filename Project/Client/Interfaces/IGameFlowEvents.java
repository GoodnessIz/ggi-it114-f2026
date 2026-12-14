package Project.Client.Interfaces;

import Project.Common.Phase;

// ggi 12/08/2026 - Milestone 3: phase and round changes (READY shows the ready panel, otherwise the game panel)

/** Phase and round updates used by the game, the roster and the notices panel. */
public interface IGameFlowEvents extends IClientEvents {
    /** Report the authoritative phase, including the return to READY after a session. */
    void onPhaseChanged(Phase phase);

    /** Report the new round. Views that only show phase can omit this callback. */
    default void onRoundChanged(int round) {}
}
