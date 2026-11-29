package Project.Common;

// ggi 11/25/2026 - Milestone 2: stages of a Rock Paper Scissors session

/**
 * Stage of the Rock Paper Scissors session.
 * GameServer owns the authoritative value; clients keep a display copy so
 * they can give immediate feedback on /ready and /pick.
 */
public enum Phase {
    
    READY,
    
    CHOOSING,
    
    RESOLVING
}
