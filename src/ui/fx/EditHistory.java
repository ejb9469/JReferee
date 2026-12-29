package ui.fx;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

/** Bounded, in-memory edit history; navigation can refresh the current restore context. */
public final class EditHistory<S> {
    private record Edit<S>(String label, S before, S after) {}
    private static final int LIMIT = 100;
    private final BiPredicate<S, S> sameContent;
    private final Deque<Edit<S>> undo = new ArrayDeque<>();
    private final Deque<Edit<S>> redo = new ArrayDeque<>();
    private S current;
    private Object group;
    private long lastEdit;

    public EditHistory(BiPredicate<S, S> sameContent) {
        this.sameContent = Objects.requireNonNull(sameContent);
    }

    public void reset(S state) {
        current = Objects.requireNonNull(state);
        undo.clear();
        redo.clear();
        endGroup();
    }

    public void record(String label, S state, Object group) {
        Objects.requireNonNull(label);
        Objects.requireNonNull(state);
        if (current == null) {
            reset(state);
            return;
        }
        if (sameContent.test(current, state)) {
            current = state;
            return;
        }
        long now = System.nanoTime();
        S before = current;
        if (group != null && group.equals(this.group) && !undo.isEmpty()
                && now - lastEdit < 1_000_000_000L)
            before = undo.removeLast().before();
        boolean changed = !sameContent.test(before, state);
        if (changed)
            undo.addLast(new Edit<>(label, before, state));
        while (undo.size() > LIMIT)
            undo.removeFirst();
        redo.clear();
        current = state;
        this.group = changed ? group : null;
        lastEdit = now;
    }

    public void refreshContext(S state) {
        if (current != null && sameContent.test(current, state))
            current = state;
    }

    public void endGroup() { group = null; }
    public boolean canUndo() { return !undo.isEmpty(); }
    public boolean canRedo() { return !redo.isEmpty(); }
    public String undoLabel() { return canUndo() ? undo.getLast().label() : ""; }
    public String redoLabel() { return canRedo() ? redo.getLast().label() : ""; }

    public void undo(Consumer<S> restore) {
        if (!canUndo())
            return;
        Edit<S> edit = undo.getLast();
        restore.accept(edit.before());
        undo.removeLast();
        redo.addLast(new Edit<>(edit.label(), edit.before(), current));
        current = edit.before();
        endGroup();
    }

    public void redo(Consumer<S> restore) {
        if (!canRedo())
            return;
        Edit<S> edit = redo.getLast();
        restore.accept(edit.after());
        redo.removeLast();
        undo.addLast(new Edit<>(edit.label(), current, edit.after()));
        current = edit.after();
        endGroup();
    }
}
