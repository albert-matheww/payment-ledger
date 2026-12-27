#!/usr/bin/env python3
"""Writes .env with new random secrets for the Docker demo."""
import secrets
from pathlib import Path

env = Path(__file__).resolve().parent.parent / ".env"
names = ["POSTGRES_PASSWORD", "API_DB_PASSWORD", "MIGRATOR_DB_PASSWORD", "APP_ADMIN_KEY"]

if env.exists():
    print(".env already exists, so it is left alone.")
else:
    env.write_text("".join(f"{name}={secrets.token_hex(24)}\n" for name in names))
    print("Wrote .env. The dashboard's admin key is APP_ADMIN_KEY in that file.")
