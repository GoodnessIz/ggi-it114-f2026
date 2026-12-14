package Project.Common;

public abstract class Constants {
    public static final String COMMAND_TRIGGER = "[cmd]";
    public static final long DEFAULT_CLIENT_ID = -1L;
    public static final int SETUP_TIMEOUT_MS = 3000;

    // ggi 12/08/2026 - Milestone 3: connection screen defaults and session-creator setting names
    public static final int DEFAULT_PORT = 3000;
    public static final int MIN_PORT = 1;
    public static final int MAX_PORT = 65_535;
    /** Setting name (creator only): adds Lizard (l) and Spock (k) to Rock/Paper/Scissors. */
    public static final String SETTING_EXTENDED = "extended";
    /** Setting name (creator only): a player may not pick the same option two rounds in a row. */
    public static final String SETTING_COOLDOWN = "cooldown";

    // ggi 11/25/2026 - Milestone 2 game settings
    /** Print each received payload before routing it (TIMER ticks are skipped). */
    public static final boolean LOG_PAYLOADS = true;
    /** Fewest ready players needed to start a session (a ring needs two). */
    public static final int MIN_PLAYERS = 2;
    /** Seconds the ready check stays open after the first /ready. */
    public static final int READY_CHECK_SECONDS = 30;
    /** Seconds players have to /pick each round. */
    public static final int ROUND_SECONDS = 30;
    /** Pause after battle results before the next round starts. */
    public static final int ROUND_BREAK_SECONDS = 3;
}
