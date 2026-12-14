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
// ggi 12/08/2026 - Milestone 3: session creator + settings, away users, spectators, countdown sync

/**
 * </p>
 * Rule choices (free-for-all): everyone picks at once and each player is compared
 * against every other player. Each opponent beaten earns 1 point. A player is
 * eliminated only if they lost to someone and beat nobody, so R + S + P together
 * is a stalemate and no one is eliminated. Ties earn nothing.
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

    // ggi 12/08/2026 - Milestone 3 state (all owned and validated here; clients only display it)
    /** Client ID of the session creator (first ready-check caller); DEFAULT_CLIENT_ID when no check is open. */
    private long creatorId = Constants.DEFAULT_CLIENT_ID;
    /** Project addition 1 (creator setting): Lizard (l) and Spock (k) join Rock/Paper/Scissors. */
    private boolean extendedMode = false;
    /** Project addition 2 (creator setting): a player cannot pick the option they picked last round. */
    private boolean cooldownMode = false;
    /** Players who sit out the CURRENT round: away at round start or went away during it. */
    private final Set<Long> sitOut = new LinkedHashSet<>();
    /** Wall-clock end of the countdown clients are showing (0 = none); lets late joiners sync their timer. */
    private long timerEndMillis = 0;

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
            // ggi 12/08/2026 - the first ready-check caller becomes the session creator
            if (readyParticipants.isEmpty() || creatorId == Constants.DEFAULT_CLIENT_ID) {
                setCreator(sender);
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
                notice(sender.getDisplayName() + " started a ready check and is the session creator. Click Ready (or type /ready) within "
                        + Constants.READY_CHECK_SECONDS + "s (at least " + Constants.MIN_PLAYERS
                        + " players needed)");
                broadcastTimer(Constants.READY_CHECK_SECONDS);
            }
            startIfEveryoneReady();
        }
    }

    /** Starts early when all connected users are ready and the minimum is met. */
    private void startIfEveryoneReady() {
        if (phase == Phase.READY && readyParticipants.size() >= Constants.MIN_PLAYERS
                && readyParticipants.size() >= countAvailableUsers()) {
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
            u.setPreviousChoice(null);
        }
        StringBuilder ring = new StringBuilder();
        for (ServerThread p : players) {
            ring.append(p.getDisplayName()).append(" -> ");
        }
        ring.append(players.get(0).getDisplayName());
        log("Session started: " + ring);
        notice("Session started with " + players.size() + " players (free-for-all)"
                + " | Mode " + (extendedMode ? "RPS5" : "RPS3") + (cooldownMode ? " | pick cooldown ON" : ""));
        for (ServerThread p : players) {
            long id = p.getClientId();
            server.broadcast(recipient -> recipient.sendPoints(id, 0));
        }
        // Multicast: tell non-ready users they are observing this session.
        server.multicast(recipient -> !readyParticipants.containsKey(recipient.getClientId()),
                recipient -> recipient.sendMessage(Constants.DEFAULT_CLIENT_ID,
                        "[Game] You were not ready, so you are spectating this session"));
        onRoundStart();
    }

    /** Clears remaining players' choices, enters the choosing phase, and starts the round timer. */
    private void onRoundStart() {
        round++;
        // ggi 12/08/2026 - away players sit this round out (no penalty); everyone else starts it clean
        sitOut.clear();
        for (ServerThread p : activePlayers()) {
            User u = p.getUser();
            u.setPreviousChoice(u.getChoice()); // cooldown memory: what they picked last round (null if skipped)
            u.setChoice(null);
            if (u.isAway()) {
                sitOut.add(p.getClientId());
            }
        }
        changePhase(Phase.CHOOSING);
        int thisRound = round;
        log("Round " + round + " started; " + roundPlayers().size() + " players choosing"
                + (sitOut.isEmpty() ? "" : " (" + sitOut.size() + " away)"));
        server.broadcast(recipient -> recipient.sendRound(thisRound));
        broadcastTimer(Constants.ROUND_SECONDS);
        // tell every player which option (if any) the cooldown blocks for them, privately
        for (ServerThread p : activePlayers()) {
            String blocked = cooldownMode ? p.getUser().getPreviousChoice() : null;
            server.unicast(p, recipient -> recipient.sendCooldown(blocked));
        }
        for (int warning : new int[] { 10, 5 }) {
            if (Constants.ROUND_SECONDS > warning) {
                schedule(Constants.ROUND_SECONDS - warning, () -> {
                    if (phase == Phase.CHOOSING && round == thisRound) {
                        broadcastTimer(warning);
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
            // ggi 12/08/2026 - away users cannot act; a user who returns mid-round rejoins next round
            if (user.isAway() || sitOut.contains(sender.getClientId())) {
                reject(sender, user.isAway() ? "You are away; come back before picking"
                        : "You were away this round; you rejoin next round");
                return;
            }
            if (user.hasChosen()) {
                reject(sender, "You already picked this round");
                return;
            }
            if (!option.matches(extendedMode ? "[rpslk]" : "[rps]")) {
                reject(sender, extendedMode
                        ? "Invalid choice '" + option + "'; use r, p, s, l (Lizard) or k (Spock)"
                        : "Invalid choice '" + option + "'; use /pick r, /pick p, or /pick s"
                                + (option.matches("[lk]") ? " (Lizard/Spock are not enabled this session)" : ""));
                return;
            }
            // ggi 12/08/2026 - project addition 2: cooldown blocks last round's pick (server decides, UI only mirrors it)
            if (cooldownMode && option.equals(user.getPreviousChoice())) {
                reject(sender, "Cooldown: you picked " + fullName(option) + " last round, choose something else");
                return;
            }
            user.setChoice(option);
            log(sender.getDisplayName() + " picked " + fullName(option) + " (hidden from others)");
            long id = sender.getClientId();
            server.unicast(sender, recipient -> recipient.sendPick(option));
            server.broadcast(recipient -> recipient.sendChoiceSubmitted(id, true));
            notice(sender.getDisplayName() + " locked in a choice");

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

        // 1) Missed choices. ggi 12/08/2026: away/sit-out players are skipped, so no missing-choice penalty.
        for (ServerThread p : activePlayers()) {
            if (isSkipped(p)) {
                String line = p.getDisplayName() + " was away this round and is skipped (no penalty)";
                server.broadcast(recipient -> recipient.sendBattle(line));
            }
        }
        for (ServerThread p : roundPlayers()) {
            if (!p.getUser().hasChosen()) {
                p.getUser().setEliminated(true);
                long id = p.getClientId();
                String line = p.getDisplayName() + " did not pick in time and is eliminated";
                server.broadcast(recipient -> recipient.sendBattle(line));
                server.broadcast(recipient -> recipient.sendEliminated(id, true));
            }
        }

        // 2) ggi 12/09/2026 - FREE-FOR-ALL: every player who picked is compared against EVERY other
        //    player, all from one snapshot of the picks (away players have no battles).
        //    +1 point per opponent beaten. A player is eliminated only if they lost to someone AND beat
        //    nobody. So R + S + P together is a stalemate (each beats one, loses to one): no one is out.
        List<ServerThread> ring = roundPlayers();
        Map<Long, String> picks = new HashMap<>();
        Map<Long, ServerThread> byId = new HashMap<>();
        for (ServerThread p : ring) {
            picks.put(p.getClientId(), p.getUser().getChoice());
            byId.put(p.getClientId(), p);
        }
        int n = ring.size();
        Map<Long, Integer> earned = new LinkedHashMap<>();
        Set<Long> knockedOut = new LinkedHashSet<>();
        List<String> lines = new ArrayList<>();
        if (n < 2) {
            lines.add("No battles this round (fewer than 2 players picked)");
        } else {
            StringBuilder reveal = new StringBuilder("Picks revealed:");
            for (ServerThread p : ring) {
                reveal.append(" ").append(p.getDisplayName()).append(" = ")
                        .append(fullName(picks.get(p.getClientId()))).append(";");
            }
            lines.add(reveal.toString());
            // who each player beat and who beat them, as "Name (Option)" text for the results line
            Map<Long, List<String>> beat = new HashMap<>();
            Map<Long, List<String>> lostTo = new HashMap<>();
            for (int i = 0; i < n; i++) {
                for (int j = i + 1; j < n; j++) {
                    ServerThread x = ring.get(i);
                    ServerThread y = ring.get(j);
                    int result = compare(picks.get(x.getClientId()), picks.get(y.getClientId()));
                    String xText = x.getDisplayName() + " (" + fullName(picks.get(x.getClientId())) + ")";
                    String yText = y.getDisplayName() + " (" + fullName(picks.get(y.getClientId())) + ")";
                    if (result > 0) {
                        beat.computeIfAbsent(x.getClientId(), k -> new ArrayList<>()).add(yText);
                        lostTo.computeIfAbsent(y.getClientId(), k -> new ArrayList<>()).add(xText);
                    } else if (result < 0) {
                        beat.computeIfAbsent(y.getClientId(), k -> new ArrayList<>()).add(xText);
                        lostTo.computeIfAbsent(x.getClientId(), k -> new ArrayList<>()).add(yText);
                    }
                }
            }
            for (ServerThread p : ring) {
                long id = p.getClientId();
                List<String> beatList = beat.getOrDefault(id, List.of());
                List<String> lostList = lostTo.getOrDefault(id, List.of());
                int w = beatList.size();
                int l = lostList.size();
                String outcome;
                if (w > 0) {
                    earned.put(id, w);
                    outcome = "+" + w + " point" + (w == 1 ? "" : "s");
                } else {
                    outcome = "no points";
                }
                if (l > 0 && w == 0) {
                    knockedOut.add(id);
                    outcome += "; eliminated";
                }
                lines.add(String.format("%s (%s) beat %s; lost to %s -> %s",
                        p.getDisplayName(), fullName(picks.get(id)),
                        beatList.isEmpty() ? "nobody" : String.join(", ", beatList),
                        lostList.isEmpty() ? "nobody" : String.join(", ", lostList), outcome));
            }
            if (knockedOut.isEmpty()) {
                lines.add("Stalemate - nobody is eliminated, everyone plays again");
            }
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
        // ggi 12/08/2026 - the creator role and settings belong to one session; a new ready check starts fresh
        creatorId = Constants.DEFAULT_CLIENT_ID;
        extendedMode = false;
        cooldownMode = false;
        sitOut.clear();
        timerEndMillis = 0;
        log("Session reset; waiting for a new ready check");
        server.broadcast(ServerThread::sendReset);
        server.broadcast(recipient -> recipient.sendPhase(Phase.READY));
        notice("Game reset. Click Ready (or type /ready) to start a new session.");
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
            // ggi 12/08/2026 - late joiner also gets creator, enabled settings, away status and the running countdown
            long creator = creatorId;
            boolean extended = extendedMode;
            boolean cooldown = cooldownMode;
            List<ServerThread> awayUsers = new ArrayList<>();
            for (ServerThread c : server.getConnectedClients()) {
                if (c.getUser().isAway() && c != joiner) {
                    awayUsers.add(c);
                }
            }
            int secondsLeft = (int) Math.ceil((timerEndMillis - System.currentTimeMillis()) / 1000.0);
            server.unicast(joiner, recipient -> {
                boolean ok = recipient.sendPhase(current)
                        && recipient.sendCreator(creator)
                        && recipient.sendSetting(Constants.SETTING_EXTENDED, extended)
                        && recipient.sendSetting(Constants.SETTING_COOLDOWN, cooldown);
                for (ServerThread a : awayUsers) {
                    ok = ok && recipient.sendAway(a.getClientId(), true);
                }
                if (secondsLeft > 0) {
                    ok = ok && recipient.sendTimer(secondsLeft);
                }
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
                                "[Game] A ready check is open: click Ready to join");
                    }
                } else {
                    ok = ok && recipient.sendRound(currentRound)
                            && recipient.sendMessage(Constants.DEFAULT_CLIENT_ID,
                                    "[Game] A session is in progress (round " + currentRound
                                            + "). You are spectating until the next ready check.");
                }
                return ok;
            });
            log("Synced game state to " + joiner.getDisplayName() + " (phase " + current + ")");
            if (current != Phase.READY) {
                // ggi 12/08/2026 - announce the spectator in Game Events for everyone
                notice(joiner.getDisplayName() + " joined during play and is spectating until the next session");
            }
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
            sitOut.remove(departed.getClientId());
            if (phase == Phase.READY) {
                if (departed.getClientId() == creatorId) {
                    // creator left the ready check: the next ready user (if any) takes over
                    ServerThread next = readyParticipants.values().stream().findFirst().orElse(null);
                    if (next != null) {
                        setCreator(next);
                        notice(next.getDisplayName() + " is now the session creator");
                    } else {
                        creatorId = Constants.DEFAULT_CLIENT_ID;
                        extendedMode = false;
                        cooldownMode = false;
                        server.broadcast(recipient -> recipient.sendCreator(Constants.DEFAULT_CLIENT_ID));
                    }
                }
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

    // ggi 12/08/2026 - Milestone 3: away players are in the session (activePlayers) but not in the round (roundPlayers)

    /** True when this player takes no part in the current round: away now, or went away earlier in it. */
    private boolean isSkipped(ServerThread p) {
        return p.getUser().isAway() || sitOut.contains(p.getClientId());
    }

    /** Non-eliminated players who are actually playing this round (the ring, the all-chosen check, the battles). */
    private List<ServerThread> roundPlayers() {
        List<ServerThread> playing = new ArrayList<>();
        for (ServerThread p : activePlayers()) {
            if (!isSkipped(p)) {
                playing.add(p);
            }
        }
        return playing;
    }

    /** All-chosen check: only players taking part this round count, so away users never block it. */
    private boolean allActivePlayersChose() {
        List<ServerThread> playing = roundPlayers();
        return !playing.isEmpty() && playing.stream().allMatch(p -> p.getUser().hasChosen());
    }

    /** Connected users who could still ready up (away users are not waited for). */
    private int countAvailableUsers() {
        int count = 0;
        for (ServerThread c : server.getConnectedClients()) {
            if (!c.getUser().isAway() || readyParticipants.containsKey(c.getClientId())) {
                count++;
            }
        }
        return count;
    }

    /**
     * Spectator test used by Server for chat routing: a connected user who is not a participant
     * while a session is running. Away users who are participants are NOT spectators.
     *
     * @param user the connection to test
     * @return true during a session for any non-participant
     */
    protected boolean isSpectator(ServerThread user) {
        synchronized (lock) {
            return phase != Phase.READY && !readyParticipants.containsKey(user.getClientId());
        }
    }

    // ------------------------------------------------------------------
    // ggi 12/08/2026 - Milestone 3: away, session creator and settings
    // ------------------------------------------------------------------

    /**
     * Handles an away/back request from ServerThread.processAway(). Going away keeps the user in
     * the session but ends their pending turn: any choice already locked in this round is dropped,
     * and they take no part in the round's battles or all-chosen check. Returning only clears the
     * status; a player who returns mid-round rejoins next round.
     *
     * @param sender the requesting connection
     * @param away   true to go away, false to return
     */
    protected void handleAway(ServerThread sender, boolean away) {
        synchronized (lock) {
            User user = sender.getUser();
            if (user.isAway() == away) {
                reject(sender, away ? "You are already away" : "You are not away");
                return;
            }
            user.setAway(away);
            long id = sender.getClientId();
            log(sender.getDisplayName() + (away ? " is away" : " is back"));
            server.broadcast(recipient -> recipient.sendAway(id, away));
            notice(sender.getDisplayName() + (away ? " went away" : " is back"));
            if (!away) {
                if (phase == Phase.CHOOSING && sitOut.contains(id)) {
                    server.unicast(sender, recipient -> recipient.sendMessage(Constants.DEFAULT_CLIENT_ID,
                            "[Game] Welcome back! You rejoin at the start of next round"));
                }
                if (phase == Phase.READY) {
                    schedule(0, this::startIfEveryoneReady);
                }
                return;
            }
            if (phase == Phase.CHOOSING && readyParticipants.containsKey(id) && !user.isEliminated()) {
                sitOut.add(id); // their pending turn ends now
                if (user.hasChosen()) {
                    user.setChoice(null);
                    server.broadcast(recipient -> recipient.sendChoiceSubmitted(id, false));
                }
                if (allActivePlayersChose()) {
                    onRoundEnd("all remaining players picked");
                }
            } else if (phase == Phase.READY) {
                schedule(0, this::startIfEveryoneReady);
            }
        }
    }

    /**
     * Makes {@code user} the session creator and tells every client.
     *
     * @param user the first ready-check caller (or the next ready user after the creator left)
     */
    private void setCreator(ServerThread user) {
        creatorId = user.getClientId();
        long id = creatorId;
        server.broadcast(recipient -> recipient.sendCreator(id));
    }

    /**
     * Handles a SETTING request from ServerThread.processSetting(). Only the session creator may change
     * a setting, and only while the ready check is open (before the session starts).
     *
     * @param sender the requesting connection
     * @param name   Constants.SETTING_EXTENDED or Constants.SETTING_COOLDOWN
     * @param value  the requested value
     */
    protected void handleSetting(ServerThread sender, String name, boolean value) {
        synchronized (lock) {
            if (creatorId == Constants.DEFAULT_CLIENT_ID || sender.getClientId() != creatorId) {
                reject(sender, "Only the session creator can change settings");
                return;
            }
            if (!canChangeSettings()) {
                reject(sender, "The mode can only change before a session, between rounds, or before anyone has picked");
                return;
            }
            if (Constants.SETTING_EXTENDED.equals(name)) {
                extendedMode = value;
            } else if (Constants.SETTING_COOLDOWN.equals(name)) {
                cooldownMode = value;
            } else {
                reject(sender, "Unknown setting '" + name + "'");
                return;
            }
            log(sender.getDisplayName() + " set " + name + " = " + value);
            server.broadcast(recipient -> recipient.sendSetting(name, value));
            notice(sender.getDisplayName() + " (host) "
                    + (Constants.SETTING_EXTENDED.equals(name) ? "switched the mode to " + (value ? "RPS5 (adds Lizard & Spock)" : "RPS3")
                            : "turned the pick cooldown " + (value ? "ON" : "OFF")));
        }
    }

    /**
     * ggi 12/08/2026 - when the host may switch RPS3/RPS5 or the cooldown: during the ready check, in the
     * short break between rounds, or while a round is open but nobody has locked in a pick yet (so a
     * pick of Lizard/Spock can never be left over after switching back to RPS3).
     */
    private boolean canChangeSettings() {
        if (phase == Phase.READY || phase == Phase.RESOLVING) {
            return true;
        }
        for (ServerThread p : readyParticipants.values()) {
            if (p.getUser().hasChosen()) {
                return false;
            }
        }
        return true;
    }

    /** Broadcasts a countdown value and remembers when it ends so late joiners can sync to it. */
    private void broadcastTimer(int seconds) {
        timerEndMillis = System.currentTimeMillis() + seconds * 1000L;
        server.broadcast(recipient -> recipient.sendTimer(seconds));
    }

    /** Updates the phase and broadcasts it. */
    private void changePhase(Phase next) {
        phase = next;
        if (next == Phase.RESOLVING) {
            timerEndMillis = 0; // no countdown while results are shown
        }
        server.broadcast(recipient -> recipient.sendPhase(next));
    }

    /**
     * Returns 1 if a beats b, -1 if b beats a, 0 for a tie.
     * ggi 12/08/2026: also covers Lizard (l) and Spock (k). Each option beats exactly two others, so
     * for any pair of different options one side always wins:
     * r beats s,l | p beats r,k | s beats p,l | l beats p,k | k beats s,r
     */
    private static int compare(String a, String b) {
        if (a.equals(b)) {
            return 0;
        }
        String beatenBy = switch (a) {
            case "r" -> "sl";
            case "p" -> "rk";
            case "s" -> "pl";
            case "l" -> "pk";
            case "k" -> "sr";
            default -> "";
        };
        return beatenBy.contains(b) ? 1 : -1;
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
            case "l":
                return "Lizard";
            case "k":
                return "Spock";
            default:
                return option;
        }
    }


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
