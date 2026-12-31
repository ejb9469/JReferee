package game.press;

import java.util.Objects;


/** Message identity within its source archive. */
public record PressSource(String provider, String externalMessageId) {

    public PressSource {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(externalMessageId, "externalMessageId");

        if (provider.isBlank() || externalMessageId.isBlank())
            throw new IllegalArgumentException("Press source identifiers must not be blank");

        // Include the source game ID when message IDs are only unique within a game.
    }

}