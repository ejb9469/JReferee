"""The finite, versioned learning schedule frozen at initialization."""

from dataclasses import dataclass
import hashlib
import math
import re

from neural.self_play_cache import integer, require


SCHEMA = "jreferee-policy-value-learning-v2"
TARGET = "jreferee-movement-bootstrap-sos-v2"
GAME_SCHEMA = "jreferee-bootstrap-game-v2"
REQUEST_SCHEMA = "jreferee-bootstrap-game-request-v2"
ADJUSTMENT_GAME_SCHEMA = "jreferee-bootstrap-game-adjustments-v1"
ADJUSTMENT_REQUEST_SCHEMA = "jreferee-bootstrap-game-request-adjustments-v1"
DIPLODOCUS = "DIPLODOCUS_V1"
SCHEDULE = "YEAR_START_SCHEDULE_V1"
EMERGENCY_YEAR = 2000
DIPLODOCUS_WEIGHTS = {"1909": 0.2, "1913": 0.4}


def ending_specification(last_year, stopping_schedule=None):
    require(last_year is None or stopping_schedule is None, "Choose a fixed year or a stopping schedule")
    if last_year is not None:
        integer(last_year, 1902, EMERGENCY_YEAR, "last_year")
        return {"rule": "FIXED_YEAR", "last_year": last_year}
    if stopping_schedule is None:
        return {"rule": DIPLODOCUS}
    require(type(stopping_schedule) in (tuple, list) and stopping_schedule,
            "Expected a nonempty stopping schedule")
    weights, previous = {}, 1900
    for entry in stopping_schedule:
        require(type(entry) in (tuple, list) and len(entry) == 2, "Expected [year, probability]")
        year, weight = entry
        integer(year, 1901, EMERGENCY_YEAR, "stopping year")
        require(year > previous, "Stopping years must be unique and increasing")
        require(type(weight) in (int, float) and math.isfinite(weight) and 0 <= weight <= 1,
                "Stopping probabilities must be finite and in [0,1]")
        weights[str(year)] = float(weight)
        previous = year
    return ({"rule": DIPLODOCUS} if weights == DIPLODOCUS_WEIGHTS
            else {"rule": SCHEDULE, "stopping_weights": weights})


def validate_ending(specification):
    require(type(specification) is dict, "Expected game ending specification")
    if specification == {"rule": DIPLODOCUS}:
        return {"rule": DIPLODOCUS}
    if set(specification) == {"rule", "last_year"} and specification["rule"] == "FIXED_YEAR":
        checked = ending_specification(specification["last_year"])
        require(checked == specification, "Use the canonical game ending specification")
        return checked
    require(set(specification) == {"rule", "stopping_weights"} and specification["rule"] == SCHEDULE
            and type(specification["stopping_weights"]) is dict, "Unknown game ending rule")
    weights = specification["stopping_weights"]
    require(all(type(year) is str and len(year) == 4 and year.isascii() and year.isdigit()
                for year in weights), "Invalid stopping year key")
    checked = ending_specification(None, [(int(year), weight) for year, weight in sorted(weights.items())])
    require(checked == specification, "Use the canonical game ending specification")
    return checked


def ending_year(specification):
    return validate_ending(specification).get("last_year")


def stopping_weight(year, specification):
    integer(year, 1901, EMERGENCY_YEAR, "ending year")
    ending = validate_ending(specification)
    if ending["rule"] == "FIXED_YEAR":
        return 0.0
    weights = DIPLODOCUS_WEIGHTS if ending["rule"] == DIPLODOCUS else ending["stopping_weights"]
    applicable = [int(start) for start in weights if int(start) <= year]
    return weights[str(max(applicable))] if applicable else 0.0


def stopping_draw(seed, year):
    raw = hashlib.sha256(f"jreferee-game-ending-v1:{seed}:{year}".encode("ascii")).digest()
    return (int.from_bytes(raw[:8], "big") >> 11) / (1 << 53)


@dataclass(frozen=True)
class Settings:
    rounds: int = 3
    train_games: int = 32
    validation_games: int = 24
    last_year: int | None = None
    stopping_schedule: tuple[tuple[int, float], ...] | None = None
    candidates: int = 8
    iterations: int = 32
    value_samples: int = 8
    auxiliary_candidates: int = 8
    profile: str = "LOW"
    exploration: float = 0.1
    replay_rounds: int = 3
    buffer_positions: int = 100000
    epochs: int = 1
    max_train_generation_ratio: int = 6
    batch_size: int = 8
    value_batch_size: int = 128
    candidate_batch_size: int = 32
    max_options: int = 16384
    learning_rate: float = 0.0001
    value_learning_rate: float = 0.0001
    warmup_steps: int = 1000
    gradient_clip: float = 0.5
    seed: int = 7
    threads: int = 4
    workers: int = 4
    device: str = "cuda"
    evaluation_iterations: int = 16
    rotations: int = 8
    development: bool = False
    adjustment_policy_sha256: str | None = None

    def __post_init__(self):
        require(self.adjustment_policy_sha256 is None or type(self.adjustment_policy_sha256) is str
                and re.fullmatch("[0-9a-f]{64}", self.adjustment_policy_sha256),
                "Invalid adjustment policy identity")
        bounds = {
            "rounds": (1, 1000), "train_games": (1, 512), "validation_games": (2, 512),
            "candidates": (2, 256), "iterations": (2, 10000),
            "value_samples": (1, 256), "auxiliary_candidates": (1, 256), "replay_rounds": (1, 1000),
            "buffer_positions": (4, 1_280_000), "epochs": (1, 10000), "max_train_generation_ratio": (1, 6),
            "batch_size": (1, 4096), "value_batch_size": (1, 4096),
            "candidate_batch_size": (1, 4096), "max_options": (1, 1_000_000), "warmup_steps": (0, 100000),
            "seed": (0, (1 << 63) - 10001), "threads": (1, 256), "workers": (1, 8),
            "evaluation_iterations": (2, 10000), "rotations": (2, 32),
        }
        for name, (low, high) in bounds.items():
            integer(getattr(self, name), low, high, name)
        ending_specification(self.last_year, self.stopping_schedule)
        if self.stopping_schedule is not None:
            object.__setattr__(self, "stopping_schedule",
                               tuple((year, float(weight)) for year, weight in self.stopping_schedule))
        require(type(self.development) is bool, "Development setting must be boolean")
        require(self.development or self.validation_games >= 24,
                "Production fitting requires at least 24 independent validation games per round")
        require(self.profile in ("LOW", "HIGH"), "Training profile must be LOW or HIGH")
        require(self.device in ("cpu", "cuda"), "Device must be cpu or cuda")
        for name in ("exploration", "learning_rate", "value_learning_rate", "gradient_clip"):
            value = getattr(self, name)
            require(type(value) in (float, int) and math.isfinite(value)
                    and (0 <= value <= 1 if name == "exploration" else value > 0), f"Invalid {name}")
        require(self.auxiliary_candidates == self.candidates,
                "The current evaluation contract uses the same root and auxiliary candidate budget")
        require(self.train_games * min(self.rounds, self.replay_rounds) + self.validation_games <= 1024,
                "Replay exceeds the existing 1024-dataset policy export bound")

    @property
    def game_ender(self):
        return ending_specification(self.last_year, self.stopping_schedule)

    @property
    def ending_argument(self):
        ending = self.game_ender
        if ending["rule"] == "FIXED_YEAR":
            return str(self.last_year)
        if ending["rule"] == DIPLODOCUS:
            return DIPLODOCUS
        return SCHEDULE + ":" + ",".join(f"{year}={weight}" for year, weight in ending["stopping_weights"].items())

    @property
    def seed_count(self):
        return self.rounds * (self.train_games + self.validation_games) + self.rotations * 7

    def schedule(self, first):
        cursor, rounds = first, []
        for index in range(1, self.rounds + 1):
            games = []
            for split, count in (("TRAIN", self.train_games), ("VALIDATION", self.validation_games)):
                for _ in range(count):
                    games.append({"seed": str(cursor), "split": split})
                    cursor += 1
            rounds.append({"round": index, "games": games})
        return rounds, {"first_seed": str(cursor), "rotations": self.rotations,
                        "candidates": self.candidates, "iterations": self.evaluation_iterations,
                        "checkpoint_round": self.rounds}