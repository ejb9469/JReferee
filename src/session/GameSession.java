package session;

import domain.Nation;
import game.*;
import game.press.*;
import game.record.*;
import session.SessionCheckpoint.Frame;
import session.SessionCheckpoint.Submission;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;


/** Serializes trusted host commands and nation-bound player commands. */
public final class GameSession {

    private final Clock clock;
    private SessionCheckpoint current;

    private GameSession(SessionCheckpoint current, Clock clock) {
        this.current = Objects.requireNonNull(current, "current");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public static GameSession create(UUID id, GameState initial, SessionRules rules, Clock clock) {
        Objects.requireNonNull(rules, "rules");
        initial = SessionCheckpoint.plainPosition(initial);
        rules.ending().checkYear(initial.moment().year());
        rules.scoring().rewards(GameEnder.centers(initial));
        PressHistory press = PressLog.newGame(id, initial.moment()).snapshot(initial.moment());
        GameRecord record = new GameRecord(id, rules.rulesetId(), initial.moment(),
                initial.board(), List.of(), press);
        Frame frame = new Frame(SessionStatus.CREATED, ticket(id, initial), initial, record,
                Optional.empty(), Optional.empty(), Optional.empty(), OrderBook.empty());
        return new GameSession(new SessionCheckpoint(id, initial, rules, frame, List.of()), clock);
    }

    /** Restores timing and rollback history, invalidating outstanding commands. */
    public static GameSession restore(SessionCheckpoint checkpoint, Clock clock) {
        GameSession session = new GameSession(checkpoint, clock);
        Frame before = checkpoint.current();
        // Queued commands from the previous host must acquire the restored window's ticket.
        session.publish(new Frame(before.status(), ticket(checkpoint.id(), before.position()), before.position(),
                before.record(), before.deadline(), before.remaining(), before.outcome(), before.submissions()),
                checkpoint.rollback());
        return session;
    }

    public synchronized void start() {
        requireStatus(SessionStatus.CREATED);
        activate(current.rules().phaseLength(current.current().position().moment()));
    }

    public synchronized void pause() {
        requireStatus(SessionStatus.ACTIVE);
        Frame before = current.current();
        Instant now = clock.instant();
        Optional<Duration> remaining = before.deadline().map(deadline ->
                now.isBefore(deadline) ? Duration.between(now, deadline) : Duration.ZERO);
        publish(new Frame(SessionStatus.PAUSED, ticket(current.id(), before.position()), before.position(),
                before.record(), Optional.empty(), remaining, Optional.empty(), before.submissions()),
                current.rollback());
    }

    public synchronized void resume() {
        requireStatus(SessionStatus.PAUSED);
        activate(current.current().remaining());
    }

    private void activate(Optional<Duration> duration) {
        Frame before = current.current();
        Optional<SessionOutcome> outcome = SessionOutcome.at(before.position(), current.rules());
        Instant now = clock.instant();
        Optional<Instant> deadline = outcome.isPresent() ? Optional.empty() : duration.map(now::plus);
        publish(new Frame(outcome.isPresent() ? SessionStatus.FINISHED : SessionStatus.ACTIVE,
                ticket(current.id(), before.position()), before.position(), before.record(), deadline,
                Optional.empty(), outcome, before.submissions()), current.rollback());
    }

    /** Host-only: issue this handle after authorizing the player. */
    public PlayerSession player(Nation power) {
        return new Player(Objects.requireNonNull(power, "power"));
    }

    public synchronized SessionView.Public view() {
        Frame frame = current.current();
        return new SessionView.Public(frame.phase(), frame.status(), frame.position(),
                frame.deadline(), frame.outcome(), frame.record().publicPress());
    }

    /** Host-only capture for simultaneous decisions. */
    public synchronized Map<Nation, SessionView.Player> decisionViews() {
        Map<Nation, SessionView.Player> views = new EnumMap<>(Nation.class);
        Frame frame = current.current();
        for (Nation power : frame.position().aliveNations())
            views.put(power, playerView(frame, power));
        return Collections.unmodifiableMap(views);
    }

    /** Resolves a ready phase, or a phase whose deadline has elapsed. */
    public synchronized ResolvedPhaseRecord resolve(PhaseTicket expectedPhase) {
        requireActive(expectedPhase);
        Frame before = current.current();
        Instant now = clock.instant();
        if (!OrderBook.ready(before.position(), before.submissions()) && !expired(before, now))
            throw new IllegalStateException("The phase is neither ready nor past its deadline");

        PhaseOrders orders = OrderBook.joint(before.position(), before.submissions());
        // Processors operate on a disposable game until the complete next frame exists.
        Game work = current.rules().createGame(before.position());
        GameRecordBuilder builder = new GameRecordBuilder(current.id(), current.rules().rulesetId(), work);
        TimedGameMoment resolvedAt = new TimedGameMoment(before.position().moment(), now);
        ResolvedPhaseRecord resolved = switch (orders) {
            case PhaseOrders.Movement movement -> builder.resolveMovement(movement.orders(), resolvedAt);
            case PhaseOrders.Retreats retreats -> builder.resolveRetreats(retreats.orders(), resolvedAt);
            case PhaseOrders.Adjustments adjustments -> builder.resolveAdjustments(adjustments.orders(), resolvedAt);
        };
        // Game owns phase skipping and the continuation facts for retreats and adjustments.
        GameState next = work.snapshot();
        PressHistory press = new PressLog(before.record().pressHistory()).snapshot(next.moment());
        List<ResolvedPhaseRecord> phases = new ArrayList<>(before.record().resolvedPhases());
        phases.add(resolved);
        GameRecord record = new GameRecord(current.id(), current.rules().rulesetId(),
                current.initial().moment(), current.initial().board(), phases, press);
        Optional<SessionOutcome> outcome = SessionOutcome.at(next, current.rules());
        Optional<Instant> deadline = outcome.isPresent() ? Optional.empty()
                : current.rules().phaseLength(next.moment()).map(now::plus);
        Frame after = new Frame(outcome.isPresent() ? SessionStatus.FINISHED : SessionStatus.ACTIVE,
                ticket(current.id(), next), next, record, deadline, Optional.empty(), outcome, OrderBook.empty());
        List<Frame> rollback = new ArrayList<>(current.rollback());
        // Preserve the accepted orders and press cutoff before this resolution.
        rollback.add(before);
        publish(after, rollback);
        return resolved;
    }

    /** Restores the preceding phase and pauses it with a fresh deadline allowance. */
    public synchronized SessionView.Public rollbackPhase() {
        if (current.rollback().isEmpty())
            throw new IllegalStateException("No resolved phase is available for rollback");
        Frame restored = current.rollback().getLast();
        // Players review their restored orders before the host resumes the phase.
        Frame after = new Frame(SessionStatus.PAUSED, ticket(current.id(), restored.position()), restored.position(),
                restored.record(), Optional.empty(), current.rules().phaseLength(restored.position().moment()),
                Optional.empty(), OrderBook.unready(restored.submissions()));
        publish(after, current.rollback().subList(0, current.rollback().size() - 1));
        return view();
    }

    /** Host-only: includes every private conversation. */
    public synchronized GameRecord record() {
        return current.current().record();
    }

    /** Host-only: includes pending orders and previous phase checkpoints. */
    public synchronized SessionCheckpoint checkpoint() {
        return current;
    }

    private synchronized SessionView.Player playerView(Nation power) {
        return playerView(current.current(), power);
    }

    private SessionView.Player playerView(Frame frame, Nation power) {
        Submission entry = frame.submissions().get(power);
        return new SessionView.Player(frame.phase(), frame.status(), frame.position(), frame.deadline(),
                frame.outcome(), power, entry.version(), entry.orders(), entry.ready(),
                frame.record().pressHistory().viewFor(power));
    }

    private synchronized long submit(Nation power, PhaseTicket expected, long version, PhaseOrders orders) {
        requirePlayerCommand(power, expected);
        Frame frame = current.current();
        Submission previous = requireVersion(frame, power, version);
        OrderBook.validate(frame.position(), power, orders);
        Submission replacement = new Submission(Math.incrementExact(previous.version()), Optional.of(orders), false);
        replaceSubmissions(frame, OrderBook.put(frame.submissions(), power, replacement));
        return replacement.version();
    }

    private synchronized long ready(Nation power, PhaseTicket expected, long version, boolean ready) {
        requirePlayerCommand(power, expected);
        Frame frame = current.current();
        Submission previous = requireVersion(frame, power, version);
        if (ready && previous.orders().isEmpty())
            throw new IllegalStateException("Submit orders before marking ready");
        if (previous.ready() == ready)
            return previous.version();
        Submission replacement = new Submission(Math.incrementExact(previous.version()), previous.orders(), ready);
        replaceSubmissions(frame, OrderBook.put(frame.submissions(), power, replacement));
        return replacement.version();
    }

    private synchronized PressMessage send(
            Nation power, PhaseTicket expected, UUID id, PressAudience audience, String subject, String body
    ) {
        Instant now = requirePlayerCommand(power, expected);
        Frame frame = current.current();
        if (!current.rules().allowsPress(frame.position().moment(), audience))
            throw new IllegalStateException("Press is disabled for this audience or phase");
        PressMessage message = new PressMessage(id, new TimedGameMoment(frame.position().moment(), now),
                power, audience, subject, body, Optional.empty());
        // A rejected append leaves both the live transcript and exported checkpoints intact.
        PressLog log = new PressLog(frame.record().pressHistory());
        log.append(message);
        GameRecord record = new GameRecord(current.id(), current.rules().rulesetId(), current.initial().moment(),
                current.initial().board(), frame.record().resolvedPhases(), log.snapshot(frame.position().moment()));
        publish(new Frame(frame.status(), frame.phase(), frame.position(), record, frame.deadline(),
                frame.remaining(), frame.outcome(), frame.submissions()), current.rollback());
        return message;
    }

    private void replaceSubmissions(Frame frame, Map<Nation, Submission> submissions) {
        publish(new Frame(frame.status(), frame.phase(), frame.position(), frame.record(), frame.deadline(),
                frame.remaining(), frame.outcome(), submissions), current.rollback());
    }

    private void publish(Frame frame, List<Frame> rollback) {
        // Construction can fail; the authoritative reference changes only after validation.
        current = new SessionCheckpoint(current.id(), current.initial(), current.rules(), frame, rollback);
    }

    private Instant requirePlayerCommand(Nation power, PhaseTicket expected) {
        requireActive(expected);
        Frame frame = current.current();
        if (!frame.position().aliveNations().contains(power))
            throw new IllegalStateException("An eliminated power has read-only access");
        Instant now = clock.instant();
        if (expired(frame, now))
            throw new IllegalStateException("The submission deadline has elapsed");
        return now;
    }

    private void requireActive(PhaseTicket expected) {
        Objects.requireNonNull(expected, "expectedPhase");
        requireStatus(SessionStatus.ACTIVE);
        if (!current.current().phase().equals(expected))
            throw new IllegalArgumentException("Stale or foreign phase ticket");
    }

    private void requireStatus(SessionStatus expected) {
        if (current.current().status() != expected)
            throw new IllegalStateException("Expected " + expected + " session");
    }

    private static Submission requireVersion(Frame frame, Nation power, long version) {
        Submission submission = frame.submissions().get(power);
        if (submission.version() != version)
            throw new IllegalArgumentException("Stale orders version");
        return submission;
    }

    private static boolean expired(Frame frame, Instant now) {
        return frame.deadline().filter(deadline -> !now.isBefore(deadline)).isPresent();
    }

    private static PhaseTicket ticket(UUID id, GameState position) {
        return new PhaseTicket(id, UUID.randomUUID(), position.moment());
    }

    private final class Player implements PlayerSession {
        private final Nation power;

        private Player(Nation power) {
            this.power = power;
        }

        @Override public Nation power() { return this.power; }
        @Override public SessionView.Player view() { return playerView(this.power); }

        @Override
        public long submit(PhaseTicket expected, long version, PhaseOrders orders) {
            return GameSession.this.submit(this.power, expected, version, orders);
        }

        @Override
        public long setReady(PhaseTicket expected, long version, boolean ready) {
            return GameSession.this.ready(this.power, expected, version, ready);
        }

        @Override
        public PressMessage send(PhaseTicket expected, UUID id, PressAudience audience, String subject, String body) {
            return GameSession.this.send(this.power, expected, id, audience, subject, body);
        }
    }

}
