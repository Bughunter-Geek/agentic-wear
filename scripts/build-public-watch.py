#!/usr/bin/env python3
"""Build a separate public-only release binary locally; never publish or promote."""
from pathlib import Path
import subprocess
import sys

if '--public-only' in sys.argv[1:]:
    sys.exit('The public build entrypoint already selects public-only distribution.')
sys.exit(subprocess.call([sys.executable, str(Path(__file__).with_name('build-private-watch.py')),
                          '--public-only', *sys.argv[1:]]))
