package Project.Common;

/**
 * Identifies the request, response, or event carried by a Payload.
 * Client and ServerThread processPayload() methods use it to choose a handler.
 */
public enum PayloadType {
    MESSAGE,
    REVERSE,
    USERS,
    DISCONNECT,
    CLIENT_CONNECT,
    CLIENT_ID,
    SERVER_JOIN,
    SERVER_LEAVE,
    SERVER_SYNC,

    // ggi 11/25/2026 - Milestone 2 Rock Paper Scissors payload types
    /** client->server: ready request; server->clients: BoolPayload ready/participant status. */
    READY,
    /** server->clients: current Phase name in message. */
    PHASE,  
    /** server->clients: round number in message. */
    ROUND,
    /** server->clients: seconds left in the action window (not logged; repeats). */
    TIMER,
    /** client->server: "r"/"p"/"s"; server->owner only: the confirmed choice. */
    PICK,
    /** server->clients: BoolPayload, a player has (not) chosen; the option is never sent. */
    CHOICE_SUBMITTED,
    /** server->clients: BoolPayload elimination status for one player. */
    ELIMINATED,
    /** server->clients: PointsPayload with one player's authoritative score. */
    POINTS,
    /** server->clients: one revealed matchup result line. */
    BATTLE,
    /** server->clients: result and score-sorted final board. */
    GAME_OVER,
    /** server->clients: clear all local game state (instead of many empty values). */
    RESET,

    // ggi 12/08/2026 - Milestone 3 UI, away/spectator and project-addition payload types
    /** client->server: BoolPayload requesting away (true) or back (false); server->clients: the accepted status. */
    AWAY,
    /** server->clients: payload clientId is the session creator (the first ready-check caller), or -1 for none. */
    CREATOR,
    /** client->server: BoolPayload setting change request; server->clients: the accepted value. Setting name is in the message. */
    SETTING,
    /** server->owner only: option this player may not pick this round because of the cooldown ("" = none). */
    COOLDOWN
}
