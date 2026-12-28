package io.catalog;

import io.json.JsonAccess;
import io.json.JsonReader;
import parsing.ParseException;

import java.text.Normalizer;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/** Search helpers shared by catalog-consumers.
 *
 * @author Evan B.
 */
public final class CatalogSearch {

    public enum MatchMode { ALL, ANY }

    private static final JsonAccess JSON = new JsonAccess(ParseException::new);

    private CatalogSearch() {}

    public static List<CatalogGame> findByParticipants(
            CatalogStore store, Collection<String> names, MatchMode mode
    ) {
        return findByParticipants(store, names, mode,
                game -> participantNames(game.source().source(), game.sourcePayload()));
    }

    /**
     * Scans the catalog using case-insensitive, whole-name matching.
     *
     * <p>The extractor returns participant names for each game's source format.
     * Return an empty collection when participant names are unavailable.
     * Malformed payloads should raise an exception. Extraction errors propagate.
     *
     * <p>The caller retains ownership of the store.
     * This method performs no writes.
     */
    public static List<CatalogGame> findByParticipants(
            CatalogStore store,
            Collection<String> requestedNames,
            MatchMode mode,
            Function<? super CatalogGame, ? extends Collection<String>> extractNames
    ) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(extractNames, "extractNames");
        Predicate<Collection<String>> matchesNames = participantMatcher(requestedNames, mode);
        List<CatalogGame> matches = new ArrayList<>();
        for (CatalogGame game : store.findAll()) {
            Collection<String> participants = Objects.requireNonNull(
                    extractNames.apply(game), "Participant names for " + game.id());
            if (matchesNames.test(participants))
                matches.add(game);
        }
        return List.copyOf(matches);
    }

    /** Prepares one query for use with streamed database rows or an in-memory index. */
    public static Predicate<Collection<String>> participantMatcher(
            Collection<String> names, MatchMode mode
    ) {
        Objects.requireNonNull(mode, "mode");
        Set<String> requested = normalizedNames(names, "requestedNames");
        if (requested.isEmpty())
            throw new IllegalArgumentException("At least one participant name is required");
        return namesInGame -> {
            Set<String> participants = normalizedNames(namesInGame, "participantNames");
            return switch (mode) {
                case ALL -> participants.containsAll(requested);
                case ANY -> !Collections.disjoint(participants, requested);
            };
        };
    }

    /** Reads stored participant fields. An empty result means no names are available. */
    public static List<String> participantNames(GameSource source, String payload) {
        Objects.requireNonNull(source, "source");
        Map<String, Object> root = JSON.object(
                JsonReader.read(Objects.requireNonNull(payload, "payload")), "$");
        Object schema = root.get("schema");
        if (source == GameSource.LOCAL_FILE) {
            if ("jreferee-webdiplomacy-raw-v1".equals(schema))
                source = GameSource.WEBDIPLOMACY;
            else if ("jreferee-backstabbr-raw-v1".equals(schema))
                source = GameSource.BACKSTABBR;
            else if ("jreferee-game-history-v1".equals(schema))
                source = GameSource.JREFEREE_RECORD;
            else if (schema == null && root.containsKey("GamePhases"))
                source = GameSource.DIPLOBN;
            else
                throw new ParseException("$", "Unsupported local game format for participant search");
        }
        Set<String> names = new LinkedHashSet<>();
        switch (source) {
            case DIPLOBN -> {
                if (schema != null || !root.containsKey("GamePhases"))
                    throw new ParseException("$", "Expected a DiploBN game");
                Map<String, Object> players = JSON.optionalObject(root, "Players", "$");
                if (players != null)
                    players.forEach((power, value) -> addName(names, value, "$.Players." + power));
            }
            case WEBDIPLOMACY -> {
                if (!"jreferee-webdiplomacy-raw-v1".equals(schema))
                    throw new ParseException("$.schema", "Expected a webDiplomacy raw bundle");
                Map<String, Object> envelope = JSON.object(root.get("game"), "$.game");
                String json = JSON.string(envelope.get("json"), "$.game.json");
                if (!SourceFingerprints.sha256Hex(json).equals(
                        JSON.string(envelope.get("sha256"), "$.game.sha256")))
                    throw new ParseException("$.game", "Document fingerprint mismatch");
                Map<String, Object> game = JSON.object(JsonReader.read(json), "$.game.json");
                int gameId = JSON.integer(root.get("gameID"), "$.gameID");
                if (JSON.integer(game.get("schema"), "$.game.schema") != 1
                        || gameId <= 0 || JSON.integer(game.get("gameID"), "$.game.gameID") != gameId
                        || !"game".equals(game.get("file")))
                    throw new ParseException("$.game", "Unsupported or mismatched game document");
                if (game.containsKey("identitiesHidden")
                        && JSON.bool(game.get("identitiesHidden"), "$.game.identitiesHidden"))
                    return List.of();
                if (game.get("members") != null) {
                    for (Object raw : JSON.array(game.get("members"), "$.game.members")) {
                        Map<String, Object> member = JSON.object(raw, "$.game.members[]");
                        Map<String, Object> user = JSON.optionalObject(member, "user", "$.game.members[]");
                        if (user != null)
                            addName(names, user.get("username"), "$.game.members[].user.username");
                    }
                }
                if (game.get("civilDisorders") != null) {
                    for (Object raw : JSON.array(game.get("civilDisorders"), "$.game.civilDisorders")) {
                        Map<String, Object> member = JSON.object(raw, "$.game.civilDisorders[]");
                        addName(names, member.get("username"), "$.game.civilDisorders[].username");
                    }
                }
            }
            case BACKSTABBR -> {
                if (!"jreferee-backstabbr-raw-v1".equals(schema))
                    throw new ParseException("$.schema", "Expected a Backstabbr raw bundle");
            }
            case JREFEREE_RECORD -> {
                if (!"jreferee-game-history-v1".equals(schema))
                    throw new ParseException("$.schema", "Expected a JReferee game history");
            }
            case LOCAL_FILE -> throw new IllegalStateException("Local format was not resolved");
        }
        return List.copyOf(names);
    }

    private static void addName(Set<String> names, Object value, String path) {
        if (value != null) {
            String name = JSON.string(value, path).strip();
            if (!name.isEmpty())
                names.add(name);
        }
    }

    private static Set<String> normalizedNames(Collection<String> names, String label) {
        Objects.requireNonNull(names, label);
        Set<String> normalized = new HashSet<>();
        for (String name : names) {
            Objects.requireNonNull(name, label + " contains a null name");
            String trimmed = name.strip();
            if (trimmed.isEmpty())
                throw new IllegalArgumentException(label + " contains a blank name");
            normalized.add(Normalizer.normalize(
                    trimmed.toLowerCase(Locale.ROOT), Normalizer.Form.NFC));
        }
        return normalized;
    }

}