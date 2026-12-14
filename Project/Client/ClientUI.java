package Project.Client;

import Project.Client.Interfaces.IConnectionEvents;
import Project.Client.Views.ChatView;
import Project.Client.Views.ConnectionView;
import Project.Client.Views.GameEventsView;
import Project.Client.Views.GameView;
import Project.Client.Views.UserListView;
import Project.Common.Constants;
import Project.Common.Phase;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Dimension;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;

// ggi 12/08/2026 - Milestone 3: the Swing window. ClientUI owns no game rules. It (1) switches between
// the connection screen and the game screen, (2) turns control clicks into Client send*() calls on one
// ordered worker thread, and (3) hops every server callback onto the Swing EDT (updateView).
// Flow of one action: button click (EDT) -> enqueue() -> Client.sendX() -> server decides ->
// Client.processX() updates its copy -> view callback -> updateView() -> widgets change on the EDT.

/** Navigate the Swing screens, forward user actions, and respond to connection events. */
public final class ClientUI extends JPanel implements IConnectionEvents {
    private static final String WINDOW_TITLE = "Rock Paper Scissors";
    private static final String CONNECTION_CARD = "connection";
    private static final String GAME_CARD = "game";
    private static final Dimension START_SIZE = new Dimension(1150, 740);
    private static final Dimension MIN_SIZE = new Dimension(900, 600);
    private static final int INVALID_PORT = 0;

    private final Client client = Client.INSTANCE;
    private final ExecutorService actions = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "client-ui-actions");
        thread.setDaemon(true);
        return thread;
    });
    private final CardLayout screenLayout = new CardLayout();
    private final JPanel screens = new JPanel(screenLayout);
    private final ConnectionView connectionView = new ConnectionView(this::connectFromFields);
    private final ChatView chatView = new ChatView(this::updateView,
            text -> enqueue(() -> send(() -> client.sendChat(text))));
    private final UserListView users = new UserListView(this::updateView);
    private final GameEventsView events = new GameEventsView(this::updateView);
    private final GameView game = new GameView(this::updateView,
            () -> enqueue(() -> send(client::sendReady)),
            option -> enqueue(() -> send(() -> client.sendPick(option))),
            away -> enqueue(() -> send(() -> client.sendAway(away))),
            (name, value) -> enqueue(() -> send(() -> client.sendSetting(name, value))));
    private boolean closed;

    /** Assemble the connection and game screens on the EDT. */
    public ClientUI() {
        if (!SwingUtilities.isEventDispatchThread()) {
            throw new IllegalStateException("Construct ClientUI on the EDT");
        }
        setLayout(new BorderLayout());
        screens.add(connectionView, CONNECTION_CARD);
        screens.add(buildGameScreen(), GAME_CARD);
        add(screens, BorderLayout.CENTER);
        screenLayout.show(screens, CONNECTION_CARD);
    }

    /** Roster and chat on the left; game area and Game Events (separate from chat) on the right. */
    private JPanel buildGameScreen() {
        JPanel chat = new JPanel(new BorderLayout(6, 6));
        users.setPreferredSize(new Dimension(230, 170));
        chat.add(users, BorderLayout.NORTH);
        chat.add(chatView, BorderLayout.CENTER);
        JPanel gameWithEvents = new JPanel(new BorderLayout(6, 6));
        gameWithEvents.add(game, BorderLayout.CENTER);
        gameWithEvents.add(events, BorderLayout.SOUTH);
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, chat, gameWithEvents);
        split.setResizeWeight(0.45);

        JPanel combined = new JPanel(new BorderLayout());
        JButton disconnect = new JButton("Disconnect");
        disconnect.addActionListener(event -> enqueue(client::disconnectClient));
        JPanel bar = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT));
        bar.add(disconnect);
        combined.add(bar, BorderLayout.NORTH);
        combined.add(split, BorderLayout.CENTER);
        return combined;
    }

    /** Attach once after constructing the frame and register a close cleanup. */
    public void showWindow() {
        if (!SwingUtilities.isEventDispatchThread()) {
            throw new IllegalStateException("Show ClientUI on the EDT");
        }
        JFrame frame = new JFrame(WINDOW_TITLE);
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.setContentPane(this);
        frame.setSize(START_SIZE);
        frame.setMinimumSize(MIN_SIZE);
        frame.setLocationByPlatform(true); // several clients can open without stacking exactly
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosed(WindowEvent event) {
                closeView();
            }
        });
        registerCallbacks();
        frame.setVisible(true);
    }

    /** Register each view before opening a socket so none misses an event. */
    void registerCallbacks() {
        client.registerCallback(this);
        client.registerCallback(chatView);
        client.registerCallback(users);
        client.registerCallback(game);
        client.registerCallback(events);
    }

    /** Detach this view and close only the connection it still observes. */
    void closeView() {
        if (closed) {
            return;
        }
        closed = true;
        events.showTime(0);
        actions.execute(client.unregisterForClose(this, chatView, users, game, events));
        actions.shutdown();
    }

    /** Read the port field, returning zero for invalid input. */
    private int readPort() {
        try {
            int port = Integer.parseInt(connectionView.getPort());
            return port >= Constants.MIN_PORT && port <= Constants.MAX_PORT ? port : INVALID_PORT;
        } catch (NumberFormatException e) {
            return INVALID_PORT;
        }
    }

    /** Validate host, port and username from the form, then connect on the socket worker. */
    private void connectFromFields() {
        String name = connectionView.getUserName();
        String host = connectionView.getHost();
        int port = readPort();
        if (name.isEmpty() || host.isEmpty() || port == INVALID_PORT) {
            connectionView.showStatus("Enter a host, a port from " + Constants.MIN_PORT + " to "
                    + Constants.MAX_PORT + " and a username", false);
            return;
        }
        connectionView.showStatus("Connecting...", true);
        enqueue(() -> {
            try {
                if (!client.connectToServer(name, host, port)) {
                    showConnectionError("Could not connect. Disconnect first or check the entries");
                }
            } catch (IOException e) {
                showConnectionError("Connection failed: " + e.getMessage());
            }
        });
    }

    /** Leave the connection screen open so the user can retry a failed connection. */
    private void showConnectionError(String message) {
        updateView(() -> connectionView.showStatus(message, false));
    }

    private interface Sending { void run() throws IOException; }

    /** Run one socket action; a failed write disconnects. */
    private void send(Sending command) {
        try {
            command.run();
        } catch (IOException e) {
            events.onMessage("Send failed: " + e.getMessage(), false);
            client.disconnectClient();
        }
    }

    /** All UI-triggered network operations use this one ordered worker. */
    void enqueue(Runnable action) {
        if (!closed) {
            actions.execute(action);
        }
    }

    /** Queue one widget update and ignore callbacks for a closed view. */
    private void updateView(Runnable update) {
        SwingUtilities.invokeLater(() -> {
            if (!closed) {
                update.run();
            }
        });
    }

    /** Update the window title and switch screens after a connection event. */
    @Override
    public void onConnectionChanged(boolean connected, String clientName) {
        updateView(() -> {
            if (getTopLevelAncestor() instanceof JFrame frame) {
                frame.setTitle(connected ? WINDOW_TITLE + " - " + clientName : WINDOW_TITLE);
            }
            if (!connected) {
                users.showPlayers(List.of());
                game.showPhase(Phase.READY);
                chatView.clear();
                events.clear();
                connectionView.showStatus("Disconnected. Enter a server to reconnect.", false);
            }
            screenLayout.show(screens, connected ? GAME_CARD : CONNECTION_CARD);
        });
    }

    /** Start the GUI on the EDT while the terminal client keeps its own entry point. */
    public static void main(String[] args) {
        try {
            UIManager.setLookAndFeel("javax.swing.plaf.nimbus.NimbusLookAndFeel");
        } catch (Exception e) {
            // keep the default look and feel
        }
        SwingUtilities.invokeLater(() -> new ClientUI().showWindow());
    }
}
