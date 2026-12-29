package ui.fx;

import java.util.*;

/** Owns open documents and navigation state without retaining UI nodes. */
public final class ViewerSession {
    private static final class OpenDocument {
        final GameDocument document;
        int turn;

        OpenDocument(GameDocument document) {
            this.document = document;
            turn = document.firstTurn();
        }
    }

    private final Map<String, OpenDocument> documents = new LinkedHashMap<>();
    private GameDocument selected;

    public GameDocument open(GameDocument candidate) {
        Objects.requireNonNull(candidate);
        return documents.computeIfAbsent(candidate.id(), key -> new OpenDocument(candidate)).document;
    }

    public Optional<GameDocument> find(String id) {
        return Optional.ofNullable(documents.get(id)).map(open -> open.document);
    }

    public Optional<GameDocument> findSource(String context) {
        return documents.values().stream().map(open -> open.document)
                .filter(document -> document.annotations().gameId().equals(context)).findFirst();
    }

    public List<GameDocument> documents() {
        return documents.values().stream().map(open -> open.document).toList();
    }

    public List<GameDocument> dirtyDocuments() {
        return documents().stream().filter(GameDocument::dirty).toList();
    }

    public Optional<GameDocument> selected() { return Optional.ofNullable(selected); }

    public Optional<GameDocument> branchSource(GameDocument branch) {
        return branch.branchOrigin().flatMap(origin -> find(origin.documentId())
                .filter(source -> origin.turn() >= source.firstTurn() && origin.matches(source)));
    }

    public List<GameDocument> branchesFrom(GameDocument source, int turn) {
        if (turn < source.firstTurn())
            return List.of();
        return documents().stream().filter(document -> document.branchOrigin()
                .filter(origin -> origin.turn() == turn && origin.matches(source)).isPresent()).toList();
    }

    public int turn(GameDocument document) {
        OpenDocument open = requireOpen(document);
        open.turn = Math.clamp(open.turn, document.firstTurn(), document.history().positions().size() - 1);
        return open.turn;
    }

    public void select(GameDocument document, int turn) {
        OpenDocument open = requireOpen(document);
        Objects.checkIndex(turn, document.history().positions().size());
        if (turn < document.firstTurn())
            throw new IllegalArgumentException("Choose a phase at or after this branch's source phase.");
        open.turn = turn;
        selected = document;
    }

    public void clearSelection() { selected = null; }

    /** Call after the caller has handled unsaved changes and removed all views. */
    public void close(GameDocument document) {
        requireOpen(document);
        documents.remove(document.id());
        if (selected == document)
            selected = null;
    }

    private OpenDocument requireOpen(GameDocument document) {
        Objects.requireNonNull(document);
        OpenDocument open = documents.get(document.id());
        if (open == null || open.document != document)
            throw new IllegalArgumentException("Document is not open in this session.");
        return open;
    }
}
