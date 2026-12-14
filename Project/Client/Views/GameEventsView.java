package Project.Client.Views;

import Project.Client.Interfaces.IGameFlowEvents;
import Project.Client.Interfaces.IGameTimerEvents;
import Project.Client.Interfaces.IMessageEvents;
import Project.Common.Phase;
import java.awt.BorderLayout;
import java.awt.Font;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.Timer;

// ggi 12/08/2026 - Milestone 3: Game Events (lock-ins, battle log, away/spectator notices) and the
// named countdown. The server sends only the START value of each countdown; this view counts down
// locally, so no per-second network traffic is needed and every client shows the same time.

/** Display game notices and the named countdown below the game controls. */
public final class GameEventsView extends JPanel implements IMessageEvents, IGameFlowEvents, IGameTimerEvents {
    private static final int REFRESH_MS = 250;
    private static final long NANOS_PER_MILLISECOND = 1_000_000L;
    private static final long MILLIS_PER_SECOND = 1_000L;
    private static final long NO_END_TIME = 0L;

    private final Consumer<Runnable> updateView;
    private Phase lastPhase = Phase.READY;
    private final JTextArea messages = new JTextArea(8, 20);
    private final JLabel timerLabel = new JLabel();
    private final Timer displayTimer = new Timer(REFRESH_MS, event -> updateTimerLabel());
    private long endTimeNanos = NO_END_TIME;

    /** Build the countdown label and scrolling game log on the EDT. */
    public GameEventsView(Consumer<Runnable> updateView) {
        super(new BorderLayout());
        this.updateView = updateView;
        setBorder(BorderFactory.createTitledBorder("Game events"));
        messages.setEditable(false);
        messages.setLineWrap(true);
        messages.setWrapStyleWord(true);
        timerLabel.setFont(timerLabel.getFont().deriveFont(Font.BOLD, 15f));
        timerLabel.setBorder(BorderFactory.createEmptyBorder(2, 4, 4, 4));
        add(timerLabel, BorderLayout.NORTH);
        add(new JScrollPane(messages), BorderLayout.CENTER);
        updateTimerLabel();
    }

    /** Display game notices (lock-ins, battles, away/spectator events, rejections) on the EDT. */
    @Override
    public void onMessage(String message, boolean showInChat) {
        if (!showInChat) {
            updateView.accept(() -> append(message));
        }
    }

    /**
     * A phase change ends the previous countdown; the server starts the next one with a TIMER payload
     * sent after the phase, so the label always matches the phase it is shown in.
     */
    @Override
    public void onPhaseChanged(Phase phase) {
        updateView.accept(() -> {
            if (phase != lastPhase) {
                append("Phase: " + phase);
                lastPhase = phase;
            }
            showTime(0);
        });
    }

    /** Restart the local countdown from the server's remaining time on the EDT. */
    @Override
    public void onTimerChanged(int remainingMillis) {
        updateView.accept(() -> showTime(remainingMillis));
    }

    /** Display a notice and scroll to the latest line. */
    private void append(String message) {
        messages.append(message + System.lineSeparator());
        messages.setCaretPosition(messages.getDocument().getLength());
    }

    /** Reset or restart just the visual countdown from the server's remaining time. */
    public void showTime(int remainingMillis) {
        if (remainingMillis <= 0) {
            endTimeNanos = NO_END_TIME;
            displayTimer.stop();
        } else {
            endTimeNanos = System.nanoTime() + remainingMillis * NANOS_PER_MILLISECOND;
            displayTimer.start();
        }
        updateTimerLabel();
    }

    /** Clear the notices and stop the timer when leaving the connection. */
    public void clear() {
        lastPhase = Phase.READY;
        messages.setText("");
        showTime(0);
    }

    /** The countdown is named by the phase it belongs to: ready check or round. */
    private String countdownName() {
        return lastPhase == Phase.READY ? "Ready check countdown" : "Round countdown";
    }

    /** Refresh the local approximation without sending a network message. */
    private void updateTimerLabel() {
        if (endTimeNanos == NO_END_TIME) {
            timerLabel.setText(countdownName() + ": --");
            return;
        }
        long left = Math.max(0, (endTimeNanos - System.nanoTime()) / NANOS_PER_MILLISECOND);
        timerLabel.setText(countdownName() + ": " + ((left + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND) + "s");
        if (left == 0) {
            displayTimer.stop();
        }
    }
}
