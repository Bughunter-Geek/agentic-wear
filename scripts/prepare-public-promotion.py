#!/usr/bin/env python3
"""Legacy private-APK promotion is disabled; build a separate public-only APK."""
import argparse
from pathlib import Path


def prepare(apk, private_receipt, acceptance, tag, out, sdk):
    raise ValueError("Direct private-APK promotion is disabled. Build and validate a separate public-only APK with scripts/build-public-watch.py.")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('apk', 'private-receipt', 'acceptance', 'tag', 'out'):
        parser.add_argument('--' + name, required=True)
    parser.add_argument('--sdk', default=str(Path.home() / 'Library/Android/sdk'))
    args = parser.parse_args()
    try:
        prepare(args.apk, args.private_receipt, args.acceptance, args.tag, args.out, args.sdk)
    except ValueError as error:
        parser.exit(1, str(error) + '\n')
