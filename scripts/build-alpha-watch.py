#!/usr/bin/env python3
"""Compatibility entrypoint for the guarded general-public build workflow."""
from pathlib import Path
import subprocess
import sys
sys.exit(subprocess.call([sys.executable, str(Path(__file__).with_name('build-public-watch.py')), *sys.argv[1:]]))
