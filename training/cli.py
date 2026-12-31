"""Command-line lifecycle for persistent policy/value learning."""

import argparse
from dataclasses import asdict, replace
import json
from pathlib import Path

from .artifacts import read_json, write_json, receipt
from .settings import Settings


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    configure = commands.add_parser("configure", help="Write a complete, editable learning configuration")
    configure.add_argument("--output", type=Path, required=True)
    initialize = commands.add_parser("init", help="Compile, freeze inputs, reserve seeds, and verify model parity")
    initialize.add_argument("--output", type=Path, required=True)
    initialize.add_argument("--config", type=Path)
    initialize.add_argument("--java-home", type=Path, required=True)
    initialize.add_argument("--classpath", default="out/production/JReferee")
    initialize.add_argument("--initial-policy", type=Path, default=Path("data/movement-self-play-v5/policy.pt"))
    initialize.add_argument("--reference-export", type=Path)
    initialize.add_argument("--anchor", type=Path, default=Path("data/movement-linear-v1/policy.bin"))
    initialize.add_argument("--value", type=Path, default=Path("data/value-java-v1/model.bin"))
    initialize.add_argument("--seed-ledger", type=Path)
    initialize.add_argument("--first-seed", type=int)
    initialize.add_argument("--adjustment-policy", type=Path,
                            help="Opt-in frozen supervised adjustment model; existing campaigns are unchanged")
    continuing = commands.add_parser("continue", help="Start a fresh campaign from the final learner; retain incumbent")
    continuing.add_argument("--from-run", type=Path, required=True)
    continuing.add_argument("--output", type=Path, required=True)
    continuing.add_argument("--config", type=Path)
    ablation = commands.add_parser("ablate", help="Compare all four initial/final policy-value combinations")
    ablation.add_argument("--from-run", type=Path, required=True)
    ablation.add_argument("--output", type=Path, required=True)
    ablation.add_argument("--workers", type=int, default=8)
    ablation.add_argument("--rotations", type=int, default=32)
    for name, help_ in (
        ("collect", "Collect the next round, resuming completed games"),
        ("fit", "Fit and publish the next collected round"),
        ("run", "Resume the remaining collection/fitting rounds"),
        ("evaluate", "Evaluate the final scheduled challenger against the frozen incumbent"),
        ("compare", "Compare initial and final snapshots against six frozen incumbent opponents"),
        ("status", "Print verified snapshot and progress information"),
    ):
        command = commands.add_parser(name, help=help_)
        command.add_argument("--run", type=Path, required=True)
    args = parser.parse_args(argv)
    if args.command == "configure":
        write_json(args.output, asdict(Settings()))
        print(f"Configuration: {args.output}")
    elif args.command == "init":
        from .experiment import initialize as create
        settings = Settings(**read_json(args.config)) if args.config else Settings()
        if args.adjustment_policy:
            settings = replace(settings, adjustment_policy_sha256=receipt(args.adjustment_policy)["sha256"])
        create(args.output, settings, args.java_home, args.classpath, args.initial_policy,
               args.anchor, args.value, args.reference_export, args.seed_ledger, args.first_seed,
               adjustment_policy=args.adjustment_policy)
    elif args.command == "continue":
        from .experiment import continue_learning
        settings = Settings(**read_json(args.config)) if args.config else None
        continue_learning(args.from_run, args.output, settings)
    elif args.command == "ablate":
        from .ablation import ablate
        print(json.dumps(ablate(args.from_run, args.output, workers=args.workers,
                                rotations=args.rotations), indent=2))
    elif args.command in ("evaluate", "compare"):
        from .evaluation import evaluate
        print(json.dumps(evaluate(args.run, controlled=args.command == "compare"), indent=2))
    elif args.command == "status":
        from .experiment import load, status
        plan, _ = load(args.run)
        print(json.dumps(status(args.run, plan), indent=2))
    else:
        from .experiment import execute
        execute(args.run, args.command)


if __name__ == "__main__":
    main()