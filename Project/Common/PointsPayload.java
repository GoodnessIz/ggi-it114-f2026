package Project.Common;

// ggi 11/25/2026 - Milestone 2: authoritative score update

/**
 * Carries one player's total score, accumulated on the server-side User.
 * Clients overwrite their local copy with this value instead of doing their
 * own arithmetic, so every client shows the same score.
 */
public class PointsPayload extends Payload {
    private int points;

    public PointsPayload() {
        setPayloadType(PayloadType.POINTS);
    }

    /**
     * @param clientId the player whose score changed
     * @param points   that player's new total
     */
    public PointsPayload(long clientId, int points) {
        setPayloadType(PayloadType.POINTS);
        setClientId(clientId);
        this.points = points;
    }

    public int getPoints() {
        return points;
    }

    public void setPoints(int points) {
        this.points = points;
    }

    @Override
    public String toString() {
        return String.format("PointsPayload[%s] Client Id [%s] Points: [%d]",
                getPayloadType(), getClientId(), points);
    }
}
