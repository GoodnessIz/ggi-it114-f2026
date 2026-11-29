package Project.Server;

import Project.Common.Constants;
import Project.Common.Phase;
import Project.Common.User;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

// ggi 11/25/2026 - Milestone 2: Rock Paper Scissors

/**
 * </p>
 * Rule choices: elimination happens on a player's ATTACK check (each player
 * attacks the next player in the ring: A-B, B-C, C-A). Every winning attack or
 * defense check earns 1 point. A tie earns nothing and eliminates no one.
 * With two players left there is one battle and the loser is eliminated.
 */
public class GameServer {
    private final Server server;
    private final Object lock;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "GameServer-timer");
        t.setDaemon(true);
        return t;
    });

    /** Ready-participant map: ready users during the ready check; the session's players after it. */
    private final Map<Long, ServerThread> readyParticipants = new LinkedHashMap<>();
    private final List<ScheduledFuture<?>> timers = new ArrayList<>();
    private ScheduledFuture<?> readyTimer = null;
    private Phase phase = Phase.READY;
    private int round = 0;
    /** Incremented on every session start/reset so stale timer tasks do nothing. */
    private int sessionToken = 0;

    /** @param server the connection owner used for recipient selection and as the game lock */
    protected GameServer(Server server) {
        this.server = server;
        this.lock = server;
    }

    // ------------------------------------------------------------------
    // Ready check
    // ------------------------------------------------------------------

    /**
     * Handles a client's /ready request from ServerThread.processReady().
     * The first ready user opens a timed ready check; the session starts when the
     * timer ends with enough players, or early when every connected user is ready.
     *
     * @param sender the requesting connection
     */
    protected void handleReady(ServerThread sender) {
        synchronized (lock) {
            User user = sender.getUser();
            if (phase != Phase.READY) {
                reject(sender, "A session is in progress; wait for it to finish before /ready");
                return;
            }
            if (user.isReady()) {
                reject(sender, "You are already ready");
                return;
            }
            user.setReady(true);
            readyParticipants.put(sender.getClientId(), sender);
            log(sender.getDisplayName() + " is ready (" + readyParticipants.size() + "/"
                    + server.getConnectedCount() + ")");
            long id = sender.getClientId();
            server.broadcast(recipient -> recipient.sendReady(id, true));

            if (readyTimer == null && !scheduler.isShutdown()) {
                int token = sessionToken;
                readyTimer = scheduler.schedule(() -> onReadyCheckExpired(token),
                        Constants.READY_CHECK_SECONDS, TimeUnit.SECONDS);
                notice(sender.getDisplayName() + " started a ready check. Type /ready within "
                        + Constants.READY_CHECK_SECONDS + "s (at least " + Constants.MIN_PLAYERS
                        + " players needed)");
                server.broadcast(recipient -> recipient.sendTimer(Constants.READY_CHECK_SECONDS));
            }
            startIfEveryoneReady();
        }
    }

    /** Starts early when all connected users are ready and the minimum is met. */
    private void startIfEveryoneReady() {
        if (phase == Phase.READY && readyParticipants.size() >= Constants.MIN_PLAYERS
                && readyParticipants.size() == server.getConnectedCount()) {
            onSessionStart();
        }
    }

    /** Ready-check timer callback: start with enough players, otherwise cancel the check. */
    private void onReadyCheckExpired(int token) {
        synchronized (lock) {
            if (token != sessionToken || phase != Phase.READY) {
                return;
            }
            readyTimer = null;
            if (readyParticipants.size() >= Constants.MIN_PLAYERS) {
                onSessionStart();
            } else {
                notice("Ready check expired: " + readyParticipants.size() + " ready, "
                        + Constants.MIN_PLAYERS + " needed. Type /ready to try again.");
                resetSession();
            }
        }
    }

    // ------------------------------------------------------------------
    // Session and round lifecycle
    // ------------------------------------------------------------------

    /** Locks in the ready players as participants, resets their scores, and starts round 1. */
    private void onSessionStart() {
        cancelReadyTimer();
        sessionToken++;
        round = 0;
        List<ServerThread> players = new ArrayList<>(readyParticipants.values());
        players.sort(Comparator.comparingLong(ServerThread::getClientId)); // stable ring order
        readyParticipants.clear();
        for (ServerThread player : players) {
            readyParticipants.put(player.getClientId(), player);
            User u = player.getUser();
            u.setPoints(0);
            u.setEliminated(false);
            u.setChoice(null);
        }
        StringBuilder ring = new StringBuilder();
        for (ServerThread p : players) {
            ring.append(p.getDisplayName()).append(" -> ");
        }
        ring.append(players.get(0).getDisplayName());
        log("Session started: " + ring);
        notice("Session started with " + players.size() + " players. Ring: " + ring);
        for (ServerThread p : players) {
            long id = p.getClientId();
            server.broadcast(recipient -> recipient.sendPoints(id, 0));
        }
        // Multicast: tell non-ready users they are observing this session.
        server.multicast(recipient -> !readyParticipants.containsKey(recipient.getClientId()),
                recipient -> recipient.sendMessage(Constants.DEFAULT_CLIENT_ID,
                        "You were not ready, so you are spectating this session"));
        onRoundStart();
    }

    /** Clears remaining players' choices, enters the choosing phase, and starts the round timer. */
    private void onRoundStart() {
        round++;
        for (ServerThread p : activePlayers()) {
            p.getUser().setChoice(null);
        }
        changePhase(Phase.CHOOSING);
        int thisRound = round;
        log("Round " + round + " started; " + activePlayers().size() + " players choosing");
        server.broadcast(recipient -> recipient.sendRound(thisRound));
        server.broadcast(recipient -> recipient.sendTimer(Constants.ROUND_SECONDS));
        for (int warning : new int[] { 10, 5 }) {
            if (Constants.ROUND_SECONDS > warning) {
                schedule(Constants.ROUND_SECONDS - warning, () -> {
                    if (phase == Phase.CHOOSING && round == thisRound) {
                        server.broadcast(recipient -> recipient.sendTimer(warning));
                    }
                });
            }
        }
        schedule(Constants.ROUND_SECONDS, () -> {
            if (phase == Phase.CHOOSING && round == thisRound) {
                onRoundEnd("time expired");
            }
        });
    }

    /**
     * Handles a client's /pick request from ServerThread.processPick().
     * Rejections go only to the sender; a valid choice is stored on the User,
     * unicast to its owner, and announced to everyone without the option.
     *
     * @param sender the requesting connection
     * @param choice the requested option text
     */
    protected void handlePick(ServerThread sender, String choice) {
        synchronized (lock) {
            String option = choice == null ? "" : choice.trim().toLowerCase();
            User user = sender.getUser();
            if (phase != Phase.CHOOSING) {
                reject(sender, "You can only /pick during the choosing phase (current phase: " + phase + ")");
                return;
            }
            if (!readyParticipants.containsKey(sender.getClientId())) {
                reject(sender, "You are not a participant in this session; you are spectating");
                return;
            }
            if (user.isEliminated()) {
                reject(sender, "You are eliminated and cannot pick");
                return;
            }
            if (user.hasChosen()) {
                reject(sender, "You already picked this round");
                return;
            }
            if (!option.matches("[rps]")) {
                reject(sender, "Invalid choice '" + option + "'; use /pick r, /pick p, or /pick s");
                return;
            }
            user.setChoice(option);
            log(sender.getDisplayName() + " picked " + fullName(option) + " (hidden from others)");
            long id = sender.getClientId();
            server.unicast(sender, recipient -> recipient.sendPick(option));
            server.broadcast(recipient -> recipient.sendChoiceSubmitted(id, true));

            if (allActivePlayersChose()) {
                onRoundEnd("all players picked");
            }
        }
    }

    /**
     * Closes the round once: eliminates players who missed their pick, then
     * resolves ring battles from one snapshot and applies points and eliminations
     * afterwards so iteration order cannot change results.
     *
     * @param reason why the action window closed, shown to clients
     */
    private void onRoundEnd(String reason) {
        if (phase != Phase.CHOOSING) {
            return; // the timer and the last pick can race; only the first closes the round
        }
        cancelTimers();
        changePhase(Phase.RESOLVING);
        log("Round " + round + " closed: " + reason);
        notice("Round " + round + " closed: " + reason);

        // 1) Missed choices (Milestone 3 will skip away users here).
        for (ServerThread p : activePlayers()) {
            if (!p.getUser().hasChosen()) {
                p.getUser().setEliminated(true);
                long id = p.getClientId();
                String line = p.getDisplayName() + " did not pick in time and is eliminated";
                server.broadcast(recipient -> recipient.sendBattle(line));
                server.broadcast(recipient -> recipient.sendEliminated(id, true));
            }
        }

        // 2) Snapshot of the ring and choices before any battle result is applied.
        List<ServerThread> ring = activePlayers();
        Map<Long, String> picks = new HashMap<>();
        Map<Long, ServerThread> byId = new HashMap<>();
        for (ServerThread p : ring) {
            picks.put(p.getClientId(), p.getUser().getChoice());
            byId.put(p.getClientId(), p);
        }
        int n = ring.size();
        int battles = n == 2 ? 1 : (n >= 3 ? n : 0);
        Map<Long, Integer> earned = new LinkedHashMap<>();
        Set<Long> knockedOut = new LinkedHashSet<>();
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < battles; i++) {
            ServerThread attacker = ring.get(i);
            ServerThread defender = ring.get((i + 1) % n);
            String a = picks.get(attacker.getClientId());
            String d = picks.get(defender.getClientId());
            int result = compare(a, d);
            String outcome;
            if (result > 0) {
                earned.merge(attacker.getClientId(), 1, Integer::sum);
                outcome = attacker.getDisplayName() + " wins the attack (+1)";
                if (n == 2) {
                    knockedOut.add(defender.getClientId());
                    outcome += "; " + defender.getDisplayName() + " is eliminated";
                }
            } else if (result < 0) {
                earned.merge(defender.getClientId(), 1, Integer::sum);
                knockedOut.add(attacker.getClientId());
                outcome = defender.getDisplayName() + " wins the defense (+1); "
                        + attacker.getDisplayName() + " is eliminated";
            } else {
                outcome = "tie - no points, no elimination";
            }
            lines.add(String.format("Battle: %s (%s) attacks %s (%s) -> %s",
                    attacker.getDisplayName(), fullName(a), defender.getDisplayName(), fullName(d), outcome));
        }
        if (battles == 0) {
            lines.add("No battles this round (fewer than 2 players picked)");
        }

        // 3) Apply the snapshot's results.
        for (String line : lines) {
            log(line);
            server.broadcast(recipient -> recipient.sendBattle(line));
        }
        for (Map.Entry<Long, Integer> entry : earned.entrySet()) {
            ServerThread p = byId.get(entry.getKey());
            p.getUser().addPoints(entry.getValue());
            long id = p.getClientId();
            int total = p.getUser().getPoints();
            server.broadcast(recipient -> recipient.sendPoints(id, total));
        }
        for (long id : knockedOut) {
            byId.get(id).getUser().setEliminated(true);
            server.broadcast(recipient -> recipient.sendEliminated(id, true));
        }

        checkSurvivors();
    }

    /** One survivor wins, zero is a tie, more than one plays another round after a short pause. */
    private void checkSurvivors() {
        List<ServerThread> alive = activePlayers();
        if (alive.size() == 1) {
            onSessionEnd(alive.get(0).getDisplayName() + " is the last player standing and wins!");
        } else if (alive.isEmpty()) {
            onSessionEnd("No survivors - the session is a tie!");
        } else {
            notice(alive.size() + " players remain. Next round in " + Constants.ROUND_BREAK_SECONDS + "s");
            schedule(Constants.ROUND_BREAK_SECONDS, () -> {
                if (phase == Phase.RESOLVING) {
                    onRoundStart();
                }
            });
        }
    }

    /**
     * Reports the result and a score-sorted final board, then resets the
     * server and clients without disconnecting anyone.
     *
     * @param result the win or tie message
     */
    private void onSessionEnd(String result) {
        cancelTimers();
        List<ServerThread> board = new ArrayList<>(readyParticipants.values());
        board.sort(Comparator.comparingInt((ServerThread p) -> p.getUser().getPoints()).reversed()
                .thenComparingLong(ServerThread::getClientId));
        StringBuilder text = new StringBuilder("GAME OVER: ").append(result).append("\nFinal scoreboard:");
        int place = 1;
        for (ServerThread p : board) {
            text.append(String.format("%n  %d. %s - %d pt%s (%s)", place++, p.getDisplayName(),
                    p.getUser().getPoints(), p.getUser().getPoints() == 1 ? "" : "s",
                    p.getUser().isEliminated() ? "eliminated" : "survivor"));
        }
        String finalBoard = text.toString();
        log(finalBoard);
        server.broadcast(recipient -> recipient.sendGameOver(finalBoard));
        resetSession();
    }

    /** Clears every user's game state, tells clients to reset, and returns to the ready check. */
    private void resetSession() {
        cancelTimers();
        cancelReadyTimer();
        sessionToken++;
        for (ServerThread client : server.getConnectedClients()) {
            client.getUser().resetGameState();
        }
        readyParticipants.clear();
        round = 0;
        phase = Phase.READY;
        log("Session reset; waiting for a new ready check");
        server.broadcast(ServerThread::sendReset);
        server.broadcast(recipient -> recipient.sendPhase(Phase.READY));
        notice("Game reset. Type /ready to start a new session.");
    }

    // ------------------------------------------------------------------
    // Join and leave
    // ------------------------------------------------------------------

    /**
     * Called by Server after a new client is registered. Sends the current public
     * state; another player's choice is never sent, only whether they chose.
     *
     * @param joiner the newly registered connection
     */
    protected void syncGameState(ServerThread joiner) {
        synchronized (lock) {
            List<ServerThread> players = new ArrayList<>(readyParticipants.values());
            Phase current = phase;
            int currentRound = round;
            server.unicast(joiner, recipient -> {
                boolean ok = recipient.sendPhase(current);
                for (ServerThread p : players) {
                    User u = p.getUser();
                    ok = ok && recipient.sendReady(p.getClientId(), true);
                    if (current != Phase.READY) {
                        ok = ok && recipient.sendPoints(p.getClientId(), u.getPoints())
                                && recipient.sendEliminated(p.getClientId(), u.isEliminated())
                                && recipient.sendChoiceSubmitted(p.getClientId(),
                                        current == Phase.CHOOSING && !u.isEliminated() && u.hasChosen());
                    }
                }
                if (current == Phase.READY) {
                    if (readyTimer != null) {
                        ok = ok && recipient.sendMessage(Constants.DEFAULT_CLIENT_ID,
                                "A ready check is open: type /ready to join");
                    }
                } else {
                    ok = ok && recipient.sendRound(currentRound)
                            && recipient.sendMessage(Constants.DEFAULT_CLIENT_ID,
                                    "A session is in progress (round " + currentRound
                                            + "). You are spectating until the next ready check.");
                }
                return ok;
            });
            log("Synced game state to " + joiner.getDisplayName() + " (phase " + current + ")");
        }
    }

    /**
     * Called by Server after a client is removed from its connection registry.
     * Removes the client from the ready-participant map and re-checks the session
     * on the timer thread, so cleanup never re-enters a running game step.
     *
     * @param departed the removed connection
     */
    protected void onClientRemoved(ServerThread departed) {
        synchronized (lock) {
            ServerThread removed = readyParticipants.remove(departed.getClientId());
            if (phase == Phase.READY) {
                if (readyParticipants.isEmpty()) {
                    cancelReadyTimer();
                }
                schedule(0, this::startIfEveryoneReady);
                return;
            }
            if (removed == null) {
                return; // a spectator left; the session is unaffected
            }
            log(departed.getDisplayName() + " left the session");
            notice(departed.getDisplayName() + " left the session");
            schedule(0, this::checkAfterDeparture);
        }
    }

    /** Ends the session if one or no players remain, or closes the round if everyone left has picked. */
    private void checkAfterDeparture() {
        if (phase == Phase.READY) {
            return;
        }
        List<ServerThread> alive = activePlayers();
        if (alive.size() == 1) {
            onSessionEnd(alive.get(0).getDisplayName() + " wins - no other active players remain");
        } else if (alive.isEmpty()) {
            onSessionEnd("No active players remain - no winner");
        } else if (phase == Phase.CHOOSING && allActivePlayersChose()) {
            onRoundEnd("all remaining players picked");
        }
    }

    private List<ServerThread> activePlayers() {
        List<ServerThread> active = new ArrayList<>();
        for (ServerThread p : readyParticipants.values()) {
            if (!p.getUser().isEliminated()) {
                active.add(p);
            }
        }
        return active;
    }

    private boolean allActivePlayersChose() {
        List<ServerThread> active = activePlayers();
        return !active.isEmpty() && active.stream().allMatch(p -> p.getUser().hasChosen());
    }

    /** Updates the authoritative phase and broadcasts it. */
    private void changePhase(Phase next) {
        phase = next;
        server.broadcast(recipient -> recipient.sendPhase(next));
    }

    /** Returns 1 if a beats b, -1 if b beats a, 0 for a tie. */
    private static int compare(String a, String b) {
        if (a.equals(b)) {
            return 0;
        }
        boolean aWins = (a.equals("r") && b.equals("s")) || (a.equals("s") && b.equals("p"))
                || (a.equals("p") && b.equals("r"));
        return aWins ? 1 : -1;
    }

    private static String fullName(String option) {
        if (option == null) {
            return "none";
        }
        switch (option) {
            case "r":
                return "Rock";
            case "p":
                return "Paper";
            case "s":
                return "Scissors";
            default:
                return option;
        }
    }

    /** Sends a failed request's reason only to its sender. */
    private void reject(ServerThread sender, String reason) {
        log("Rejected " + sender.getDisplayName() + ": " + reason);
        server.unicast(sender, recipient -> recipient.sendMessage(Constants.DEFAULT_CLIENT_ID, "[Game] " + reason));
    }

    /** Broadcasts a game event notice to every connected client. */
    private void notice(String text) {
        server.broadcast(recipient -> recipient.sendMessage(Constants.DEFAULT_CLIENT_ID, "[Game] " + text));
    }

    private void log(String text) {
        System.out.println("[GameServer] " + text);
    }

    /** Runs a task on the timer thread under the game lock unless the session has changed since. */
    private void schedule(int delaySeconds, Runnable task) {
        if (scheduler.isShutdown()) {
            return; // server is shutting down; no more game steps
        }
        int token = sessionToken;
        timers.removeIf(ScheduledFuture::isDone);
        try {
            timers.add(scheduler.schedule(() -> {
                synchronized (lock) {
                    if (token != sessionToken) {
                        return;
                    }
                    try {
                        task.run();
                    } catch (RuntimeException e) {
                        System.out.println("[GameServer] Timer task failed: " + e);
                        e.printStackTrace();
                    }
                }
            }, delaySeconds, TimeUnit.SECONDS));
        } catch (RejectedExecutionException e) {
            // the timer thread stopped during server shutdown
        }
    }

    private void cancelTimers() {
        for (ScheduledFuture<?> timer : timers) {
            timer.cancel(false);
        }
        timers.clear();
    }

    private void cancelReadyTimer() {
        if (readyTimer != null) {
            readyTimer.cancel(false);
            readyTimer = null;
        }
    }

    /** Stops the timer thread when the server shuts down. */
    protected void shutdown() {
        scheduler.shutdownNow();
    }
}
