package Project.Client.Views;

import Project.Client.Interfaces.IGameChoiceEvents;
import Project.Client.Interfaces.IGameFlowEvents;
import Project.Client.Interfaces.IGameSettingsEvents;
import Project.Client.Interfaces.IPlayerEvents;
import Project.Common.Constants;
import Project.Common.Phase;
import Project.Common.User;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;

// ggi 12/08/2026 - Milestone 3: the game area. It shows the READY panel (ready button, "N / M ready",
// creator-only settings) until the server starts a session, then the choice buttons. This class only
// DISPLAYS accepted state and forwards clicks; GameServer decides whether any click is valid, so a
// disabled button is a convenience, not the rule.

/** Pick the ready panel or the play controls from the current server phase. */
public final class GameView extends JPanel
        implements IGameFlowEvents, IPlayerEvents, IGameChoiceEvents, IGameSettingsEvents {
    private static final String READY_CARD = "ready";
    private static final String PLAY_CARD = "play";
    private static final Color MUTED = new Color(110, 110, 110);

    private final Consumer<Runnable> updateView;
    private final Runnable markReady;
    private final Consumer<String> pick;
    private final Consumer<Boolean> setAway;
    private final BiConsumer<String, Boolean> changeSetting;

    private final CardLayout phaseLayout = new CardLayout();
    private final JPanel phaseCards = new JPanel(phaseLayout);
    private final JLabel phaseLabel = new JLabel("Phase: READY");
    private final JLabel roundLabel = new JLabel("Round: 0");
    private final JLabel roleLabel = new JLabel("");
    private final JButton awayButton = new JButton("Go Away");

    // ready panel
    private final JLabel readyCount = new JLabel("0 / " + Constants.MIN_PLAYERS + " ready");
    private final JButton readyButton = new JButton("Ready");
    private final JLabel creatorLabel = new JLabel();
    // ggi 12/08/2026 - host-only controls, always visible in the status area: RPS3/RPS5 mode + pick cooldown
    private static final String RPS3 = "RPS3 (Rock Paper Scissors)";
    private static final String RPS5 = "RPS5 (+ Lizard & Spock)";
    private final JComboBox<String> modeBox = new JComboBox<>(new String[] { RPS3, RPS5 });
    private final JCheckBox cooldownBox = new JCheckBox("Pick cooldown");
    private final JLabel hostNote = new JLabel(" ");

    // play panel
    private final Map<String, JButton> choiceButtons = new LinkedHashMap<>();
    private final JLabel choiceStatus = new JLabel(" ");
    private final JLabel rulesLabel = new JLabel(" ");

    // display copies of accepted state
    private Phase phase = Phase.READY;
    private User me;
    private boolean extended;
    private boolean cooldown;
    private String myChoice;
    private String blocked;
    private boolean sittingOut;
    private boolean updatingControls;   // true while code (not the user) sets the mode combo
    private boolean anyChosen;          // someone has locked in this round (the host cannot switch mode then)
    private String creatorName = "";

    /**
     * Build the status bar, ready panel and choice panel on the EDT.
     *
     * @param updateView    runs a Swing update on the EDT
     * @param markReady     asks the server to mark this player ready
     * @param pick          asks the server to lock in an option (r, p, s, l, k)
     * @param setAway       asks the server to mark this player away (true) or back (false)
     * @param changeSetting asks the server to change a creator setting; the server may refuse
     */
    public GameView(Consumer<Runnable> updateView, Runnable markReady, Consumer<String> pick,
            Consumer<Boolean> setAway, BiConsumer<String, Boolean> changeSetting) {
        super(new BorderLayout(6, 6));
        this.updateView = updateView;
        this.markReady = markReady;
        this.pick = pick;
        this.setAway = setAway;
        this.changeSetting = changeSetting;
        setBorder(BorderFactory.createTitledBorder("Game"));

        JPanel status = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 4));
        status.add(phaseLabel);
        status.add(roundLabel);
        status.add(roleLabel);
        status.add(readyButton);
        status.add(awayButton);
        JPanel top = new JPanel(new BorderLayout());
        top.add(status, BorderLayout.NORTH);
        JPanel host = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        host.add(new JLabel("Mode:"));
        host.add(modeBox);
        host.add(cooldownBox);
        hostNote.setForeground(MUTED);
        host.add(hostNote);
        top.add(host, BorderLayout.SOUTH);
        add(top, BorderLayout.NORTH);
        // The controls never decide by themselves: they send the request, then snap back to the last
        // server-accepted value until the server's SETTING echo arrives and sets it for real.
        modeBox.addActionListener(event -> {
            if (!updatingControls) {
                changeSetting.accept(Constants.SETTING_EXTENDED, modeBox.getSelectedItem() == RPS5);
                updateControls();
            }
        });
        cooldownBox.addActionListener(event -> {
            changeSetting.accept(Constants.SETTING_COOLDOWN, cooldownBox.isSelected());
            cooldownBox.setSelected(cooldown);
        });

        phaseCards.add(buildReadyPanel(), READY_CARD);
        phaseCards.add(buildPlayPanel(), PLAY_CARD);
        add(phaseCards, BorderLayout.CENTER);

        awayButton.addActionListener(event -> setAway.accept(me == null || !me.isAway()));
        showPhase(Phase.READY);
    }

    /** Ready button, "N / M ready", the session creator and the creator-only settings. */
    private JPanel buildReadyPanel() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));
        readyCount.setFont(readyCount.getFont().deriveFont(Font.BOLD, 22f));
        readyButton.setFont(readyButton.getFont().deriveFont(Font.BOLD, 16f));
        readyButton.addActionListener(event -> markReady.run());

        JLabel title = new JLabel("Ready check");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 16f));
        JLabel hint = new JLabel("The first player to click Ready becomes the session creator.");
        hint.setForeground(MUTED);

        for (JPanel row : List.of(left(title), left(readyCount), left(creatorLabel),
                left(hint))) {
            panel.add(row);
            panel.add(javax.swing.Box.createVerticalStrut(8));
        }
        return panel;
    }

    /** Left-align one component inside a row so BoxLayout keeps a tidy column. */
    private static JPanel left(java.awt.Component component) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        row.add(component);
        return row;
    }

    /** Rock / Paper / Scissors buttons (Lizard and Spock appear only when the creator enabled them). */
    private JPanel buildPlayPanel() {
        JPanel panel = new JPanel(new BorderLayout(6, 10));
        panel.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 10));
        addChoice(buttons, "r", "Rock");
        addChoice(buttons, "p", "Paper");
        addChoice(buttons, "s", "Scissors");
        addChoice(buttons, "l", "Lizard");
        addChoice(buttons, "k", "Spock");
        panel.add(buttons, BorderLayout.CENTER);

        JPanel text = new JPanel();
        text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));
        choiceStatus.setFont(choiceStatus.getFont().deriveFont(Font.BOLD, 14f));
        rulesLabel.setForeground(MUTED);
        text.add(choiceStatus);
        text.add(rulesLabel);
        panel.add(text, BorderLayout.SOUTH);
        return panel;
    }

    private void addChoice(JPanel row, String option, String label) {
        JButton button = new JButton(label);
        button.setPreferredSize(new Dimension(105, 52));
        button.setFont(button.getFont().deriveFont(Font.BOLD, 14f));
        button.addActionListener(event -> pick.accept(option));
        choiceButtons.put(option, button);
        row.add(button);
    }

    // ------------------------------------------------------------------
    // Callbacks from Client (each hops onto the EDT through updateView)
    // ------------------------------------------------------------------

    /** Swap between the ready panel and the game panel when the server changes phase. */
    @Override
    public void onPhaseChanged(Phase newPhase) {
        updateView.accept(() -> showPhase(newPhase));
    }

    /** Show the current round on the EDT. */
    @Override
    public void onRoundChanged(int round) {
        updateView.accept(() -> roundLabel.setText("Round: " + round));
    }

    /** Refresh the ready count, creator, role and controls from the public User copies. */
    @Override
    public void onPlayersChanged(long clientId, List<User> players) {
        updateView.accept(() -> showPlayers(clientId, players));
    }

    /** Remember this player's private pick, the cooldown-blocked option and sit-out status. */
    @Override
    public void onChoiceStateChanged(String myChoice, String blocked, boolean sittingOut) {
        updateView.accept(() -> {
            this.myChoice = myChoice;
            this.blocked = blocked;
            this.sittingOut = sittingOut;
            updateControls();
        });
    }

    /** Show the settings the server accepted. */
    @Override
    public void onSettingsChanged(boolean extended, boolean cooldown) {
        updateView.accept(() -> {
            this.extended = extended;
            this.cooldown = cooldown;
            updateControls();
        });
    }

    // ------------------------------------------------------------------
    // Rendering (EDT only)
    // ------------------------------------------------------------------

    /** Display the server phase; READY shows the ready panel again after a session ends. */
    public void showPhase(Phase newPhase) {
        this.phase = newPhase;
        phaseLabel.setText("Phase: " + newPhase);
        if (newPhase == Phase.READY) {
            roundLabel.setText("Round: 0");
        }
        phaseLayout.show(phaseCards, newPhase == Phase.READY ? READY_CARD : PLAY_CARD);
        updateControls();
    }

    /** Update the ready count, creator label and local role from the roster copies. */
    private void showPlayers(long clientId, List<User> players) {
        me = null;
        int readyTotal = 0;
        creatorName = "";
        anyChosen = false;
        for (User player : players) {
            if (player.isReady()) {
                readyTotal++;
            }
            if (player.hasChosen()) {
                anyChosen = true;
            }
            if (player.isCreator()) {
                creatorName = player.getDisplayName();
            }
            if (player.getClientId() == clientId) {
                me = player;
            }
        }
        // "required" = everyone who can still ready up (away users are not waited for), but never fewer than
        // MIN_PLAYERS. This mirrors GameServer.countAvailableUsers(): the session starts at once when
        // that many are ready, or when the ready-check timer ends with at least MIN_PLAYERS ready.
        int required = (int) players.stream().filter(p -> !p.isAway() || p.isReady()).count();
        readyCount.setText(readyTotal + " / " + Math.max(Constants.MIN_PLAYERS, required) + " ready");
        updateControls();
    }

    /** Whether this client may enable the given choice button right now (the server re-checks every pick). */
    private boolean canPick(String option) {
        boolean allowedOption = extended || "rps".contains(option);
        return phase == Phase.CHOOSING && me != null && me.isReady() && !me.isEliminated()
                && !me.isAway() && !sittingOut && myChoice == null
                && allowedOption && !option.equals(blocked);
    }

    /** Enable controls and set status text from the latest accepted values. */
    private void updateControls() {
        boolean inReadyCheck = phase == Phase.READY;
        boolean iAmReady = me != null && me.isReady();
        boolean iAmCreator = me != null && me.isCreator();
        boolean creatorKnown = !creatorName.isEmpty();

        // ready panel
        readyButton.setEnabled(inReadyCheck && me != null && !iAmReady);
        readyButton.setVisible(inReadyCheck);
        readyButton.setText(iAmReady ? "Ready ✓" : "Ready");
        creatorLabel.setText(creatorKnown ? "Session creator: " + creatorName + (iAmCreator ? " (you)" : "")
                : "No ready check yet");
        // host-only controls: enabled for the session creator when the server would accept a change
        boolean canChange = iAmCreator && (phase != Phase.CHOOSING || !anyChosen);
        updatingControls = true;
        modeBox.setSelectedItem(extended ? RPS5 : RPS3);
        updatingControls = false;
        modeBox.setEnabled(canChange);
        cooldownBox.setEnabled(canChange);
        cooldownBox.setSelected(cooldown);
        hostNote.setText(iAmCreator ? (canChange ? "You are the host" : "Locked until the round ends")
                : creatorKnown ? "Only the host (" + creatorName + ") can change these" : "Host = first player to click Ready");

        // status bar
        awayButton.setText(me != null && me.isAway() ? "I'm Back" : "Go Away");
        awayButton.setEnabled(me != null);
        roleLabel.setText(roleText());

        // play panel
        for (Map.Entry<String, JButton> entry : choiceButtons.entrySet()) {
            String option = entry.getKey();
            JButton button = entry.getValue();
            boolean extra = "lk".contains(option);
            button.setVisible(!extra || extended);
            button.setEnabled(canPick(option));
            button.setToolTipText(option.equals(blocked) && cooldown
                    ? "Cooldown: you picked this last round" : null);
        }
        // HTML lets long status sentences wrap inside the panel instead of being cut off
        choiceStatus.setText("<html><body style='width:380px'>" + choiceText().trim() + "</body></html>");
        rulesLabel.setText("Mode: " + (extended ? "RPS5" : "RPS3") + (cooldown ? " \u00b7 pick cooldown ON" : ""));
    }

    /** Short description of this client's role in the session. */
    private String roleText() {
        if (me == null) {
            return "";
        }
        if (phase == Phase.READY) {
            return me.isAway() ? "You: away" : "";
        }
        if (!me.isReady()) {
            return "You: spectating";
        }
        if (me.isEliminated()) {
            return "You: eliminated";
        }
        return me.isAway() ? "You: away (sitting out)" : "You: playing";
    }

    /** Explain why the buttons are on or off, so a blocked control is never a mystery. */
    private String choiceText() {
        if (me == null || phase == Phase.READY) {
            return " ";
        }
        if (!me.isReady()) {
            return "You are spectating - you can watch, but not play, until the next session.";
        }
        if (me.isEliminated()) {
            return "You are eliminated - you can keep watching.";
        }
        if (me.isAway() || sittingOut) {
            return me.isAway() ? "You are away - you are skipped this round (no penalty)."
                    : "You were away this round - you rejoin next round.";
        }
        if (phase == Phase.RESOLVING) {
            return "Round over - results are in Game events.";
        }
        if (myChoice != null) {
            return "You locked in " + optionName(myChoice) + " (only you can see this). Waiting for the others...";
        }
        if (blocked != null && cooldown) {
            return "Choose your move. Cooldown: " + optionName(blocked) + " is blocked this round.";
        }
        return "Choose your move.";
    }

    private static String optionName(String option) {
        return switch (option) {
            case "r" -> "Rock";
            case "p" -> "Paper";
            case "s" -> "Scissors";
            case "l" -> "Lizard";
            case "k" -> "Spock";
            default -> option;
        };
    }
}
