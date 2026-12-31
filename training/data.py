"""Receipt-checked, lazy movement targets and a bounded whole-game replay window."""

from dataclasses import dataclass
from functools import lru_cache
import hashlib
import math
from pathlib import Path

from neural.self_play_cache import (
    MOVEMENT_HASH, VALUE_HASH, POWERS, PolicyExample, checked_hash, fields, integer,
    long_text, parse, require,
)
from neural.self_play_data import type_features, validate_targets
from .artifacts import read_bytes, read_json, receipt
from .settings import (
    GAME_SCHEMA, REQUEST_SCHEMA, TARGET, EMERGENCY_YEAR, ending_year, stopping_draw, stopping_weight,
    ADJUSTMENT_GAME_SCHEMA, ADJUSTMENT_REQUEST_SCHEMA,
)


def distribution(values, count):
    require(type(values) is list and len(values) == count
            and all(type(value) in (float, int) and math.isfinite(value) and 0 <= value <= 1
                    for value in values)
            and abs(math.fsum(values) - 1) <= 1e-9, "Invalid target distribution")
    return tuple(values)


def board(value, spec, nonterminal=False):
    require(type(value) is list and len(value) == 75, "Invalid board shape")
    parents = {spec["canonical_locations"][i] for i in range(1, 82)
               if spec["canonical_locations"][i] != i}
    counts, units = [0] * 8, 0
    for row, fields_ in enumerate(value):
        require(type(fields_) is list and len(fields_) == 4, "Invalid board row")
        kind, owner, location, center = fields_
        for item, high in zip(fields_, (2, 7, 81, 7)):
            integer(item, 0, high, "board ID")
        require(bool(kind) == bool(owner) == bool(location), "Partial unit encoding")
        require(not center or spec["supply_centers"][row], "Owned non-center")
        counts[center] += bool(center)
        if kind:
            units += 1
            require(spec["location_board_rows"][location] == row, "Unit in wrong board row")
            require((kind == 1 and spec["terrain"][row] != 2
                     and spec["canonical_locations"][location] == location)
                    or (kind == 2 and spec["terrain"][row] != 0 and location not in parents),
                    "Invalid unit location or coast")
    require(units <= 34 and 0 < sum(counts) <= 34, "Invalid board population")
    require(not nonterminal or max(counts) < 18, "Terminal board used as a learning root")
    return tuple(tuple(row) for row in value)


@dataclass(frozen=True)
class Position:
    board: tuple
    context: tuple
    policies: tuple
    target: tuple
    game: str
    index: int


class GameTargets:
    def __init__(self, path, expected=None):
        self.path = Path(path)
        require(self.path.is_dir() and not self.path.is_symlink(), "Invalid learning game directory")
        self.manifest = manifest = read_json(self.path / "manifest.json")
        self.pin = receipt(self.path / "manifest.json")
        self.fingerprint = self.pin["sha256"]
        guided = manifest.get("schema") == ADJUSTMENT_GAME_SCHEMA
        require(manifest.get("schema") in (GAME_SCHEMA, ADJUSTMENT_GAME_SCHEMA) and manifest.get("complete") is True
                and manifest.get("target_contract") == TARGET and manifest.get("discount") == 1
                and manifest.get("value_estimator") == "FRESH_PRODUCT_POPULATION_SAMPLES"
                and manifest.get("policy_target") == "SAMPLED_LAMBDA_AVERAGE_SEARCH_POLICY"
                and manifest.get("replay_verified") is True
                and manifest.get("historical_payloads_opened") is False
                and manifest.get("evaluation_only") is False
                and manifest.get("termination") in ("SOLO", "HORIZON", "STOCHASTIC_END"),
                "Incompatible bootstrap targets")
        files = manifest["files"]
        require(type(files) is dict and set(files) == {
            "request.json", "movement-specification.json", "value-specification.json",
            "positions.jsonl", "history.json"}, "Unexpected learning payloads")
        for name, pin in files.items():
            require(pin == receipt(self.path / name), f"Learning payload changed: {name}")
        self.request = request = read_json(self.path / "request.json", files["request.json"])
        fields(request, "schema seed split round protocol_sha256 game_ender candidates iterations "
               "value_samples auxiliary_candidates exploration profile anchor policy value"
               + (" adjustment_policy" if guided else ""), "learning request")
        require(request.get("schema") == (ADJUSTMENT_REQUEST_SCHEMA if guided else REQUEST_SCHEMA)
                and (expected is None or request == expected),
                "Learning game differs from its assigned request")
        require(request["profile"] in ("LOW", "HIGH"), "Unknown training lambda population")
        self.game_ender = request["game_ender"]
        self.last_year = ending_year(self.game_ender)
        require(manifest["game_ender"] == request["game_ender"], "Learning ending rule differs")
        for name, low, high in (("candidates", 2, 256),
                                ("iterations", 2, 10000), ("value_samples", 1, 256),
                                ("auxiliary_candidates", 1, 256)):
            integer(request[name], low, high, name)
        require(type(request["exploration"]) in (int, float) and math.isfinite(request["exploration"])
                and 0 <= request["exploration"] <= 1, "Invalid exploration probability")
        for name in ("anchor", "policy", "value") + (("adjustment_policy",) if guided else ()):
            fields(request[name], "file bytes sha256", "producer receipt")
            require(type(request[name]["file"]) is str and request[name]["file"], "Missing producer path")
            integer(request[name]["bytes"], 1, 64 * 1024 * 1024, "producer bytes")
            checked_hash(request[name]["sha256"])
        self.split = request["split"]
        self.seed = long_text(request["seed"])
        self.round = integer(request["round"], 1, 1000, "round")
        self.protocol = checked_hash(request["protocol_sha256"])
        require(self.seed >= 0 and self.split in ("TRAIN", "VALIDATION")
                and all(manifest[name] == request[name] for name in ("split", "seed", "round", "protocol_sha256")),
                "Learning game assignment differs")
        self.key = hashlib.sha256(f"jreferee-learning-game-v1\n{self.protocol}\n{self.seed}".encode()).hexdigest()
        raw = read_bytes(self.path / "movement-specification.json", files["movement-specification.json"])
        require(hashlib.sha256(raw).hexdigest() == MOVEMENT_HASH, "Unknown movement specification")
        self.spec_text, self.spec = raw.decode("utf-8"), parse(raw)
        raw = read_bytes(self.path / "value-specification.json", files["value-specification.json"])
        require(hashlib.sha256(raw).hexdigest() == VALUE_HASH, "Unknown value specification")
        self.value_spec_text, self.value_spec = raw.decode("utf-8"), parse(raw)
        self.offsets, self.policy_counts, self.max_options = [], [], 0
        with (self.path / "positions.jsonl").open("rb") as stream:
            while True:
                offset = stream.tell()
                line = stream.readline(16 * 1024 * 1024 + 1)
                if not line:
                    break
                require(len(line) <= 16 * 1024 * 1024 and line.endswith(b"\n"), "Truncated or oversized position")
                position = self.decode(parse(line), len(self.offsets))
                self.offsets.append((offset, len(line)))
                self.policy_counts.append(len(position.policies))
                self.max_options = max(self.max_options, max(
                    (len(policy.options) for policy in position.policies), default=0))
        require(len(self.offsets) == integer(manifest["positions"], 1, 200, "positions")
                and sum(self.policy_counts) == manifest["policy_roots"], "Learning target counts differ")
        history = read_json(self.path / "history.json", files["history.json"])
        final = history["final_state"]
        moment = final["moment"]
        year, phase = moment["year"], moment["phase"]
        integer(year, 1901, self.last_year or EMERGENCY_YEAR, "final year")
        owners = list(final["board"]["centers"].values())
        solo = max(owners.count(power) for power in POWERS) >= 18
        stochastic = phase == "SPRING_MOVEMENT" and stopping_draw(self.seed, year) < stopping_weight(year, self.game_ender)
        horizon = self.last_year is not None and phase == "WINTER_ADJUSTMENT" and year == self.last_year
        require(solo or stochastic or horizon, "Game stops before its ending boundary")
        require(manifest["termination"] == ("SOLO" if solo else "STOCHASTIC_END" if stochastic else "HORIZON"),
                "Learning ending classification differs")
        require(len(self.offsets) == 2 * (year - 1901) + (0 if phase == "SPRING_MOVEMENT" else 2),
                "Incomplete movement history")
        for step in history["phases"]:
            before = step["before"]["moment"]
            require(before["phase"] != "SPRING_MOVEMENT"
                    or stopping_draw(self.seed, before["year"]) >= stopping_weight(before["year"], self.game_ender),
                    "Recorded play after a stochastic ending")
        self.verify()

    def verify(self):
        require(receipt(self.path / "manifest.json") == self.pin, "Learning manifest changed")
        for name, pin in self.manifest["files"].items():
            require(receipt(self.path / name) == pin, f"Learning payload changed: {name}")

    @lru_cache(maxsize=4)
    def get(self, index):
        integer(index, 0, len(self.offsets) - 1, "position index")
        offset, size = self.offsets[index]
        with (self.path / "positions.jsonl").open("rb") as stream:
            stream.seek(offset)
            raw = stream.read(size)
        return self.decode(parse(raw), index)

    def decode(self, row, index):
        fields(row, "index board context policies value_target samples", "learning position")
        require(row["index"] == index and row["context"] == [1 + index % 2, 1901 + index // 2]
                and row["context"][1] <= (self.last_year or EMERGENCY_YEAR), "Movement chronology differs")
        if index % 2 == 0:
            require(stopping_draw(self.seed, row["context"][1])
                    >= stopping_weight(row["context"][1], self.game_ender),
                    "Movement root follows a stochastic ending")
        encoded = board(row["board"], self.spec, nonterminal=True)
        target = distribution(row["value_target"], 7)
        samples = row["samples"]
        require(type(samples) is list and len(samples) == self.request["value_samples"],
                "Missing fresh bootstrap observations")
        for sample in samples:
            fields(sample, "actions board context termination values stopping_weight continuation", "bootstrap sample")
            next_board = board(sample["board"], self.spec)
            values = distribution(sample["values"], 7)
            phase, year = sample["context"]
            integer(phase, 1, 3, "successor phase")
            integer(year, 1901, self.last_year or EMERGENCY_YEAR, "successor year")
            counts = [sum(cell[3] == power for cell in next_board) for power in range(1, 8)]
            terminal = sample["termination"]
            if terminal == "CONTINUATION":
                require([phase, year] == ([2, row["context"][1]] if index % 2 == 0
                                         else [1, row["context"][1] + 1]) and max(counts) < 18,
                        "Bootstrap continuation has the wrong decision boundary")
                living = {cell[1] for cell in next_board if cell[0]} | {cell[3] for cell in next_board if cell[3]}
                require(all(values[power - 1] == 0 for power in range(1, 8) if power not in living),
                        "Eliminated power received continuation value")
                continued = distribution(sample["continuation"], 7)
                require(all(continued[power - 1] == 0 for power in range(1, 8) if power not in living),
                        "Eliminated power received a continuation prediction")
                weight = stopping_weight(year, self.game_ender) if phase == 1 else 0.0
                stopped = [count * count / sum(c * c for c in counts) for count in counts]
                expected = [weight * a + (1 - weight) * b for a, b in zip(stopped, continued)]
                require(sample["stopping_weight"] == weight
                        and all(abs(a - b) <= 1e-10 for a, b in zip(values, expected)),
                        "Bootstrap ending weights or expected values differ")
            else:
                require(terminal in ("SOLO", "HORIZON") and phase == 3 and year == row["context"][1],
                        "Invalid bootstrap terminal boundary")
                require((terminal == "SOLO") == (max(counts) >= 18)
                        and (terminal != "HORIZON" or year == self.last_year),
                        "Terminal reward differs from its horizon or solo")
                expected = ([float(count >= 18) for count in counts] if terminal == "SOLO"
                            else [count * count / sum(c * c for c in counts) for count in counts])
                require(all(abs(a - b) <= 1e-10 for a, b in zip(values, expected)), "Incorrect terminal SoS reward")
                require(sample["stopping_weight"] == 1 and sample["continuation"] == [],
                        "Terminal bootstrap has a continuation")
        require(all(abs(target[power] - math.fsum(sample["values"][power] for sample in samples)
                        / len(samples)) <= 1e-10 for power in range(7)), "Bootstrap target differs from fresh samples")
        require(type(row["policies"]) is list, "Invalid policies")
        policies, powers = [], set()
        for item in row["policies"]:
            fields(item, "power locations counts options actions probabilities type_ids types selected exploration",
                   "policy target")
            power = integer(item["power"], 1, 7, "acting power")
            require(power not in powers, "Duplicate acting power")
            powers.add(power)
            lower = 0.0001 if self.request["profile"] == "LOW" else 0.01
            require(item["type_ids"] == [3 if self.request["profile"] == "LOW" else 4, 2]
                    and item["types"][0] in (lower, 0.1)
                    and item["types"][1:] == [lower, 0.1, 1.0, 1.0, 0.5, 0.5, 0.0, 0.0],
                    "Policy target uses another lambda population")
            locations = sorted((cell[2] for cell in encoded if cell[0] and cell[1] == power),
                               key=lambda location: self.spec["locations"][location])
            require(item["locations"] == locations and locations, "Incomplete acting-unit coverage")
            require(type(item["options"]) is list and 0 < len(item["options"]) <= 1_000_000,
                    "Invalid option count")
            for option in item["options"]:
                require(type(option) is list and len(option) == 5, "Invalid option shape")
                for field, low, high in zip(option, (1, 1, 1, 0, 0), (2, 81, 4, 81, 81)):
                    integer(field, low, high, "option ID")
            example = PolicyExample(
                encoded, (power, *row["context"]), tuple(locations), tuple(item["counts"]),
                tuple(tuple(option) for option in item["options"]),
                tuple(tuple(action) for action in item["actions"]),
                distribution(item["probabilities"], len(item["actions"])),
                tuple(item["types"]), tuple(item["type_ids"]), item["selected"], (), (),
                {"game_key": self.key, "position": index})
            validate_targets(example)
            type_features(example)
            integer(example.selected, 0, len(example.actions) - 1, "selected action")
            require(type(item["exploration"]) is bool and
                    (item["exploration"] or example.probabilities[example.selected] > 0),
                    "Selected action lacks policy mass")
            require(len(set(example.actions)) == len(example.actions)
                    and len(example.actions) <= self.request["candidates"], "Duplicate or excess candidates")
            offset = 0
            for location, count in zip(example.locations, example.counts):
                issuer = encoded[self.spec["location_board_rows"][location]]
                require(all(option[0] == issuer[0] and option[1] == location
                            for option in example.options[offset:offset + count]), "Option issuer differs")
                offset += count
            policies.append(example)
        require(powers == {cell[1] for cell in encoded if cell[0]}, "Missing power policy targets")
        for sample in samples:
            require(type(sample["actions"]) is dict, "Missing sampled joint action")
            living = {cell[1] for cell in encoded if cell[0]} | {cell[3] for cell in encoded if cell[3]}
            require(set(sample["actions"]) == {POWERS[power] for power in living}, "Incomplete joint sample")
            for power in living:
                count = next((len(policy.actions) for policy in policies if policy.context[0] == power), 1)
                integer(sample["actions"][POWERS[power]], 0, count - 1, "joint action index")
        return Position(encoded, tuple(row["context"]), tuple(policies), target, self.key, index)


class ReplayData:
    def __init__(self, games, round_number, settings, anchor_hash):
        require(games and len({game.seed for game in games}) == len(games), "Duplicate or empty game cohort")
        require(len({game.protocol for game in games}) == 1, "Mixed learning protocols")
        require(all(game.request.get("adjustment_policy", {}).get("sha256") == settings.adjustment_policy_sha256
                    for game in games), "Replay adjustment policy differs; regenerate old targets")
        self.anchor_sha256 = checked_hash(anchor_hash)
        self.split_seed = settings.seed
        self.spec, self.spec_text = games[0].spec, games[0].spec_text
        self.value_spec, self.value_spec_text = games[0].value_spec, games[0].value_spec_text
        require(all(game.request["anchor"]["sha256"] == anchor_hash and game.spec == self.spec
                    and game.value_spec == self.value_spec for game in games), "Replay model or encoding mismatch")
        training = sorted((game for game in games if game.split == "TRAIN"
                           and round_number - settings.replay_rounds < game.round <= round_number),
                          key=lambda game: (game.round, game.seed))
        while sum(len(game.offsets) for game in training) > settings.buffer_positions and training:
            training.pop(0)
        validation = [game for game in games if game.split == "VALIDATION" and game.round == round_number]
        require(training and len(validation) == settings.validation_games,
                "Insufficient whole-game replay capacity or independent validation games")
        require({game.key for game in training}.isdisjoint(game.key for game in validation), "Split overlap")
        self.games = {"TRAIN": tuple(training), "VALIDATION": tuple(validation)}
        self.positions = {split: tuple((game, index) for game in selected for index in range(len(game.offsets)))
                          for split, selected in self.games.items()}
        self.policies = {split: tuple((game, index, power) for game, index in positions
                                     for power in range(game.policy_counts[index]))
                         for split, positions in self.positions.items()}
        require(all(self.policies.values()) and all(self.positions.values()), "Empty learning split")
        require(max(game.max_options for group in self.games.values() for game in group) <= settings.max_options,
                "A policy candidate exceeds max_options; start a new protocol with a sufficient bound")
        fresh = [game for game in training if game.round == round_number]
        require(len(fresh) == settings.train_games, "Replay capacity discarded a newly collected training game")
        self.generated = {"policy": sum(sum(game.policy_counts) for game in fresh),
                          "value": sum(len(game.offsets) for game in fresh)}

    def receipts(self):
        return [{"dataset_fingerprint": game.fingerprint, "cache_manifest_sha256": game.pin["sha256"]}
                for game in sorted((game for games in self.games.values() for game in games),
                                   key=lambda game: game.fingerprint)]

    def verify(self):
        for games in self.games.values():
            for game in games:
                game.verify()

    @staticmethod
    def policy(reference):
        game, index, power = reference
        return game.get(index).policies[power]

    @staticmethod
    def value(reference):
        game, index = reference
        return game.get(index)