package Project.Common;

/**
 * Ordinary identity data for one connected user.
 * ServerThread holds this record; Server uses it for recipients and user lists.
 * Payloads may carry the record between Client and ServerThread.
 */
public class User implements java.io.Serializable {
    private final long clientId;
    private final String clientName;

    // ggi 11/25/2026 - Milestone 2 game state.
    // The server-side copy is authoritative; a client's copy is a display cache.
    // All game fields are transient so a User sent in SERVER_SYNC never leaks
    // another player's secret choice; game state travels only in game payloads.
    private transient boolean ready = false;      // ready / participant in the session
    private transient boolean eliminated = false;
    private transient int points = 0;
    private transient String choice = null;       // "r", "p", "s"; "?" on clients = chosen but hidden

    // ggi 12/08/2026 - Milestone 3 state. Also transient: it travels only in AWAY/CREATOR/COOLDOWN payloads.
    // away is NOT cleared by resetGameState(): going away is the user's own status and outlives a session.
    private transient boolean away = false;
    private transient boolean creator = false;    // true for the session creator (first ready-check caller)
    private transient String previousChoice = null; // last round's pick; drives the pick cooldown (server side)

    public User(long clientId, String clientName) {
        this.clientId = clientId;
        this.clientName = clientName;
    }

    public long getClientId() {
        return clientId;
    }

    public String getClientName() {
        return clientName;
    }

    public String getDisplayName() {
        return (clientName == null ? "Client" : clientName) + "#" + clientId;
    }

    public boolean isReady() {
        return ready;
    }

    public void setReady(boolean ready) {
        this.ready = ready;
    }

    public boolean isEliminated() {
        return eliminated;
    }

    public void setEliminated(boolean eliminated) {
        this.eliminated = eliminated;
    }

    public int getPoints() {
        return points;
    }

    public void setPoints(int points) {
        this.points = points;
    }

    /** Adds points earned in one round to the running total. */
    public void addPoints(int earned) {
        this.points += earned;
    }

    public String getChoice() {
        return choice;
    }

    public void setChoice(String choice) {
        this.choice = choice;
    }

    /** True once this player has locked in a choice for the current round. */
    public boolean hasChosen() {
        return choice != null;
    }

    /** True while this user has marked themselves away (kept in the session, skipped each round). */
    public boolean isAway() {
        return away;
    }

    public void setAway(boolean away) {
        this.away = away;
    }

    /** True for the session creator, the only user allowed to change the session settings. */
    public boolean isCreator() {
        return creator;
    }

    public void setCreator(boolean creator) {
        this.creator = creator;
    }

    /** The option this user picked last round (null if none); the cooldown blocks picking it again. */
    public String getPreviousChoice() {
        return previousChoice;
    }

    public void setPreviousChoice(String previousChoice) {
        this.previousChoice = previousChoice;
    }

    /** This Clears all game state so the next session starts clean (away status is kept on purpose) */
    public void resetGameState() {
        ready = false;
        eliminated = false;
        points = 0;
        choice = null;
        creator = false;
        previousChoice = null;
    }

    @Override
    public String toString() {
        return getDisplayName();
    }
}
