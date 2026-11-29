"""Supports both python -m training and direct execution of a frozen package."""

if __package__ in (None, ""):
    from pathlib import Path
    import sys
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from training.cli import main

main()
