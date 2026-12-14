package Project.Client.Interfaces;

// ggi 12/08/2026 - Milestone 3: one callback feeds two panels so chat and Game Events stay separate

/** Messages delivered to the chat and game events views. */
public interface IMessageEvents extends IClientEvents {
    /** Deliver text to the chat transcript when showInChat is true, or to game events otherwise. */
    void onMessage(String message, boolean showInChat);
}
