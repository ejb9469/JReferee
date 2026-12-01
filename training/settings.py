"""The finite, versioned learning schedule frozen at initialization."""

from dataclasses import dataclass
import hashlib
import math

from neural.self_play_cache import integer, require


SCHEMA = "jreferee-policy-value-learning-v2"
TARGET = "jreferee-movement-bootstrap-sos-v2"
GAME_SCHEMA = "jreferee-bootstrap-game-v2"
REQUEST_SCHEMA = "jreferee-bootstrap-game-request-v2"
DIPLODOCUS = "DIPLODOCUS_V1"
EMERGENCY_YEAR = 2000


def ending_specification(last_year):
    if last_year is None:
        return {"rule": DIPLODOCUS}
    integer(last_year, 1902, EMERGENCY_YEAR, "last_year")
    return {"rule": "FIXED_YEAR", "last_year": last_year}


def ending_year(specification):
    require(type(specification) is dict, "Expected game ending specification")
    if specification == {"rule": DIPLODOCUS}:
        return None
    require(set(specification) == {"rule", "last_year"} and specification["rule"] == "FIXED_YEAR",
            "Unknown game ending rule")
    return integer(specification["last_year"], 1902, EMERGENCY_YEAR, "last_year")


def stopping_weight(year, last_year):
    integer(year, 1901, EMERGENCY_YEAR, "ending year")
    return 0.0 if last_year is not None or year < 1909 else 0.2 if year < 1913 else 0.4


def stopping_draw(seed, year):
    raw = hashlib.sha256(f"jreferee-game-ending-v1:{seed}:{year}".encode("ascii")).digest()
    return (int.from_bytes(raw[:8], "big") >> 11) / (1 << 53)


@dataclass(frozen=True)
class Settings:
    rounds: int = 3
    train_games: int = 32
    validation_games: int = 24
    last_year: int | None = None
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

    def __post_init__(self):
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
        ending_specification(self.last_year)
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
        return ending_specification(self.last_year)

    @property
    def ending_argument(self):
        return DIPLODOCUS if self.last_year is None else str(self.last_year)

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