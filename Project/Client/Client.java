package Project.Client;
import Project.Client.Interfaces.IClientEvents;
import Project.Client.Interfaces.IConnectionEvents;
import Project.Client.Interfaces.IGameChoiceEvents;
import Project.Client.Interfaces.IGameFlowEvents;
import Project.Client.Interfaces.IGameSettingsEvents;
import Project.Client.Interfaces.IGameTimerEvents;
import Project.Client.Interfaces.IMessageEvents;
import Project.Client.Interfaces.IPlayerEvents;
import Project.Common.*;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Scanner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

//ggi
//11/2/2026
//Milestone 1 Client networking component

// ggi 12/08/2026 - Milestone 3: Client is now the shared client library (enum singleton, like the
// Module 9 lesson). The terminal (main) and the Swing window (ClientUI) both use it. It owns the
// socket and the local display copy of the game state; it NEVER decides game rules. Each accepted
// server payload updates that copy and is then handed to the registered views through callbacks.

/** Shared client library for terminal and Swing, with a background server receiver. */
public enum Client {

    INSTANCE;

    private volatile Socket server;
    private ObjectOutputStream out;
    private boolean isRunning = true;
    private String clientName;
    private long clientId = Constants.DEFAULT_CLIENT_ID;
    private final ConcurrentHashMap<Long, User> knownUsers = new ConcurrentHashMap<>();
    // ggi 11/25/2026 - Milestone 2 local display copy of the game state (server is authoritative)
    private volatile Phase currentPhase = Phase.READY;
    private volatile int currentRound = 0;

    // ggi 12/08/2026 - Milestone 3 display copy of the creator settings and this player's private state
    private volatile boolean extendedMode = false;
    private volatile boolean cooldownMode = false;
    /** The option this client picked this round (only this client is ever told it). */
    private volatile String myPick = null;
    /** The option the server says the cooldown blocks for this client this round. */
    private volatile String blockedPick = null;
    /** True when this client sits out the current round (it was away at round start or went away during it). */
    private volatile boolean sittingOut = false;

    /** Views subscribed to server events; each callback must return quickly (views hop to the EDT). */
    private final CopyOnWriteArrayList<IClientEvents> listeners = new CopyOnWriteArrayList<>();

    private enum Command {
        CONNECT("/connect"), DISCONNECT("/disconnect"), QUIT("/quit"),
        USERS("/users"), REVERSE("/reverse"), SET_NAME("/name"),
        READY("/ready"), PICK("/pick"), // ggi 11/25/2026 - Milestone 2 game commands
        AWAY("/away"), BACK("/back"), SET("/set"); // ggi 12/08/2026 - Milestone 3 commands

        private final String trigger;

        /** Store the slash command spelling without changing argument text. */
        Command(String trigger) {
            this.trigger = trigger;
        }

        /** Match a command token without requiring a particular letter case. */
        static Command fromText(String token) {
            for (Command command : values()) {
                if (command.trigger.equalsIgnoreCase(token)) {
                    return command;
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------
    // ggi 12/08/2026 - Milestone 3: public API used by ClientUI and its views
    // ------------------------------------------------------------------

    /** Check whether the current socket and output stream are available. */
    public synchronized boolean isConnected() {
        return server != null && !server.isClosed() && out != null;
    }

    /**
     * Connect using the host, port and username typed into the connection screen, then send the name.
     * The server accepts the name and answers with CLIENT_ID, which switches the UI to the game screen.
     *
     * @param name chosen player name (no account authentication)
     * @param host server hostname
     * @param port server port
     * @return true when the connection request was sent
     * @throws IOException if the connection cannot be opened or the name cannot be sent
     */
    public synchronized boolean connectToServer(String name, String host, int port) throws IOException {
        if (isConnected() || name == null || name.isBlank()
                || host == null || host.isBlank() || port < Constants.MIN_PORT || port > Constants.MAX_PORT) {
            return false;
        }
        clientName = name.trim();
        if (!connect(host.trim(), port)) {
            return false;
        }
        try {
            sendConnectionData();
            return true;
        } catch (IOException e) {
            closeServerConnection(server);
            throw e;
        }
    }

    /**
     * Chat box entry from Swing: handled by the same parser as terminal input, so a typed
     * slash command such as /away or /pick works there too.
     *
     * @param text chat text or slash command
     * @throws IOException when a local write fails
     */
    public void sendChat(String text) throws IOException {
        if (text == null || text.isBlank()) {
            return;
        }
        if (!processClientCommand(text)) {
            sendMessage(text);
        }
    }

    /** Close only this client's current socket; Server observes its departure. */
    public synchronized void disconnectClient() {
        closeServerConnection(server);
    }

    /** Register a view before connecting so it receives the server's events as they arrive.
     * @param listener subscriber whose callbacks should return quickly
     */
    public void registerCallback(IClientEvents listener) {
        listeners.addIfAbsent(Objects.requireNonNull(listener));
    }

    /** Remove this subscriber without closing the connection.
     * @param listener subscriber to remove
     * @return whether the subscriber was registered
     */
    public boolean unregisterCallback(IClientEvents listener) {
        return listeners.remove(listener);
    }

    /**
     * Detach a window's views and return the cleanup that closes the socket that window observed.
     *
     * @param listener window being closed
     * @param views    event subscribers owned by that window
     * @return cleanup for that socket, or a no-op if already detached
     */
    synchronized Runnable unregisterForClose(IClientEvents listener, IClientEvents... views) {
        for (IClientEvents view : views) {
            unregisterCallback(view);
        }
        if (!unregisterCallback(listener)) {
            return () -> {};
        }
        Socket connection = server;
        return () -> closeServerConnection(connection);
    }

    /** Deliver an event to registered views implementing its interface. */
    private <T extends IClientEvents> void passToUICallback(Class<T> eventType, Consumer<T> callback) {
        for (IClientEvents listener : listeners) {
            if (eventType.isInstance(listener)) {
                callback.accept(eventType.cast(listener));
            }
        }
    }

    /**
     * Copy the public roster before a view queues its update on the EDT.
     * Order (shared requirement): points high to low; ties broken by client ID, lowest first, so
     * every client draws the same order from the same server-sent scores. Choices are copied only as
     * "?" (chosen) so a roster row can never reveal what anyone picked.
     */
    private List<User> playerRows() {
        return knownUsers.values().stream()
                .map(user -> {
                    User copy = new User(user.getClientId(), user.getClientName());
                    copy.setReady(user.isReady());
                    copy.setEliminated(user.isEliminated());
                    copy.setPoints(user.getPoints());
                    copy.setAway(user.isAway());
                    copy.setCreator(user.isCreator());
                    copy.setChoice(user.hasChosen() ? "?" : null);
                    return copy;
                })
                .sorted(Comparator.comparingInt(User::getPoints).reversed()
                        .thenComparingLong(User::getClientId))
                .toList();
    }

    /** Give the views detached User copies for this roster update. */
    private void emitPlayers() {
        if (!listeners.isEmpty()) {
            List<User> players = playerRows();
            passToUICallback(IPlayerEvents.class, listener -> listener.onPlayersChanged(clientId, players));
        }
    }

    /** Tell the game view this player's private pick, blocked option and sit-out status. */
    private void emitChoiceState() {
        String pick = myPick;
        String blocked = blockedPick;
        boolean sitting = sittingOut;
        passToUICallback(IGameChoiceEvents.class, listener -> listener.onChoiceStateChanged(pick, blocked, sitting));
    }

    /** Tell the game view which creator settings are enabled. */
    private void emitSettings() {
        boolean extended = extendedMode;
        boolean cooldown = cooldownMode;
        passToUICallback(IGameSettingsEvents.class, listener -> listener.onSettingsChanged(extended, cooldown));
    }

    /** Show text in the terminal and in the Game Events panel (never in chat). */
    private void gameEvent(String text) {
        System.out.println(text);
        passToUICallback(IMessageEvents.class, listener -> listener.onMessage(text, false));
    }

    // ------------------------------------------------------------------
    // Connection
    // ------------------------------------------------------------------

    /** Open streams in header-safe order and start a background receiver. */
    private synchronized boolean connect(String host, int port) throws IOException {
        if (isConnected()) {
            System.out.println("Already connected; use /disconnect first");
            return false;
        }
        Socket candidate = new Socket();
        try {
            candidate.connect(new InetSocketAddress(host, port), Constants.SETUP_TIMEOUT_MS);
            candidate.setSoTimeout(Constants.SETUP_TIMEOUT_MS);
            ObjectOutputStream output = new ObjectOutputStream(candidate.getOutputStream());
            output.flush();
            ObjectInputStream input = new ObjectInputStream(candidate.getInputStream());
            candidate.setSoTimeout(0);
            server = candidate;
            out = output;
            new Thread(() -> listenToServer(candidate, input)).start();
            System.out.println("Connection opened");
            return true;
        } catch (IOException e) {
            try {
                candidate.close();
            } catch (IOException closeError) {
                System.out.println("Could not close failed connection: " + closeError.getMessage());
            }
            throw e;
        }
    }

    /** Handle a recognized slash command and leave ordinary chat text to the caller. */
    private boolean processClientCommand(String text) throws IOException {
        String[] parts = text.strip().split("\\s+", 2);
        Command command = Command.fromText(parts[0]);
        if (command == null) {
            return false;
        }
        String arguments = parts.length == 2 ? parts[1] : "";
        switch (command) {
            case CONNECT:
                if (clientName == null || clientName.isBlank()) {
                    System.out.println("Set a name with /name <name> before connecting");
                    return true;
                }
                String[] endpoint = arguments.split(":", -1);
                if (endpoint.length != 2 || endpoint[0].isBlank()) {
                    System.out.println("Use /connect <host>:<port>");
                    return true;
                }
                try {
                    int port = Integer.parseInt(endpoint[1]);
                    if (port < Constants.MIN_PORT || port > Constants.MAX_PORT) {
                        System.out.println("Port must be between 1 and 65535");
                    } else {
                        if (connect(endpoint[0], port)) {
                            sendConnectionData();
                        }
                    }
                } catch (NumberFormatException e) {
                    System.out.println("Port must be a whole number");
                } catch (IOException e) {
                    System.out.println("Connection failed: " + e.getMessage());
                    closeServerConnection(server);
                }
                return true;
            case SET_NAME:
                if (isConnected()) {
                    System.out.println("Disconnect before changing your name");
                } else if (arguments.isBlank()) {
                    System.out.println("Use /name <name>");
                } else {
                    clientName = arguments;
                    System.out.println("Name set to " + arguments);
                }
                return true;
            case USERS:
                printUserList();
                return true;
            case READY:
                // ggi 12/08/2026 - Milestone 3: only "are we connected" is checked here; GameServer decides the rest
                if (!isConnected() || myUser() == null) {
                    gameEvent("Not connected; use /connect <host>:<port>");
                } else {
                    sendReady();
                }
                return true;
            case PICK:
                // ggi 12/08/2026 - client checks only the syntax; phase, spectator, away and cooldown rules are the server's
                String option = arguments.trim().toLowerCase();
                if (!isConnected() || myUser() == null) {
                    gameEvent("Not connected; use /connect <host>:<port>");
                } else if (!option.matches("[rpslk]")) {
                    gameEvent("Use /pick <r|p|s> (r = Rock, p = Paper, s = Scissors; l = Lizard, k = Spock when enabled)");
                } else {
                    sendPick(option);
                }
                return true;
            case AWAY:
                sendAway(true);
                return true;
            case BACK:
                sendAway(false);
                return true;
            case SET:
                String[] setting = arguments.trim().toLowerCase().split("\\s+");
                if (setting.length != 2 || !(setting[0].equals(Constants.SETTING_EXTENDED)
                        || setting[0].equals(Constants.SETTING_COOLDOWN))
                        || !(setting[1].equals("on") || setting[1].equals("off"))) {
                    gameEvent("Use /set <extended|cooldown> <on|off> (session creator only)");
                } else {
                    sendSetting(setting[0], setting[1].equals("on"));
                }
                return true;
            case REVERSE:
                sendReverse(arguments);
                return true;
            case DISCONNECT:
                sendDisconnect();
                return true;
            case QUIT:
                isRunning = false;
                closeServerConnection(server);
                return true;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------
    // Send methods: bundle a request; the server validates it
    // ------------------------------------------------------------------

    /**
     * Called during connection setup after both object streams are ready.
     * Bundles the chosen name as CLIENT_CONNECT so the server can register this client.
     *
     * @throws IOException if writing the connection request fails
     */
    private void sendConnectionData() throws IOException {
        ConnectionPayload payload = new ConnectionPayload();
        payload.setPayloadType(PayloadType.CLIENT_CONNECT);
        payload.setClientName(clientName);
        sendToServer(payload);
    }

    /**
     * Called by keyboard-input handling for text that is not a slash command.
     * Uses sendAction() to bundle a MESSAGE request.
     *
     * @param message the text entered by the user
     * @throws IOException if writing to the server fails
     */
    private void sendMessage(String message) throws IOException {
        sendAction(PayloadType.MESSAGE, message);
    }

    /**
     * Called by command handling for /reverse.
     * Sends a REVERSE request; the server performs the reversal.
     *
     * @param message the text following the command
     * @throws IOException if writing to the server fails
     */
    private void sendReverse(String message) throws IOException {
        sendAction(PayloadType.REVERSE, message);
    }

    /**
     * Called by command handling for /disconnect.
     * Sends a disconnect request without ending keyboard input, allowing reconnect.
     *
     * @throws IOException if writing the request fails
     */
    private void sendDisconnect() throws IOException {
        sendAction(PayloadType.DISCONNECT, null);
    }

    /**
     * Send this client's READY request (Ready button or /ready). Only the server confirms readiness,
     * and the first ready-check caller becomes the session creator there.
     *
     * @throws IOException if writing the request fails
     */
    public void sendReady() throws IOException {
        sendAction(PayloadType.READY, null);
    }

    /**
     * Send a pick request (Rock/Paper/Scissors/Lizard/Spock button or /pick).
     * Sends only to the server; other clients learn only that a choice was made.
     *
     * @param option r, p, s (or l, k when enabled)
     * @throws IOException if writing the request fails
     */
    public void sendPick(String option) throws IOException {
        sendAction(PayloadType.PICK, option);
    }

    /**
     * ggi 12/08/2026 - Send an away/back request (Away button, /away, /back).
     *
     * @param away true to go away, false to return
     * @throws IOException if writing the request fails
     */
    public void sendAway(boolean away) throws IOException {
        sendToServer(new BoolPayload(PayloadType.AWAY, clientId, away));
    }

    /**
     * ggi 12/08/2026 - Ask the server to change a session setting. The server accepts it only from
     * the session creator during the ready check; this client does not apply it until the server echoes it.
     *
     * @param name  Constants.SETTING_EXTENDED or Constants.SETTING_COOLDOWN
     * @param value requested value
     * @throws IOException if writing the request fails
     */
    public void sendSetting(String name, boolean value) throws IOException {
        sendToServer(new BoolPayload(PayloadType.SETTING, clientId, value, name));
    }

    /**
     * Shared bundling method for simple chat and command requests.
     * Called by command handling and the action-specific send methods.
     *
     * @param type the action the server should process
     * @param message the action's text, or null when no text is needed
     * @throws IOException if writing the request fails
     */
    private void sendAction(PayloadType type, String message) throws IOException {
        Payload payload = new Payload();
        payload.setPayloadType(type);
        payload.setMessage(message);
        sendToServer(payload);
    }

    /**
     * Shared transport method called after a send method bundles a payload.
     * Serializes writes on the current connection; when disconnected, prints
     * connection guidance and returns without sending.
     *
     * @param payload the already bundled request
     * @throws IOException if writing to an established connection fails
     */
    private synchronized void sendToServer(Payload payload) throws IOException {
        if (!isConnected()) {
            System.out.println("Not connected; use /connect <host>:<port>");
            return;
        }
        out.writeObject(payload);
        out.flush();
        out.reset();
    }

    /** Receive data for this socket until it closes or reading fails. */
    private void listenToServer(Socket connection, ObjectInputStream input) {
        try (input) {
            while (!connection.isClosed()) {
                try {
                    Payload payload = (Payload) input.readObject();
                    synchronized (this) {
                        if (server == connection && !connection.isClosed()) {
                            processPayload(payload);
                        }
                    }
                } catch (ClassCastException e) {
                    System.out.println("Ignoring an invalid server payload");
                }
            }
        } catch (IOException | ClassNotFoundException e) {
            if (!connection.isClosed()) {
                System.out.println("Connection ended: " + e.getMessage());
            }
        } finally {
            // A finished old receiver cannot clear a subsequently opened connection.
            closeServerConnection(connection);
        }
    }

    /**
     * Called by the receive loop for a payload from the current server connection.
     * Dispatches by type; the selected process method updates the local copy and notifies the views.
     *
     * @param payload the server response or event to process
     * @throws ClassCastException if the type and payload subclass disagree;
     *         the receive loop catches and reports it
     */
    private void processPayload(Payload payload) {
        if (payload == null || payload.getPayloadType() == null) {
            System.out.println("Ignoring an invalid server payload");
            return;
        }
        // ggi 11/25/2026 - log each received payload before routing (timer ticks excluded)
        if (Constants.LOG_PAYLOADS && payload.getPayloadType() != PayloadType.TIMER) {
            System.out.println("  [recv] " + payload);
        }
        switch (payload.getPayloadType()) {
            case SERVER_SYNC:
                processServerSync((UserListPayload) payload);
                break;
            case CLIENT_ID:
                processClientId((ConnectionPayload) payload);
                break;
            case SERVER_JOIN:
                processServerJoin((ConnectionPayload) payload);
                break;
            case SERVER_LEAVE:
                processServerLeave(payload);
                break;
            case MESSAGE:
                processMessage(payload);
                break;
            case DISCONNECT:
                processDisconnect();
                break;
            case READY:
                processReady((BoolPayload) payload);
                break;
            case PHASE:
                processPhase(payload);
                break;
            case ROUND:
                processRound(payload);
                break;
            case TIMER:
                processTimer(payload);
                break;
            case PICK:
                processPick(payload);
                break;
            case CHOICE_SUBMITTED:
                processChoiceSubmitted((BoolPayload) payload);
                break;
            case ELIMINATED:
                processEliminated((BoolPayload) payload);
                break;
            case POINTS:
                processPoints((PointsPayload) payload);
                break;
            case BATTLE:
            case GAME_OVER:
                gameEvent(payload.getMessage());
                break;
            case RESET:
                processReset();
                break;
            case AWAY:
                processAway((BoolPayload) payload);
                break;
            case CREATOR:
                processCreator(payload);
                break;
            case SETTING:
                processSetting((BoolPayload) payload);
                break;
            case COOLDOWN:
                processCooldown(payload);
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------------
    // ggi 11/25/2026 - Milestone 2 game process methods (update the local cache, then display)
    // ggi 12/08/2026 - Milestone 3: each one now also emits the matching UI callback
    // ------------------------------------------------------------------

    /** @return this client's own record in the local user map, or null if not connected */
    private User myUser() {
        return knownUsers.get(clientId);
    }

    /** Display label for a player ID, marking this client as "(you)". */
    private String nameOf(long id) {
        User user = knownUsers.get(id);
        String label = user == null ? "Client#" + id : user.getDisplayName();
        return id == clientId ? label + " (you)" : label;
    }

    /**
     * Called for READY: records a user's ready/participant status. The ready panel's
     * "N / M ready" count is computed by the view from the roster this refreshes.
     *
     * @param payload the player ID and status
     */
    private void processReady(BoolPayload payload) {
        User user = knownUsers.get(payload.getClientId());
        if (user == null) {
            return;
        }
        user.setReady(payload.isValue());
        long ready = knownUsers.values().stream().filter(User::isReady).count();
        // same "N / required" rule as the ready panel: everyone not away, but at least MIN_PLAYERS
        long required = Math.max(Constants.MIN_PLAYERS,
                knownUsers.values().stream().filter(u -> !u.isAway() || u.isReady()).count());
        if (currentPhase == Phase.READY) {
            gameEvent(nameOf(payload.getClientId()) + (payload.isValue() ? " is ready" : " is not ready")
                    + " (" + ready + " / " + required + " ready)");
        } else {
            System.out.println(nameOf(payload.getClientId()) + " is playing this session");
        }
        emitPlayers();
    }

    /**
     * Called for PHASE: stores the server's current phase and tells the views, which swap
     * between the ready panel (READY) and the game panel (CHOOSING/RESOLVING).
     *
     * @param payload the phase name in its message
     */
    private void processPhase(Payload payload) {
        try {
            currentPhase = Phase.valueOf(payload.getMessage());
            System.out.println("[Phase] " + currentPhase);
            Phase phase = currentPhase;
            passToUICallback(IGameFlowEvents.class, listener -> listener.onPhaseChanged(phase));
            emitPlayers();
        } catch (IllegalArgumentException | NullPointerException e) {
            System.out.println("Ignoring unknown phase " + payload.getMessage());
        }
    }

    /**
     * Called for ROUND: clears last round's choice markers and shows the prompt.
     *
     * @param payload the round number in its message
     */
    private void processRound(Payload payload) {
        currentRound = Integer.parseInt(payload.getMessage());
        knownUsers.values().forEach(user -> user.setChoice(null));
        myPick = null;
        User me = myUser();
        sittingOut = me != null && me.isAway(); // away at round start: skipped this round, no penalty
        gameEvent("===== Round " + currentRound + " =====");
        if (me != null && me.isReady() && !me.isEliminated()) {
            System.out.println(sittingOut ? "(You are away, so you sit this round out)"
                    : "Make your choice: /pick r (Rock), /pick p (Paper), /pick s (Scissors)");
        } else {
            System.out.println("(You are watching this round)");
        }
        int round = currentRound;
        passToUICallback(IGameFlowEvents.class, listener -> listener.onRoundChanged(round));
        emitChoiceState();
        emitPlayers();
    }

    /**
     * Called for TIMER: restarts the on-screen countdown from the server's remaining seconds.
     * The server only sends the start value (and 10s/5s resyncs); the view counts down locally.
     *
     * @param payload seconds remaining in its message
     */
    private void processTimer(Payload payload) {
        int seconds = Integer.parseInt(payload.getMessage());
        System.out.println((currentPhase == Phase.READY ? "[Timer] Ready check closes in "
                : "[Timer] Round ends in ") + seconds + "s");
        passToUICallback(IGameTimerEvents.class, listener -> listener.onTimerChanged(seconds * 1000));
    }

    /**
     * Called for PICK, which the server sends only to the player who chose.
     *
     * @param payload this client's confirmed choice
     */
    private void processPick(Payload payload) {
        User me = myUser();
        if (me != null) {
            me.setChoice(payload.getMessage());
        }
        myPick = payload.getMessage();
        gameEvent("You picked " + optionName(payload.getMessage()) + " (only you can see this)");
        emitChoiceState();
        emitPlayers();
    }

    /**
     * Called for CHOICE_SUBMITTED: marks that a player chose without learning the option.
     * The server also posts a "locked in a choice" notice, which lands in Game Events.
     *
     * @param payload the player ID and whether they chose
     */
    private void processChoiceSubmitted(BoolPayload payload) {
        User user = knownUsers.get(payload.getClientId());
        if (user == null) {
            return;
        }
        if (payload.isValue()) {
            if (payload.getClientId() != clientId) {
                user.setChoice("?"); // chosen, but the option stays hidden
            }
        } else {
            user.setChoice(null); // e.g. the player went away and their pending turn ended
            if (payload.getClientId() == clientId) {
                myPick = null;
                emitChoiceState();
            }
        }
        emitPlayers();
    }

    /**
     * Called for ELIMINATED: updates a player's elimination status.
     *
     * @param payload the player ID and status
     */
    private void processEliminated(BoolPayload payload) {
        User user = knownUsers.get(payload.getClientId());
        if (user == null) {
            return;
        }
        user.setEliminated(payload.isValue());
        if (payload.isValue()) {
            System.out.println(nameOf(payload.getClientId()) + " is eliminated"
                    + (payload.getClientId() == clientId ? " - you will keep seeing the game's progress" : ""));
        }
        emitPlayers();
    }

    /**
     * Called for POINTS: replaces the local score with the server's total, then the roster re-sorts.
     *
     * @param payload the player ID and total points
     */
    private void processPoints(PointsPayload payload) {
        User user = knownUsers.get(payload.getClientId());
        if (user == null) {
            return;
        }
        user.setPoints(payload.getPoints());
        System.out.println(nameOf(payload.getClientId()) + " has " + payload.getPoints() + " point(s)");
        emitPlayers();
    }

    /** Called for RESET: clears all local game state while staying connected (away status is kept). */
    private void processReset() {
        knownUsers.values().forEach(User::resetGameState);
        currentRound = 0;
        currentPhase = Phase.READY;
        extendedMode = false;
        cooldownMode = false;
        myPick = null;
        blockedPick = null;
        sittingOut = false;
        System.out.println("Local game state cleared");
        emitSettings();
        emitChoiceState();
        emitPlayers();
    }

    /**
     * ggi 12/08/2026 - Called for AWAY: marks a user away/back. Other clients gray the row; this
     * client also remembers it sits the current round out if it went away mid-round.
     *
     * @param payload the user and the accepted status
     */
    private void processAway(BoolPayload payload) {
        User user = knownUsers.get(payload.getClientId());
        if (user == null) {
            return;
        }
        user.setAway(payload.isValue());
        System.out.println(nameOf(payload.getClientId()) + (payload.isValue() ? " is away" : " is back"));
        if (payload.getClientId() == clientId) {
            if (payload.isValue() && currentPhase == Phase.CHOOSING) {
                sittingOut = true;
            }
            emitChoiceState();
        }
        emitPlayers();
    }

    /**
     * ggi 12/08/2026 - Called for CREATOR: records which user is the session creator.
     *
     * @param payload its client ID is the creator (or -1 for none)
     */
    private void processCreator(Payload payload) {
        for (User user : knownUsers.values()) {
            user.setCreator(user.getClientId() == payload.getClientId());
        }
        System.out.println("Session creator: " + (payload.getClientId() > 0 ? nameOf(payload.getClientId()) : "none"));
        emitPlayers();
    }

    /**
     * ggi 12/08/2026 - Called for SETTING: applies a setting value the server accepted.
     *
     * @param payload setting name (message) and value
     */
    private void processSetting(BoolPayload payload) {
        if (Constants.SETTING_EXTENDED.equals(payload.getMessage())) {
            extendedMode = payload.isValue();
        } else if (Constants.SETTING_COOLDOWN.equals(payload.getMessage())) {
            cooldownMode = payload.isValue();
        }
        System.out.println("Setting " + payload.getMessage() + " = " + payload.isValue());
        emitSettings();
    }

    /**
     * ggi 12/08/2026 - Called for COOLDOWN (sent privately): the option blocked for this client this round.
     *
     * @param payload the blocked option in its message, empty for none
     */
    private void processCooldown(Payload payload) {
        String blocked = payload.getMessage();
        blockedPick = blocked == null || blocked.isEmpty() ? null : blocked;
        if (blockedPick != null) {
            System.out.println("Cooldown: you cannot pick " + optionName(blockedPick) + " this round");
        }
        emitChoiceState();
    }

    /** Prints the roster (same order as the UI) with each user's public game state. */
    private void printUserList() {
        long ready = knownUsers.values().stream().filter(User::isReady).count();
        System.out.println("Known clients (phase " + currentPhase
                + (currentRound > 0 ? ", round " + currentRound : "") + ", " + ready + "/" + knownUsers.size()
                + (currentPhase == Phase.READY ? " ready" : " playing") + "):");
        for (User user : playerRows()) {
            StringBuilder line = new StringBuilder("  " + nameOf(user.getClientId()));
            if (user.isCreator()) {
                line.append(" [creator]");
            }
            if (user.isAway()) {
                line.append(" [away]");
            }
            if (currentPhase == Phase.READY) {
                line.append(user.isReady() ? " [ready]" : "");
            } else if (!user.isReady()) {
                line.append(" [spectator]");
            } else {
                line.append(" [player] ").append(user.getPoints()).append(" pts");
                if (user.isEliminated()) {
                    line.append(", eliminated");
                } else if (currentPhase == Phase.CHOOSING) {
                    line.append(user.hasChosen() ? ", chosen" : ", choosing");
                }
            }
            System.out.println(line);
        }
    }

    private static String optionName(String option) {
        if ("r".equals(option)) {
            return "Rock";
        }
        if ("p".equals(option)) {
            return "Paper";
        }
        if ("s".equals(option)) {
            return "Scissors";
        }
        if ("l".equals(option)) {
            return "Lizard";
        }
        if ("k".equals(option)) {
            return "Spock";
        }
        return String.valueOf(option);
    }

    /**
     * Called by processPayload() for SERVER_SYNC.
     * Adds the server's existing-user snapshot to the local map; later join and
     * leave events keep that map current.
     *
     * @param userList the user records received in the snapshot
     */
    private void processServerSync(UserListPayload userList) {
        for (User user : userList.getUsers()) {
            knownUsers.put(user.getClientId(), user);
        }
        emitPlayers();
    }

    /**
     * Called by processPayload() for CLIENT_ID, the registration confirmation.
     * Records this client's server-assigned identity and tells the UI to show the game screen.
     *
     * @param confirmation the accepted name and assigned positive ID
     */
    private void processClientId(ConnectionPayload confirmation) {
        clientId = confirmation.getClientId();
        knownUsers.put(clientId, new User(clientId, confirmation.getClientName()));
        System.out.println("Connected as " + confirmation.getClientName() + "#" + clientId);
        passToUICallback(IConnectionEvents.class,
                listener -> listener.onConnectionChanged(true, confirmation.getClientName() + "#" + clientId));
        emitPlayers();
    }

    /**
     * Called by processPayload() for SERVER_JOIN.
     * Adds the new identity to the local map; the join notice goes to chat.
     *
     * @param connection the identity of the user who joined
     */
    private void processServerJoin(ConnectionPayload connection) {
        User user = new User(connection.getClientId(), connection.getClientName());
        knownUsers.putIfAbsent(user.getClientId(), user);
        String message = user.getDisplayName() + " joined";
        System.out.println(message);
        passToUICallback(IMessageEvents.class, listener -> listener.onMessage(message, true));
        emitPlayers();
    }

    /**
     * Called by processPayload() for SERVER_LEAVE.
     * Removes the identity from the local map and reports it only if it was present.
     *
     * @param payload the ID of the user who left; the name is already stored locally
     */
    private void processServerLeave(Payload payload) {
        User user = knownUsers.remove(payload.getClientId());
        if (user != null) {
            String message = user.getDisplayName() + " left";
            System.out.println(message);
            passToUICallback(IMessageEvents.class, listener -> listener.onMessage(message, true));
            emitPlayers();
        }
    }

    /**
     * Called by processPayload() for MESSAGE responses.
     * ggi 12/08/2026: a message with a real sender ID is chat and goes to the Chat panel; a
     * server notice (sender ID -1, e.g. "[Game] ...") goes to the Game Events panel instead.
     *
     * @param payload the server message containing display text
     */
    private void processMessage(Payload payload) {
        String message = payload.getMessage();
        if (message == null) {
            return;
        }
        boolean chat = payload.getClientId() != Constants.DEFAULT_CLIENT_ID;
        System.out.println(message);
        passToUICallback(IMessageEvents.class, listener -> listener.onMessage(message, chat));
    }

    /**
     * Called by processPayload() if the server sends a DISCONNECT response.
     * Closes this connection while leaving keyboard input available for reconnect.
     */
    private void processDisconnect() {
        closeServerConnection(server);
    }

    /** Close this socket and clear shared fields only if it is still current. */
    private synchronized void closeServerConnection(Socket connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (IOException e) {
            System.out.println("Could not close connection: " + e.getMessage());
        }
        if (server == connection) {
            server = null;
            out = null;
            clientId = Constants.DEFAULT_CLIENT_ID;
            knownUsers.clear();
            currentPhase = Phase.READY; // ggi 11/25/2026 - drop local game state with the connection
            currentRound = 0;
            extendedMode = false;
            cooldownMode = false;
            myPick = null;
            blockedPick = null;
            sittingOut = false;
            System.out.println("Disconnected");
            passToUICallback(IConnectionEvents.class, listener -> listener.onConnectionChanged(false, ""));
        }
    }

    /** Read keyboard input until quit or end-of-input, then close the connection. */
    public void start() {
        System.out.println("Client started; waiting for input. Commands: /name <name>, /connect <host>:<port>,"
                + " /ready, /pick <r|p|s>, /away, /back, /set <extended|cooldown> <on|off>, /users, /disconnect, /quit");
        try (Scanner input = new Scanner(System.in)) {
            while (isRunning && input.hasNextLine()) {
                try {
                    String text = input.nextLine();
                    if (!processClientCommand(text)) {
                        sendMessage(text);
                    }
                } catch (IOException e) {
                    System.out.println("Send failed: " + e.getMessage());
                    closeServerConnection(server);
                }
            }
        } finally {
            closeServerConnection(server);
        }
    }

    /** Start the course's terminal client (the Swing window starts from ClientUI instead). */
    public static void main(String[] args) {
        Client.INSTANCE.start();
    }
}
