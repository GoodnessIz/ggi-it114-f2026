package Project.Client.Views;

import Project.Client.Interfaces.IGameFlowEvents;
import Project.Client.Interfaces.IPlayerEvents;
import Project.Common.Phase;
import Project.Common.User;
import java.awt.BorderLayout;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;

// ggi 12/08/2026 - Milestone 3: the roster. It only displays the list Client already sorted
// (points high to low, ties by client ID) so every client shows the same order.

/** Display names, IDs, points, game state and away status for every connected user. */
public final class UserListView extends JPanel implements IPlayerEvents, IGameFlowEvents {
    private final Consumer<Runnable> updateView;
    private final DefaultListModel<User> rows = new DefaultListModel<>();
    private final UserListItem renderer = new UserListItem();
    private final JList<User> list = new JList<>(rows);

    /** Build the scrolling player list. */
    public UserListView(Consumer<Runnable> updateView) {
        super(new BorderLayout());
        this.updateView = updateView;
        setBorder(BorderFactory.createTitledBorder("Users (by points)"));
        list.setCellRenderer(renderer);
        list.setToolTipText("Sorted by points, ties by ID. Green dot: ready/playing. Orange dot: has chosen. "
                + "Gray: away. Struck through: eliminated. Star: session creator.");
        add(new JScrollPane(list), BorderLayout.CENTER);
    }

    /** Redraw the roster from the public User copies on the EDT. */
    @Override
    public void onPlayersChanged(long clientId, List<User> players) {
        updateView.accept(() -> showPlayers(players));
    }

    /** The rows are worded differently during the ready check and during a session. */
    @Override
    public void onPhaseChanged(Phase phase) {
        updateView.accept(() -> {
            renderer.setPhase(phase);
            list.repaint();
        });
    }

    /** Render accepted public values on the EDT. Passing an empty list clears the view. */
    public void showPlayers(List<User> players) {
        rows.clear();
        rows.addAll(players);
    }
}
