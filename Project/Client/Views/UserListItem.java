package Project.Client.Views;

import Project.Common.Phase;
import Project.Common.User;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.ListCellRenderer;

// ggi 12/08/2026 - Milestone 3: one roster row (name#ID, points, game state, away gray-out)

/** Draw one roster row from the public User copy supplied by JList. */
public final class UserListItem extends JPanel implements ListCellRenderer<User> {
    private static final int INDICATOR_SIZE = 9;
    private static final Color READY_COLOR = new Color(27, 128, 77);
    private static final Color CHOSEN_COLOR = new Color(174, 102, 18);
    private static final Color ELIMINATED_COLOR = new Color(176, 38, 38);
    private static final Color AWAY_COLOR = new Color(150, 150, 150);

    private final JLabel name = new JLabel();
    private final JLabel totals = new JLabel();
    private final JPanel ready = createIndicator(READY_COLOR);
    private final JPanel chosen = createIndicator(CHOSEN_COLOR);
    private Phase phase = Phase.READY;

    /** Lay out the name and indicators above the points and status text. */
    public UserListItem() {
        super(new BorderLayout());
        setBorder(BorderFactory.createEmptyBorder(3, 5, 3, 5));
        JPanel indicators = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 2));
        indicators.setOpaque(false);
        indicators.add(ready);
        indicators.add(chosen);
        JPanel heading = new JPanel(new BorderLayout());
        heading.setOpaque(false);
        heading.add(name, BorderLayout.CENTER);
        heading.add(indicators, BorderLayout.EAST);
        add(heading, BorderLayout.NORTH);
        add(totals, BorderLayout.SOUTH);
    }

    /** The row wording depends on the phase (ready check vs. session). */
    void setPhase(Phase phase) {
        this.phase = phase;
    }

    /**
     * Configure the reusable row each time Swing draws a User.
     * Rules: away rows are grayed; eliminated rows are struck through in red; the ready dot means
     * "ready" before a session and "playing" during one; the orange dot means "has chosen" (never which option).
     */
    @Override
    public Component getListCellRendererComponent(JList<? extends User> list, User user,
            int index, boolean selected, boolean hasFocus) {
        setBackground(selected ? list.getSelectionBackground() : list.getBackground());
        Color foreground = selected ? list.getSelectionForeground() : list.getForeground();
        if (user.isAway()) {
            foreground = AWAY_COLOR; // grayed out so everyone sees who is away
        }
        String label = user.getDisplayName() + (user.isCreator() ? "  ★" : "");
        StringBuilder state = new StringBuilder();
        if (phase == Phase.READY) {
            state.append(user.isReady() ? "ready" : "not ready");
        } else if (user.isReady()) {
            if (user.isEliminated()) {
                state.append("eliminated");
            } else if (phase == Phase.CHOOSING) {
                state.append(user.hasChosen() ? "chosen" : (user.isAway() ? "skipped" : "choosing"));
            } else {
                state.append("playing");
            }
        }
        if (user.isAway()) {
            state.append(state.length() > 0 ? " · " : "").append("away");
        }
        boolean strike = phase != Phase.READY && user.isReady() && user.isEliminated();
        name.setText(strike ? "<html><strike>" + escape(label) + "</strike></html>" : label);
        name.setForeground(strike && !selected ? ELIMINATED_COLOR : foreground);
        totals.setForeground(foreground);
        totals.setText(user.getPoints() + " pts" + (state.length() > 0 ? " · " + state : ""));

        ready.setOpaque(user.isReady());
        chosen.setOpaque(phase == Phase.CHOOSING && user.isReady() && user.hasChosen());
        getAccessibleContext().setAccessibleName(label + ", " + totals.getText());
        return this;
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;");
    }

    /** Make a colored outline that the renderer can fill when its status is active. */
    private static JPanel createIndicator(Color color) {
        JPanel indicator = new JPanel();
        indicator.setPreferredSize(new Dimension(INDICATOR_SIZE, INDICATOR_SIZE));
        indicator.setBackground(color);
        indicator.setBorder(BorderFactory.createLineBorder(color));
        return indicator;
    }
}
