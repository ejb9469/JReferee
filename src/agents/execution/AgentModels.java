package agents.execution;

import agents.policy.GruMovementPolicy;
import agents.policy.LinearMovementPolicy;
import agents.policy.MovementPolicy;
import agents.encoding.NeuralSearchType;
import agents.search.PaperSearchProfile;
import agents.search.PolicyOutput;
import game.GameState;
import io.Fingerprints;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/**
 * Immutable movement models shared between decisions.<br><br>
 *
 * The frozen human anchor is independent of the proposal policy.
 * Prepared positions belong to individual generation calls, not this class.
 */
public final class AgentModels {


    // Models and identities \\

    private final MovementPolicy            anchor;
    private final Optional<MovementPolicy>  proposal;               // possible candidate for change: using `Optional<>` for fields is not recommended (unless for records)
    private final Map<String, String>       identities;


    // Constructors \\

    /**
     * Accepts immutable caller-supplied policies.
     * These policies have no verified artifact identities.
     */
    public AgentModels(
            MovementPolicy anchor,
            Optional<MovementPolicy> proposal
    ) {
        this(anchor, proposal, Map.of());
    }

    private AgentModels(
            MovementPolicy anchor,
            Optional<MovementPolicy> proposal,
            Map<String, String> identities
    ) {
        this.anchor = Objects.requireNonNull(anchor, "anchor");
        this.proposal = Objects.requireNonNull(proposal, "proposal");
        this.identities = Collections.unmodifiableMap(
                new TreeMap<>(identities));
    }


    // Loading \\

    /**
     * Loads a frozen linear anchor and an optional supervised or typed GRU once.
     * Model readers validate their existing schemas and checksums.
     */
    public static AgentModels load(
            Path anchorPath,
            Optional<Path> gruPath
    ) throws IOException {

        Objects.requireNonNull(anchorPath, "anchorPath");
        Objects.requireNonNull(gruPath, "gruPath");

        String anchorHash = Fingerprints.sha256Hex(anchorPath);
        LinearMovementPolicy anchor = LinearMovementPolicy.load(anchorPath);

        if (!anchorHash.equals(Fingerprints.sha256Hex(anchorPath)))
            throw new IOException(
                    "Anchor model changed while loading: " + anchorPath);

        Map<String, String> identities = new TreeMap<>();
        identities.put("anchor", anchorHash);

        Optional<MovementPolicy> proposal = Optional.empty();

        if (gruPath.isPresent()) {

            GruMovementPolicy gru = GruMovementPolicy.load(
                    gruPath.orElseThrow());

            if (gru.anchorSha256().isPresent()
                    && !gru.anchorSha256().orElseThrow().equals(anchorHash))
                throw new IOException("Typed GRU was trained with a different frozen human anchor");

            identities.put("gru", gru.sha256());
            identities.put("checkpoint", gru.checkpointSha256());
            identities.put("dataset", gru.datasetSha256());

            proposal = Optional.of(gru);

        }

        return new AgentModels(anchor, proposal, identities);

    }

    // Accessors \\

    public MovementPolicy anchor() {
        return this.anchor;
    }

    public Optional<MovementPolicy> proposal() {
        return this.proposal;
    }

    /** Shared proposal conditioning for collection and deployment. */
    public MovementPolicy proposalFor(GameState state, PolicyOutput output) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(output, "output");
        MovementPolicy policy = this.proposal.orElseThrow();
        if (policy instanceof GruMovementPolicy gru && gru.typeConditioned()) {
            PaperSearchProfile profile = PaperSearchProfile.forState(state);
            return gru.proposal(new NeuralSearchType(
                    profile == PaperSearchProfile.OPENING ? 1 : 2,
                    output == PolicyOutput.FINAL ? 1 : 2,
                    profile.agentLambda(), profile.population().values(), profile.population().probabilities()));
        }
        return policy;
    }

    public Map<String, String> identities() {
        return this.identities;
    }

    public void requireSelfPlaySplitSeed(long seed) {

        if (this.proposal.orElse(null) instanceof GruMovementPolicy gru
                && gru.splitSeed().isPresent() && gru.splitSeed().orElseThrow() != seed)
            throw new IllegalArgumentException("Typed GRU self-play split seed differs");

    }

    @Override
    public String toString() {

        if (this.identities.isEmpty())
            return "caller-supplied movement policies (unverified identity)";

        return this.identities.toString();

    }

}