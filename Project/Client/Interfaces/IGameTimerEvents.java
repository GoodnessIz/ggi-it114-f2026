package Project.Client.Interfaces;

// ggi 12/08/2026 - Milestone 3: countdown start/resync values from the server

/** Countdown updates used by the game events panel. */
public interface IGameTimerEvents extends IClientEvents {
    /** Report remaining milliseconds from the server, or zero to clear the countdown. */
    void onTimerChanged(int remainingMillis);
}
