package Project.Common;

// ggi 11/25/2026 - Milestone 2: true/false game status for one client

/**
 * Carries a true/false flag about the client named by the inherited client ID.
 * Used for READY (ready/participant), CHOICE_SUBMITTED (has chosen, option hidden)
 * and ELIMINATED. The base Payload has only a String message, so a typed boolean
 * avoids parsing text and makes the intent clear in logs.
 */
public class BoolPayload extends Payload {
    private boolean value;

    public BoolPayload() {
    }

    /**
     * @param type     READY, CHOICE_SUBMITTED, or ELIMINATED
     * @param clientId the player the flag describes (not necessarily the recipient)
     * @param value    the flag's value
     */
    public BoolPayload(PayloadType type, long clientId, boolean value) {
        setPayloadType(type);
        setClientId(clientId);
        this.value = value;
    }

    // ggi 12/08/2026 - Milestone 3: SETTING and AWAY reuse this class; the setting name rides in the message
    /**
     * @param type     SETTING
     * @param clientId the user the change is about / who made it
     * @param value    the flag's value
     * @param name     the setting name (see Constants.SETTING_*)
     */
    public BoolPayload(PayloadType type, long clientId, boolean value, String name) {
        this(type, clientId, value);
        setMessage(name);
    }

    public boolean isValue() {
        return value;
    }

    public void setValue(boolean value) {
        this.value = value;
    }

    @Override
    public String toString() {
        return String.format("BoolPayload[%s] Client Id [%s] Value: [%s]",
                getPayloadType(), getClientId(), value);
    }
}
