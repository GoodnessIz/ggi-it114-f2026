package Project.Client.Views;

import Project.Common.Constants;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;

// ggi 12/08/2026 - Milestone 3: connection screen (host, port and username; no account login)

/** First screen. Collect the server address and username, then let ClientUI connect. */
public final class ConnectionView extends JPanel {
    private final JTextField host = new JTextField("localhost", 16);
    private final JTextField port = new JTextField(String.valueOf(Constants.DEFAULT_PORT), 6);
    private final JTextField username = new JTextField(16);
    private final JButton connect = new JButton("Connect");
    private final JLabel status = new JLabel("Enter a server and a username");

    /**
     * Build the form. Pressing Enter in any field or clicking Connect runs the same action.
     *
     * @param join action supplied by ClientUI that validates the fields and connects
     */
    public ConnectionView(Runnable join) {
        super(new GridBagLayout());
        JPanel form = new JPanel(new GridBagLayout());
        form.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Rock Paper Scissors - Connect"),
                BorderFactory.createEmptyBorder(8, 12, 12, 12)));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(5, 5, 5, 5);
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;

        addRow(form, c, 0, "Host", host);
        addRow(form, c, 1, "Port", port);
        addRow(form, c, 2, "Username", username);
        c.gridx = 0;
        c.gridy = 3;
        c.gridwidth = 2;
        form.add(connect, c);
        c.gridy = 4;
        form.add(status, c);
        add(form);

        connect.addActionListener(event -> join.run());
        host.addActionListener(event -> join.run());
        port.addActionListener(event -> join.run());
        username.addActionListener(event -> join.run());
    }

    private static void addRow(JPanel form, GridBagConstraints c, int row, String label, JTextField field) {
        c.gridwidth = 1;
        c.gridy = row;
        c.gridx = 0;
        c.weightx = 0;
        form.add(new JLabel(label), c);
        c.gridx = 1;
        c.weightx = 1;
        form.add(field, c);
    }

    /** Return the host entered on this screen. */
    public String getHost() { return host.getText().trim(); }

    /** Return the port text so ClientUI can validate it. */
    public String getPort() { return port.getText().trim(); }

    /** Return the username to send in the connection request. */
    public String getUserName() { return username.getText().trim(); }

    /** Display a validation message or connection status; the button is disabled while connecting. */
    public void showStatus(String message, boolean connecting) {
        status.setText(message);
        connect.setEnabled(!connecting);
    }
}
