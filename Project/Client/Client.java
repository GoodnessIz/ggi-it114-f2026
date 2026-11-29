package Project.Client;
import Project.Common.*;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Scanner;

//ggi 
//11/2/2026
//Milestone 1 Client networking component

/** Terminal input stays on the main thread; one background thread receives messages. */
public class Client {

    private volatile Socket server;
    private ObjectOutputStream out;
    private boolean isRunning = true;
    private String clientName;
    private long clientId = Constants.DEFAULT_CLIENT_ID;
    private final java.util.concurrent.ConcurrentHashMap<Long, User> knownUsers = new java.util.concurrent.ConcurrentHashMap<>();
    // ggi 11/25/2026 - Milestone 2 local display copy of the game state (server is authoritative)
    private volatile Phase currentPhase = Phase.READY;
    private volatile int currentRound = 0;

    private enum Command {
        CONNECT("/connect"), DISCONNECT("/disconnect"), QUIT("/quit"),
        USERS("/users"), REVERSE("/reverse"), SET_NAME("/name"),
        READY("/ready"), PICK("/pick"); // ggi 11/25/2026 - Milestone 2 game commands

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

    /** Check whether the current socket and output stream are available. */
    public synchronized boolean isConnected() {
        return server != null && !server.isClosed() && out != null;
    }

    /** Open streams in header-safe order and start a background receiver. */
    private synchronized boolean connect(String host, int port) {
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
            System.out.println("Connection failed: " + e.getMessage());
            try {
                candidate.close();
            } catch (IOException closeError) {
                System.out.println("Could not close failed connection: " + closeError.getMessage());
            }
            return false;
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
                    if (port < 1 || port > 65535) {
                        System.out.println("Port must be between 1 and 65535");
                    } else {
                        if (connect(endpoint[0], port)) {
                            sendConnectionData();
                        }
                    }
                } catch (NumberFormatException e) {
                    System.out.println("Port must be a whole number");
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
                // ggi 11/25/2026 - client-side check for immediate feedback; the server re-validates
                if (!isConnected() || myUser() == null) {
                    System.out.println("Not connected; use /connect <host>:<port>");
                } else if (currentPhase != Phase.READY) {
                    System.out.println("A session is in progress; wait for it to finish before /ready");
                } else if (myUser().isReady()) {
                    System.out.println("You are already ready");
                } else {
                    sendReady();
                }
                return true;
            case PICK:
                // ggi 11/25/2026 - client-side /pick <r|p|s> validation; the server re-validates
                String option = arguments.trim().toLowerCase();
                User me = myUser();
                if (!isConnected() || me == null) {
                    System.out.println("Not connected; use /connect <host>:<port>");
                } else if (!option.matches("[rps]")) {
                    System.out.println("Use /pick <r|p|s> (r = Rock, p = Paper, s = Scissors)");
                } else if (currentPhase != Phase.CHOOSING) {
                    System.out.println("You can only /pick during the choosing phase (current phase: " + currentPhase + ")");
                } else if (!me.isReady()) {
                    System.out.println("You are not a participant in this session; you are spectating");
                } else if (me.isEliminated()) {
                    System.out.println("You are eliminated and cannot pick");
                } else if (me.hasChosen()) {
                    System.out.println("You already picked this round");
                } else {
                    sendPick(option);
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
     * Called by command handling for /ready after the client-side checks pass.
     *
     * @throws IOException if writing the request fails
     */
    private void sendReady() throws IOException {
        sendAction(PayloadType.READY, null);
    }

    /**
     * Called by command handling for /pick after the client-side checks pass.
     * Sends only to the server; other clients learn only that a choice was made.
     *
     * @param option r, p, or s
     * @throws IOException if writing the request fails
     */
    private void sendPick(String option) throws IOException {
        sendAction(PayloadType.PICK, option);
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
     * Dispatches by type; the selected process method displays data or updates state.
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
                System.out.println(payload.getMessage());
                break;
            case RESET:
                processReset();
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------------
    // ggi 11/25/2026 - Milestone 2 game process methods (update the local cache, then display)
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
     * Called for READY: records a user's ready/participant status.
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
        System.out.println(nameOf(payload.getClientId()) + (payload.isValue() ? " is ready" : " is not ready")
                + " (" + ready + "/" + knownUsers.size() + " ready)");
    }

    /**
     * Called for PHASE: stores the server's current phase for client-side checks.
     *
     * @param payload the phase name in its message
     */
    private void processPhase(Payload payload) {
        try {
            currentPhase = Phase.valueOf(payload.getMessage());
            System.out.println("[Phase] " + currentPhase);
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
        System.out.println("===== Round " + currentRound + " =====");
        User me = myUser();
        if (me != null && me.isReady() && !me.isEliminated()) {
            System.out.println("Make your choice: /pick r (Rock), /pick p (Paper), /pick s (Scissors)");
        } else {
            System.out.println("(You are watching this round)");
        }
    }

    /**
     * Called for TIMER: shows the seconds left in the ready check or action window.
     *
     * @param payload seconds remaining in its message
     */
    private void processTimer(Payload payload) {
        if (currentPhase == Phase.READY) {
            System.out.println("[Timer] Ready check closes in " + payload.getMessage() + "s");
        } else {
            System.out.println("[Timer] " + payload.getMessage() + "s left to pick");
        }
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
        System.out.println("You picked " + optionName(payload.getMessage()) + " (only you can see this)");
    }

    /**
     * Called for CHOICE_SUBMITTED: marks that a player chose without learning the option.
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
            System.out.println(nameOf(payload.getClientId()) + " has chosen");
        } else if (payload.getClientId() != clientId) {
            user.setChoice(null);
        }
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
    }

    /**
     * Called for POINTS: replaces the local score with the server's total.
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
    }

    /** Called for RESET: clears all local game state while staying connected. */
    private void processReset() {
        knownUsers.values().forEach(User::resetGameState);
        currentRound = 0;
        currentPhase = Phase.READY;
        System.out.println("Local game state cleared");
    }

    /** Prints the roster with each user's public game state. */
    private void printUserList() {
        long ready = knownUsers.values().stream().filter(User::isReady).count();
        System.out.println("Known clients (phase " + currentPhase
                + (currentRound > 0 ? ", round " + currentRound : "") + ", " + ready + "/" + knownUsers.size()
                + (currentPhase == Phase.READY ? " ready" : " playing") + "):");
        knownUsers.values().stream()
                .sorted(java.util.Comparator.comparingLong(User::getClientId))
                .forEach(user -> {
                    StringBuilder line = new StringBuilder("  " + nameOf(user.getClientId()));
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
                });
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
    }

    /**
     * Called by processPayload() for CLIENT_ID, the registration confirmation.
     * Records this client's server-assigned identity and displays it.
     *
     * @param confirmation the accepted name and assigned positive ID
     */
    private void processClientId(ConnectionPayload confirmation) {
        clientId = confirmation.getClientId();
        knownUsers.put(clientId, new User(clientId, confirmation.getClientName()));
        System.out.println("Connected as " + confirmation.getClientName() + "#" + clientId);
    }

    /**
     * Called by processPayload() for SERVER_JOIN.
     * Adds the new identity to the local map and displays the join notice.
     *
     * @param connection the identity of the user who joined
     */
    private void processServerJoin(ConnectionPayload connection) {
        User user = new User(connection.getClientId(), connection.getClientName());
        knownUsers.putIfAbsent(user.getClientId(), user);
        System.out.println(user.getDisplayName() + " joined");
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
            System.out.println(user.getDisplayName() + " left");
        }
    }

    /**
     * Called by processPayload() for MESSAGE responses.
     * Displays the text already prepared by the server, including reversal results.
     *
     * @param payload the server message containing display text
     */
    private void processMessage(Payload payload) {
        System.out.println(payload.getMessage());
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
            System.out.println("Disconnected");
        }
    }

    /** Read keyboard input until quit or end-of-input, then close the connection. */
    public void start() {
        System.out.println("Client started; waiting for input. Commands: /name <name>, /connect <host>:<port>,"
                + " /ready, /pick <r|p|s>, /users, /disconnect, /quit");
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

    /** Start the course's terminal client. */
    public static void main(String[] args) {
        new Client().start();
    }
}