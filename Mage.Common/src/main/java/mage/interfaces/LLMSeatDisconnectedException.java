package mage.interfaces;

import java.util.UUID;

/**
 * A client-key seat's browser connection is gone: the prompt could not be
 * delivered ("No browser session for LLM seat …"), or the seat's browser never
 * answered inside the bridge timeout.
 *
 * <p>The seat is carried so the game that ends on this failure can leave that
 * seat OUT of the technical winner choice and record its opponent as the
 * winner (settled contract): the seat that lost its connection never wins
 * such a game. The engine cannot see the web proxy's grace timer, but every
 * dead-connection failure passes through this registry, which knows the
 * payload's seat.
 *
 * <p>Extends {@link IllegalStateException} so {@code LLMClient.sendViaBridge}
 * keeps wrapping it exactly as before ("LLM bridge unavailable: No browser
 * session for LLM seat …"); the message is always the one the transport
 * already produced, so existing message-based classifiers are unchanged.
 */
public class LLMSeatDisconnectedException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    private final UUID seatId;

    public LLMSeatDisconnectedException(UUID seatId, String message) {
        super(message);
        if (seatId == null) {
            throw new IllegalArgumentException(
                    "a seat-disconnect failure must carry the seat's player id");
        }
        this.seatId = seatId;
    }

    public LLMSeatDisconnectedException(UUID seatId, String message, Throwable cause) {
        super(message, cause);
        if (seatId == null) {
            throw new IllegalArgumentException(
                    "a seat-disconnect failure must carry the seat's player id");
        }
        this.seatId = seatId;
    }

    /** The player id of the seat whose browser connection is gone. */
    public UUID getSeatId() {
        return seatId;
    }
}
