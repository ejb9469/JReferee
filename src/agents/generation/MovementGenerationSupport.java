package agents.generation;

import agents.encoding.MovementEncoding;
import game.GameState_Movement;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** Shared validation and phase dispatch for movement proposal generators. */
final class MovementGenerationSupport {

    private MovementGenerationSupport() { }

    static List<ActionCandidate> generate(ActionGenerationRequest request, LegalOrderCatalog catalog,
                                          ActionGenerator fallback,
                                          Supplier<List<ActionCandidate>> movement) {
        requireMatches(request, catalog);
        return request.state() instanceof GameState_Movement
                ? movement.get() : List.copyOf(fallback.generate(request, catalog));
    }

    static MovementEncoding encoding(ActionGenerationRequest request, LegalOrderCatalog catalog,
                                     String description) {
        requireMatches(request, catalog);
        if (!(request.state() instanceof GameState_Movement movement))
            throw new IllegalArgumentException(description + " proposals require a movement state");
        return new MovementEncoding(movement, request.power());
    }

    static LegalOrderCatalog catalog(ActionGenerationRequest request, MovementEncoding encoding) {
        Objects.requireNonNull(request, "request");
        LegalOrderCatalog catalog = Objects.requireNonNull(encoding, "encoding").catalog();
        requireMatches(request, catalog);
        return catalog;
    }

    private static void requireMatches(ActionGenerationRequest request, LegalOrderCatalog catalog) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(catalog, "catalog").requireMatches(request.state(), request.power());
    }
}
