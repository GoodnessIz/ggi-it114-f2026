package Project.Server;
import Project.Common.*;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.Socket;
import java.util.List;
import java.util.Objects;


/** Owns one socket, its object streams, read loop, and resource cleanup. */
public class ServerThread extends Thread {
    private final Socket client;
    private volatile User user = new User(Constants.DEFAULT_CLIENT_ID, null);
    private final java.util.Timer nameTimer = new java.util.Timer(true);
    private final Server server;
    private final java.util.function.Consumer<ServerThread> onInitializationComplete;
    private volatile ObjectOutputStream out;
    private volatile boolean isRunning;

    /** Keep the accepted socket and the server callback for this one client. */
    protected ServerThread(Socket client, Server server,
            java.util.function.Consumer<ServerThread> onInitializationComplete) {
        this.client = Objects.requireNonNull(client, "Client socket is required");
        this.server = Objects.requireNonNull(server, "Server is required");
        this.onInitializationComplete = Objects.requireNonNull(onInitializationComplete, "Callback is required");
    }

    /** Report whether this connection has completed setup and remains active. */
    public boolean isRunning() {
        return isRunning;
    }

    /**
     * Supplies Server with the ID used to identify this connection in its registry.
     *
     * @return the ID stored in this handler's User record
     */
    public long getClientId() {
        return user.getClientId();
    }

    /**
     * Supplies a display label for Server messages and connection diagnostics.
     *
     * @return the display name from this handler's User record
     */
    public String getDisplayName() {
        return user.getDisplayName();
    }

    /**
     * Supplies Server with ordinary user data for lists and connection events.
     * This handler has a User record; Server does not need a payload to inspect it.
     *
     * @return this handler's current User record
     */
    protected User getUser() {
        return user;
    }

    /**
     * Called by Server during registration after it chooses a positive ID.
     * Replaces this handler's User record while keeping the accepted name.
     *
     * @param value the server-assigned positive client ID
     */
    protected void setClientId(long value) {
        user = new User(value, user.getClientName());
    }

    /**
     * Provides this connection's accepted name when confirming its identity.
     *
     * @return the name stored in this handler's User record
     */
    protected String getClientName() {
        return user.getClientName();
    }

    /**
     * Used by process methods to check whether this connection is registered.
     *
     * @return true after Server assigns a positive client ID
     */
    private boolean isRegistered() {
        return getClientId() > 0;
    }

    /**
     * Called by Server during registration to confirm this client's ID and name.
     * Bundles a CLIENT_ID response for this connection only.
     *
     * @return true if sendToClient() completed the local write
     */
    protected boolean sendClientId() {
        ConnectionPayload payload = new ConnectionPayload();
        payload.setPayloadType(PayloadType.CLIENT_ID);
        payload.setClientId(getClientId());
        payload.setClientName(getClientName());
        return sendToClient(payload);
    }

    /**
     * Called by Server.syncExistingUsersTo() on the connection needing a snapshot.
     * Bundles User records as SERVER_SYNC for the client's local user map.
     *
     * @param users the current user records collected by Server
     * @return true if sendToClient() completed the local write
     */
    protected boolean sendServerSync(List<User> users) {
        UserListPayload payload = new UserListPayload(users);
        payload.setPayloadType(PayloadType.SERVER_SYNC);
        return sendToClient(payload);
    }

    /**
     * Called by Server on each recipient's handler when a user joins.
     * Bundles the new user's identity as SERVER_JOIN.
     *
     * @param user the user who joined, not necessarily this recipient
     * @return true if sendToClient() completed the local write
     */
    protected boolean sendServerJoin(User user) {
        ConnectionPayload payload = new ConnectionPayload();
        payload.setPayloadType(PayloadType.SERVER_JOIN);
        payload.setClientId(user.getClientId());
        payload.setClientName(user.getClientName());
        return sendToClient(payload);
    }

    /** Write a diagnostic labeled with this client's identity. */
    private void info(String message) {
        System.out.println(getDisplayName() + ": " + message);
    }

    /** Notify the server that the streams are ready for communication. */
    private void onInitialized() {
        onInitializationComplete.accept(this);
    }

    /**
     * Called when this handler's receive loop ends.
     * Closes its connection and reports the lifecycle event to Server so the
     * registry and other clients can be updated.
     */
    private void onDisconnected() {
        server.onServerThreadDisconnected(this);
    }

    /**
     * Called by this connection's receive loop after reading a Payload.
     * Routes the request to one process method; that method passes ordinary data
     * to Server.handle*() when the client requests an application action.
     *
     * @param payload the request received from this handler's client
     * @throws ClassCastException if a type requires a different payload subclass;
     *         the receive loop catches and reports it
     */
    private void processPayload(Payload payload) {
        if (payload == null || payload.getPayloadType() == null) {
            info("Ignoring an invalid payload");
            return;
        }
        // ggi 11/25/2026 - log each received payload before routing (timer ticks excluded)
        if (Constants.LOG_PAYLOADS && payload.getPayloadType() != PayloadType.TIMER) {
            info("Received " + payload);
        }
        switch (payload.getPayloadType()) {
            case CLIENT_CONNECT:
                processClientConnect((ConnectionPayload) payload);
                break;
            case MESSAGE:
                processMessage(payload);
                break;
            case REVERSE:
                processReverse(payload);
                break;
            case USERS:
                processGetUserList();
                break;
            case DISCONNECT:
                processDisconnect();
                break;
            case READY:
                processReady();
                break;
            case PICK:
                processPick(payload);
                break;
            case AWAY:
                processAway((BoolPayload) payload);
                break;
            case SETTING:
                processSetting((BoolPayload) payload);
                break;
            default:
                info("Unsupported client message: " + payload.getPayloadType());
                break;
        }
    }

    /**
     * Called by processPayload() for a MESSAGE request.
     * Extracts its text and asks Server.handleMessage() to apply the client's intent.
     *
     * @param payload the client's chat request
     */
    private void processMessage(Payload payload) {
        if (isRegistered() && payload.getMessage() != null) {
            server.handleMessage(this, payload.getMessage());
        }
    }

    /**
     * Called by processPayload() for a REVERSE request.
     * Passes text to Server.handleReverseText(), using an empty string when absent.
     *
     * @param payload the client's reversal request
     */
    private void processReverse(Payload payload) {
        if (!isRegistered()) {
            return;
        }
        server.handleReverseText(this, payload.getMessage() == null ? "" : payload.getMessage());
    }

    /**
     * Called by processPayload() for a USERS request.
     * Passes this connection to Server.handleGetUserList() so only its client
     * receives the requested snapshot.
     */
    private void processGetUserList() {
        if (!isRegistered()) {
            return;
        }
        server.handleGetUserList(this);
    }

    /**
     * Called by processPayload() for a DISCONNECT request.
     * Forwards the client's intent to Server.handleDisconnect(); an unexpected
     * connection close uses the onDisconnected() lifecycle callback instead.
     */
    private void processDisconnect() {
        server.handleDisconnect(this);
    }

    // ggi 11/25/2026 - Milestone 2 game request routing

    /**
     * Called by processPayload() for a READY request.
     * Passes this connection to GameServer.handleReady(); the game validates it.
     */
    private void processReady() {
        if (isRegistered()) {
            server.getGameServer().handleReady(this);
        }
    }

    /**
     * Called by processPayload() for a PICK request.
     * Extracts the option text and passes it to GameServer.handlePick(), which
     * performs the authoritative validation.
     *
     * @param payload the client's pick request; its message holds r, p, or s
     */
    private void processPick(Payload payload) {
        if (isRegistered()) {
            server.getGameServer().handlePick(this, payload.getMessage());
        }
    }

    // ggi 12/08/2026 - Milestone 3 request routing: away status and creator-only settings

    /**
     * Called by processPayload() for AWAY. Passes the requested status to GameServer.handleAway();
     * the identity used is this connection's, never an ID taken from the payload.
     *
     * @param payload carries true (go away) or false (come back)
     */
    private void processAway(BoolPayload payload) {
        if (isRegistered()) {
            server.getGameServer().handleAway(this, payload.isValue());
        }
    }

    /**
     * Called by processPayload() for SETTING. GameServer.handleSetting() decides whether this
     * connection is the session creator and whether the setting may change now.
     *
     * @param payload the setting name (message) and requested value
     */
    private void processSetting(BoolPayload payload) {
        if (isRegistered()) {
            server.getGameServer().handleSetting(this, payload.getMessage(), payload.isValue());
        }
    }

    /**
     * Called by processPayload() for CLIENT_CONNECT before registration.
     * Accepts one nonblank name, stops the name timeout, and invokes the
     * initialization callback so Server can assign an ID and register this client.
     *
     * @param payload the connection request containing the chosen name
     */
    private void processClientConnect(ConnectionPayload payload) {
        if (isRegistered()) {
            return;
        }
        String proposed = payload.getClientName();
        if (proposed == null || proposed.isBlank()) {
            disconnect();
            return;
        }
        user = new User(getClientId(), proposed.trim());
        nameTimer.cancel();
        onInitialized();
    }

    /**
     * Called by Server to send display text to this handler's client.
     * Builds the MESSAGE payload here, keeping payload construction out of Server.
     *
     * @param clientId the message sender's ID, not the recipient's ID
     * @param message the display text for the recipient
     * @return true if sendToClient() completed the local write
     */
    protected boolean sendMessage(long clientId, String message) {
        Payload payload = new Payload();
        payload.setPayloadType(PayloadType.MESSAGE);
        payload.setClientId(clientId);
        payload.setMessage(message);
        return sendToClient(payload);
    }

    /**
     * Called by Server.handleGetUserList() on the requesting client's handler.
     * Bundles the User records and this recipient's ID for the client's "you" label.
     *
     * @param users the current user records collected by Server
     * @return true if sendToClient() completed the local write
     */
    protected boolean sendUserList(List<User> users) {
        UserListPayload payload = new UserListPayload(users);
        payload.setPayloadType(PayloadType.USERS);
        payload.setClientId(getClientId());
        return sendToClient(payload);
    }

    /**
     * Called by Server on each remaining recipient's handler when a user leaves.
     * Sends the departed ID; clients use their stored User for the leave notice.
     *
     * @param user the user who left
     * @return true if sendToClient() completed the local write
     */
    protected boolean sendLeaveNotice(User user) {
        Payload payload = new Payload();
        payload.setPayloadType(PayloadType.SERVER_LEAVE);
        payload.setClientId(user.getClientId());
        return sendToClient(payload);
    }

    // ------------------------------------------------------------------
    // ggi 11/25/2026 - Milestone 2 game send methods.
    // GameServer passes ordinary values; only these methods build payloads.
    // ------------------------------------------------------------------

    /**
     * Sends one player's ready/participant status.
     *
     * @param clientId the player described
     * @param ready    true when ready or participating
     * @return true if the local write completed
     */
    protected boolean sendReady(long clientId, boolean ready) {
        return sendToClient(new BoolPayload(PayloadType.READY, clientId, ready));
    }

    /**
     * Sends the current game phase.
     *
     * @param phase the authoritative phase
     * @return true if the local write completed
     */
    protected boolean sendPhase(Phase phase) {
        return sendText(PayloadType.PHASE, phase.name());
    }

    /**
     * Sends the round number that just started (or is in progress for a late joiner).
     *
     * @param round the round number
     * @return true if the local write completed
     */
    protected boolean sendRound(int round) {
        return sendText(PayloadType.ROUND, String.valueOf(round));
    }

    /**
     * Sends the seconds left in the ready check or action window.
     *
     * @param seconds seconds remaining
     * @return true if the local write completed
     */
    protected boolean sendTimer(int seconds) {
        return sendText(PayloadType.TIMER, String.valueOf(seconds));
    }

    /**
     * Unicast to the picking player only: confirms their own secret choice.
     *
     * @param choice r, p, or s
     * @return true if the local write completed
     */
    protected boolean sendPick(String choice) {
        Payload payload = new Payload();
        payload.setPayloadType(PayloadType.PICK);
        payload.setClientId(getClientId());
        payload.setMessage(choice);
        return sendToClient(payload);
    }

    /**
     * Sends whether a player has chosen this round; the option itself is never included.
     *
     * @param clientId the player described
     * @param chosen   true once that player locked in a choice
     * @return true if the local write completed
     */
    protected boolean sendChoiceSubmitted(long clientId, boolean chosen) {
        return sendToClient(new BoolPayload(PayloadType.CHOICE_SUBMITTED, clientId, chosen));
    }

    /**
     * Sends a player's elimination status.
     *
     * @param clientId   the player described
     * @param eliminated the new status
     * @return true if the local write completed
     */
    protected boolean sendEliminated(long clientId, boolean eliminated) {
        return sendToClient(new BoolPayload(PayloadType.ELIMINATED, clientId, eliminated));
    }

    /**
     * Sends a player's authoritative total score.
     *
     * @param clientId the player whose score changed
     * @param points   the new total
     * @return true if the local write completed
     */
    protected boolean sendPoints(long clientId, int points) {
        return sendToClient(new PointsPayload(clientId, points));
    }

    /**
     * Sends one revealed matchup or missed-pick result line.
     *
     * @param line display text prepared by GameServer
     * @return true if the local write completed
     */
    protected boolean sendBattle(String line) {
        return sendText(PayloadType.BATTLE, line);
    }

    /**
     * Sends the session result and score-sorted final board.
     *
     * @param board display text prepared by GameServer
     * @return true if the local write completed
     */
    protected boolean sendGameOver(String board) {
        return sendText(PayloadType.GAME_OVER, board);
    }

    /**
     * Tells the client to clear all local game state in one message.
     *
     * @return true if the local write completed
     */
    protected boolean sendReset() {
        Payload payload = new Payload();
        payload.setPayloadType(PayloadType.RESET);
        return sendToClient(payload);
    }

    // ggi 12/08/2026 - Milestone 3 send methods

    /**
     * Sends a user's away status (shown as a grayed roster row and a Game Events line).
     *
     * @param clientId the user described
     * @param away     true while away
     * @return true if the local write completed
     */
    protected boolean sendAway(long clientId, boolean away) {
        return sendToClient(new BoolPayload(PayloadType.AWAY, clientId, away));
    }

    /**
     * Sends who the session creator is.
     *
     * @param creatorId the creator's client ID, or DEFAULT_CLIENT_ID for none
     * @return true if the local write completed
     */
    protected boolean sendCreator(long creatorId) {
        Payload payload = new Payload();
        payload.setPayloadType(PayloadType.CREATOR);
        payload.setClientId(creatorId);
        return sendToClient(payload);
    }

    /**
     * Sends one accepted session setting value.
     *
     * @param name  Constants.SETTING_EXTENDED or SETTING_COOLDOWN
     * @param value the accepted value
     * @return true if the local write completed
     */
    protected boolean sendSetting(String name, boolean value) {
        return sendToClient(new BoolPayload(PayloadType.SETTING, Constants.DEFAULT_CLIENT_ID, value, name));
    }

    /**
     * Unicast to one player: the option their pick cooldown blocks this round.
     *
     * @param blockedOption r/p/s/l/k, or null/empty when nothing is blocked
     * @return true if the local write completed
     */
    protected boolean sendCooldown(String blockedOption) {
        return sendText(PayloadType.COOLDOWN, blockedOption == null ? "" : blockedOption);
    }

    /** Builds a base Payload whose message carries simple text data. */
    private boolean sendText(PayloadType type, String text) {
        Payload payload = new Payload();
        payload.setPayloadType(type);
        payload.setMessage(text);
        return sendToClient(payload);
    }

    /**
     * Shared transport method used by this handler's action-specific send methods.
     * Writes the payload unchanged and prevents concurrent sends from interleaving.
     * A successful write does not confirm that the client processed the message.
     *
     * @param payload the already bundled outgoing message
     * @return true if the local write completed; false if unavailable or it failed
     */
    protected synchronized boolean sendToClient(Payload payload) {
        if (!isRunning || out == null || client.isClosed()) {
            return false;
        }
        try {
            out.writeObject(payload);
            out.flush();
            out.reset(); // Release previously written objects from the stream's cache.
            return true;
        } catch (IOException e) {
            info("Send failed: " + e.getMessage());
            return false;
        }
    }

    /** Close the classic socket to release blocked platform-thread I/O. */
    protected void disconnect() {
        isRunning = false;
        try {
            client.close();
        } catch (IOException e) {
            info("Could not close the socket: " + e.getMessage());
        }
    }

    /** Initialize both object streams, receive this client's data, and always clean up. */
    @Override
    public void run() {
        // Both endpoints send and flush their stream header before waiting for input.
        try (Socket connection = client) {
            connection.setSoTimeout(Constants.SETUP_TIMEOUT_MS);
            try (ObjectOutputStream output = new ObjectOutputStream(connection.getOutputStream())) {
                out = output;
                output.flush();
                try (ObjectInputStream input = new ObjectInputStream(connection.getInputStream())) {
                    connection.setSoTimeout(0);
                    isRunning = true;
                    nameTimer.schedule(new java.util.TimerTask() {
                        @Override
                        public void run() {
                            if (getClientName() == null) {
                                disconnect();
                            }
                        }
                    }, Constants.SETUP_TIMEOUT_MS);
                    while (isRunning) {
                        try {
                            processPayload((Payload) input.readObject());
                        } catch (ClassCastException e) {
                            info("Ignoring an invalid payload");
                        } catch (ClassNotFoundException e) {
                            info("Unknown message class: " + e.getMessage());
                        }
                    }
                }
            }
        } catch (IOException e) {
            if (isRunning) {
                info("Connection ended: " + e.getMessage());
            } else {
                info("Connection closed during setup or cleanup");
            }
        } finally {
            disconnect();
            nameTimer.cancel();
            // Notify the server after this handler closes its connection.
            onDisconnected();
        }
    }
}
