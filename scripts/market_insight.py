#!/usr/bin/env python3
"""Compatibility entry for the canonical market-insight demo seed script."""
from pathlib import Path
import runpy

if __name__ == '__main__':
    runpy.run_path(str(Path(__file__).resolve().parent / 'seed' / 'market_insight.py'), run_name='__main__')
