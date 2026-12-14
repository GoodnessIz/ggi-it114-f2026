package Project.Server;
import Project.Common.*;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

/** Accepts connections and selects the recipients of each message. */
public class Server {

    private final ConcurrentHashMap<Long, ServerThread> connectedClients = new ConcurrentHashMap<>();
    private final List<ServerThread> disconnectedBuffer = new ArrayList<>();
    private volatile boolean isRunning = true;
    private volatile ServerSocket listener;
    private long nextClientId = 1;
    // ggi 11/25/2026 - Milestone 2: game rules/state live in GameServer; Server keeps connections
    private final GameServer gameServer = new GameServer(this);

    /** Register resource cleanup for JVM shutdown. */
    public Server() {
        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown));
    }

    /** Accept connections and give each socket its own handler thread. */
    private void start(int port) {
        try (ServerSocket serverSocket = new ServerSocket(port)) {
            listener = serverSocket;
            System.out.println("Server listening on " + port);
            while (isRunning) {
                Socket client = serverSocket.accept();
                new ServerThread(client, this, this::onServerThreadInitialized).start();
            }
        } catch (IOException e) {
            if (isRunning) {
                System.out.println("Server error: " + e.getMessage());
            }
        } finally {
            shutdown();
        }
    }

    /** Stop acceptance and close current connections without holding the registry lock. */
    private void shutdown() {
        isRunning = false;
        gameServer.shutdown();
        try {
            if (listener != null) {
                listener.close();
            }
        } catch (IOException e) {
            System.out.println("Could not close listener: " + e.getMessage());
        }
        // Socket close does not wait for a handler's callback or hold the registry lock.
        for (ServerThread client : connectedClients.values()) {
            client.disconnect();
        }
    }

    /**
     * Receives ServerThread's initialization callback after its streams open and
     * processClientConnect() accepts a name. Assigns and confirms a positive ID
     * before adding this connection to the active clients.
     *
     * @param client the initialized connection joining the server
     */
    private synchronized void onServerThreadInitialized(ServerThread client) {
        if (!client.isRunning()) {
            return;
        }
        client.setClientId(nextAvailableClientId());
        if (!client.sendClientId()) {
            client.disconnect();
            return;
        }
        if (!syncExistingUsersTo(client) || !client.isRunning()) {
            return;
        }
        connectedClients.put(client.getClientId(), client);
        sendServerJoin(client);
        // ggi 11/25/2026 - send the joiner the current permitted game state
        gameServer.syncGameState(client);
    }

    /**
     * Collects the current User records for initialization or a /users request.
     * The recipient's ServerThread bundles the snapshot; a failed send closes it.
     *
     * @param recipient the connection that needs the snapshot
     * @return true if the local write completed, not a delivery acknowledgment
     */
    private boolean syncExistingUsersTo(ServerThread recipient) {
        List<User> users = new ArrayList<>();
        for (ServerThread existing : connectedClients.values()) {
            users.add(existing.getUser());
        }
        if (!recipient.sendServerSync(users)) {
            recipient.disconnect();
            return false;
        }
        return true;
    }


    /**
     * Called by onServerThreadInitialized() after the newcomer is registered.
     * Asks each recipient's ServerThread to bundle the new User as a join event.
     *
     * @param client the newly registered connection
     */
    private void sendServerJoin(ServerThread client) {
        sendOrDisconnect(recipient -> recipient.sendServerJoin(client.getUser()));
    }

    /**
     * Called while registering a connection to choose an unused positive ID.
     * Restarts at 1 after overflow so reserved nonpositive IDs are never assigned.
     *
     * @return a positive ID not currently used by a connected client
     */
    private long nextAvailableClientId() {
        while (true) {
            if (nextClientId <= 0) {
                nextClientId = 1;
            }
            long candidate = nextClientId++;
            if (!connectedClients.containsKey(candidate)) {
                return candidate;
            }
        }
    }

    /** Close this connection and queue one leave event on its first removal. */
    private void removeClient(ServerThread client) {
        client.disconnect();
        if (connectedClients.remove(client.getClientId(), client)) {
            disconnectedBuffer.add(client);
        }
    }

    /**
     * Handles an explicit client disconnect request from
     * {@code ServerThread.processDisconnect()}. Uses the same cleanup as a lost connection.
     *
     * @param client the connection that requested disconnection
     */
    protected synchronized void handleDisconnect(ServerThread client) {
        onServerThreadDisconnected(client);
    }

    /**
     * Cleans up after ServerThread reports a closed connection or handleDisconnect()
     * handles a client request. Repeated calls do not produce duplicate leave notices.
     *
     * @param client the connection to remove
     */
    protected synchronized void onServerThreadDisconnected(ServerThread client) {
        removeClient(client);
        processDisconnectedBuffer();
    }

    /**
     * Handles a /users request from ServerThread.processGetUserList().
     * Reuses the initial-sync path to send a current snapshot only to the requester.
     *
     * @param requester the connection asking for the current user list
     */
    protected synchronized void handleGetUserList(ServerThread requester) {
        if (!syncExistingUsersTo(requester)) {
            removeClient(requester);
            processDisconnectedBuffer();
        }
    }

    /**
     * Handles a client's intent to send chat, passed here by
     * {@code ServerThread.processMessage()} after it reads the payload.
     * Formats ordinary text and asks each recipient's ServerThread to send it.
     *
     * @param sender the connection that requested the action
     * @param text the chat text supplied by that client
     */
    protected synchronized void handleMessage(ServerThread sender, String text) {
        String message = sender.getDisplayName() + ": " + text;
        routeChat(sender, message);
    }

    /**
     * ggi 12/08/2026 - Milestone 3 chat routing. While a session runs, a spectator's chat is
     * multicast only to the other spectators, so it never reaches the active-player chat.
     * Players' chat still goes to everyone (spectators may watch it).
     *
     * @param sender  the chatting connection
     * @param message the already formatted display text
     */
    private void routeChat(ServerThread sender, String message) {
        if (gameServer.isSpectator(sender)) {
            String line = "[Spectators] " + message;
            multicast(recipient -> gameServer.isSpectator(recipient),
                    recipient -> recipient.sendMessage(sender.getClientId(), line));
        } else {
            sendBroadcast(sender.getClientId(), message);
        }
    }

    /**
     * Handles a client's reverse request, passed here by
     * {@code ServerThread.processReverse()} as ordinary text.
     * Broadcasts the reversed result using the requesting client's identity.
     *
     * @param sender the connection that requested the reversal
     * @param text the text to reverse
     */
    protected synchronized void handleReverseText(ServerThread sender, String text) {
        String message = sender.getDisplayName() + ": " + new StringBuilder(text).reverse();
        routeChat(sender, message);
    }

    /**
     * Routes chat or a server notice to all connected clients.
     * ServerThread.sendMessage() creates the payload for each recipient.
     *
     * @param clientId the sender's ID, or DEFAULT_CLIENT_ID for a server notice
     * @param message the display text to send
     */
    private void sendBroadcast(long clientId, String message) {
        sendOrDisconnect(recipient -> recipient.sendMessage(clientId, message));
    }

    /** Try each current recipient and queue failed connections for removal. */
    private void sendPass(Function<ServerThread, Boolean> sendAction) {
        for (ServerThread client : List.copyOf(connectedClients.values())) {
            if (!sendAction.apply(client)) {
                removeClient(client);
            }
        }
    }

    /** Complete a send pass before processing its disconnect notices. */
    private void sendOrDisconnect(Function<ServerThread, Boolean> sendAction) {
        sendPass(sendAction);
        processDisconnectedBuffer();
    }

    /**
     * Finishes cleanup after a send pass or a connection-close callback.
     * Drains queued departures, including any further failures found while sending
     * leave notices, instead of starting a recursive cleanup call.
     */
    private void processDisconnectedBuffer() {
        while (!disconnectedBuffer.isEmpty()) {
            ServerThread departed = disconnectedBuffer.remove(0);
            System.out.println("Removed " + departed.getDisplayName());
            sendLeaveNotice(departed);
            // ggi 11/25/2026 - also remove the departed client from game participation
            gameServer.onClientRemoved(departed);
        }
    }

    /**
     * Called by processDisconnectedBuffer() for each removed connection.
     * Asks the remaining ServerThreads to send the departure; sendPass() queues
     * any further failures for the existing cleanup loop.
     *
     * @param departed the removed connection whose User identifies the departure
     */
    private void sendLeaveNotice(ServerThread departed) {
        sendPass(recipient -> recipient.sendLeaveNotice(departed.getUser()));
    }

    // ------------------------------------------------------------------
    // ggi 11/25/2026 - Milestone 2: game access and recipient selection
    // ------------------------------------------------------------------

    /**
     * Gives ServerThread process methods access to the game handlers.
     *
     * @return this server's game session owner
     */
    protected GameServer getGameServer() {
        return gameServer;
    }

    /** @return the number of registered connections */
    protected int getConnectedCount() {
        return connectedClients.size();
    }

    /** @return a snapshot of registered connections ordered by client ID */
    protected List<ServerThread> getConnectedClients() {
        List<ServerThread> clients = new ArrayList<>(connectedClients.values());
        clients.sort(Comparator.comparingLong(ServerThread::getClientId));
        return clients;
    }

    /**
     * Broadcast: runs one ServerThread send method for every connected client.
     * Failed connections are removed through the normal cleanup path.
     *
     * @param sendAction the send*() call to make on each recipient
     */
    protected synchronized void broadcast(Function<ServerThread, Boolean> sendAction) {
        sendOrDisconnect(sendAction);
    }

    /**
     * Multicast: runs a send method only for the connected clients the filter selects.
     *
     * @param filter     chooses the recipients
     * @param sendAction the send*() call to make on each selected recipient
     */
    protected synchronized void multicast(Predicate<ServerThread> filter, Function<ServerThread, Boolean> sendAction) {
        sendOrDisconnect(recipient -> !filter.test(recipient) || sendAction.apply(recipient));
    }

    /**
     * Unicast: runs a send method for one client, such as a private pick
     * confirmation or a rejection reason.
     *
     * @param recipient  the only client that receives the data
     * @param sendAction the send*() call to make on that recipient
     */
    protected synchronized void unicast(ServerThread recipient, Function<ServerThread, Boolean> sendAction) {
        if (!sendAction.apply(recipient)) {
            removeClient(recipient);
            processDisconnectedBuffer();
        }
    }

    /** Validate the optional port argument and start the server. */
    public static void main(String[] args) {
        int port = 3000;
        try {
            if (args.length > 0) {
                port = Integer.parseInt(args[0]);
            }
            if (port < 1 || port > 65535) {
                System.out.println("Port must be between 1 and 65535");
                return;
            }
        } catch (NumberFormatException e) {
            System.out.println("Port must be a whole number");
            return;
        }
        new Server().start(port);
    }
}
