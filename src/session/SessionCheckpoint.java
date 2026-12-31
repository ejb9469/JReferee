package session;

import domain.GamePhase;
import domain.Nation;
import game.*;
import game.press.PressMessage;
import game.record.*;

import java.time.Duration;
import java.time.Instant;
import java.util.*;


/** Privileged in-memory checkpoint, including private press and rollback history. */
public record SessionCheckpoint(
        UUID id,
        GameState initial,
        SessionRules rules,
        Frame current,
        List<Frame> rollback
) {

    public record Submission(long version, Optional<PhaseOrders> orders, boolean ready) {
        public Submission {
            Objects.requireNonNull(orders, "orders");
            if (version < 0 || ready && orders.isEmpty())
                throw new IllegalArgumentException("Invalid submission state");
        }
    }

    /** A complete accepted state of the session. */
    public record Frame(
            SessionStatus status,
            PhaseTicket phase,
            GameState position,
            GameRecord record,
            Optional<Instant> deadline,
            Optional<Duration> remaining,
            Optional<SessionOutcome> outcome,
            Map<Nation, Submission> submissions
    ) {
        public Frame {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(phase, "phase");
            position = plainPosition(position);
            Objects.requireNonNull(record, "record");
            Objects.requireNonNull(deadline, "deadline");
            Objects.requireNonNull(remaining, "remaining");
            Objects.requireNonNull(outcome, "outcome");
            submissions = Map.copyOf(submissions);
            if (!submissions.keySet().equals(EnumSet.allOf(Nation.class)))
                throw new IllegalArgumentException("Submission state is required for every nation");
            for (var entry : submissions.entrySet())
                if (entry.getValue().orders().isPresent())
                    OrderBook.validate(position, entry.getKey(), entry.getValue().orders().orElseThrow());
            if (!phase.sessionId().equals(record.id()) || !phase.moment().equals(position.moment())
                    || !record.latestBoard().equals(position.board())
                    || !record.pressHistory().capturedPhase().equals(position.moment()))
                throw new IllegalArgumentException("Checkpoint position and archive disagree");
            if (status != SessionStatus.ACTIVE && deadline.isPresent()
                    || status != SessionStatus.PAUSED && remaining.isPresent()
                    || remaining.filter(Duration::isNegative).isPresent()
                    || (status == SessionStatus.FINISHED) != outcome.isPresent())
                throw new IllegalArgumentException("Checkpoint lifecycle and timing disagree");
            if (!record.resolvedPhases().isEmpty())
                requireSuccessor(position, record.resolvedPhases().getLast());
        }
    }

    public SessionCheckpoint {
        Objects.requireNonNull(id, "id");
        initial = plainPosition(initial);
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(current, "current");
        rollback = List.copyOf(rollback);
        validateFrame(id, initial, rules, current);
        List<ResolvedPhaseRecord> phases = current.record().resolvedPhases();
        if (rollback.size() != phases.size())
            throw new IllegalArgumentException("Rollback history must cover every recorded phase");
        // Each entry describes its own starting phase, including powers eliminated later.
        for (int index = 0; index < rollback.size(); index++) {
            Frame prior = rollback.get(index);
            validateFrame(id, initial, rules, prior);
            if (prior.status() != SessionStatus.ACTIVE
                    || !prior.record().resolvedPhases().equals(phases.subList(0, index))
                    || !prior.position().moment().equals(phases.get(index).gameMoment())
                    || !prior.position().board().equals(phases.get(index).boardBefore()))
                throw new IllegalArgumentException("Rollback entry does not precede its recorded phase");
            List<PressMessage> before = prior.record().pressMessages();
            List<PressMessage> after = (index + 1 < rollback.size() ? rollback.get(index + 1) : current)
                    .record().pressMessages();
            if (before.size() > after.size() || !after.subList(0, before.size()).equals(before))
                throw new IllegalArgumentException("Rollback press must be an append-order prefix");
        }
    }

    private static void validateFrame(UUID id, GameState initial, SessionRules rules, Frame frame) {
        GameRecord record = frame.record();
        if (!id.equals(record.id()) || !rules.rulesetId().equals(record.rulesetId())
                || !initial.moment().equals(record.initialMoment()) || !initial.board().equals(record.initialBoard())
                || record.resolvedPhases().isEmpty() && !initial.equals(frame.position()))
            throw new IllegalArgumentException("Checkpoint identity or initial position differs");
        if (frame.status() == SessionStatus.CREATED
                && (!record.resolvedPhases().isEmpty() || !record.pressMessages().isEmpty()
                || !frame.submissions().equals(OrderBook.empty())))
            throw new IllegalArgumentException("An unstarted session cannot contain activity");
        boolean timed = rules.phaseLength(frame.position().moment()).isPresent();
        if (frame.deadline().isPresent() != (timed && frame.status() == SessionStatus.ACTIVE)
                || frame.remaining().isPresent() != (timed && frame.status() == SessionStatus.PAUSED))
            throw new IllegalArgumentException("Checkpoint deadline differs from the phase rules");
        if (frame.remaining().isPresent() && frame.remaining().orElseThrow()
                .compareTo(rules.phaseLength(frame.position().moment()).orElseThrow()) > 0)
            throw new IllegalArgumentException("Paused duration exceeds the phase allowance");
        Optional<SessionOutcome> ending = SessionOutcome.at(frame.position(), rules);
        if (frame.status() != SessionStatus.CREATED && !frame.outcome().equals(ending))
            throw new IllegalArgumentException("Checkpoint outcome differs from the game position");
        for (PressMessage message : record.pressMessages())
            if (!rules.allowsPress(message.phase(), message.audience()))
                throw new IllegalArgumentException("Checkpoint press contradicts the session rules");
    }

    static GameState plainPosition(GameState position) {
        Objects.requireNonNull(position, "position");
        GameMoment moment = position.moment().gameMoment();
        return switch (position) {
            case GameState_Movement state -> new GameState_Movement(moment, state.board());
            case GameState_Retreats state -> new GameState_Retreats(moment, state.board(), state.movementResult());
            case GameState_Adjustments state ->
                    new GameState_Adjustments(moment, state.board(), state.fallRetreatResult());
        };
    }

    private static void requireSuccessor(GameState position, ResolvedPhaseRecord phase) {
        GamePhase nextPhase;
        int year = phase.gameMoment().year();
        switch (phase) {
            case MovementPhaseRecord movement -> {
                boolean spring = movement.gameMoment().gamePhase() == GamePhase.SPRING_MOVEMENT;
                boolean dislodged = !movement.result().dislodgements().isEmpty();
                nextPhase = spring
                        ? dislodged ? GamePhase.SPRING_RETREAT : GamePhase.FALL_MOVEMENT
                        : dislodged ? GamePhase.FALL_RETREAT : GamePhase.WINTER_ADJUSTMENT;
                if (position instanceof GameState_Retreats retreats
                        && !retreats.movementResult().equals(movement.result())
                        || position instanceof GameState_Adjustments adjustments
                        && !adjustments.fallRetreatResult().movementResult().equals(movement.result()))
                    throw new IllegalArgumentException("Checkpoint lost its movement continuation");
            }
            case RetreatPhaseRecord retreats -> {
                nextPhase = retreats.gameMoment().gamePhase() == GamePhase.SPRING_RETREAT
                        ? GamePhase.FALL_MOVEMENT : GamePhase.WINTER_ADJUSTMENT;
                if (position instanceof GameState_Adjustments adjustments
                        && !adjustments.fallRetreatResult().equals(retreats.result()))
                    throw new IllegalArgumentException("Checkpoint lost its retreat continuation");
            }
            case AdjustmentPhaseRecord ignored -> {
                year = Math.incrementExact(year);
                nextPhase = GamePhase.SPRING_MOVEMENT;
            }
        }
        if (!position.moment().equals(new GameMoment(year, nextPhase)))
            throw new IllegalArgumentException("Checkpoint does not follow its final recorded phase");
    }

}
