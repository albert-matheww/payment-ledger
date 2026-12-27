#!/usr/bin/env python3
"""Kills the server while customers are paying, then checks the books.

Start the app first:  docker compose up -d --build
Needs only Python 3 and Docker. --kill db pulls the database out instead.
"""
import argparse
import http.client
import json
import os
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

BASE = "http://127.0.0.1:8080"
ROOT = Path(__file__).resolve().parent.parent
PAYMENTS = 100  # the most the payment list returns
AMOUNT = 10_000  # paise, so Rs 100
FEE = AMOUNT * 2 // 100


def admin_key():
    if os.environ.get("APP_ADMIN_KEY"):  # Docker Compose prefers this over .env too
        return os.environ["APP_ADMIN_KEY"]
    for line in (ROOT / ".env").read_text().splitlines():
        if line.startswith("APP_ADMIN_KEY="):
            return line.split("=", 1)[1].strip()
    sys.exit("APP_ADMIN_KEY is not in .env. Run: python scripts/make_env.py")


def call(method, path, body=None, headers=None):
    request = urllib.request.Request(
        BASE + path,
        method=method,
        data=None if body is None else json.dumps(body).encode(),
        headers={"Content-Type": "application/json", **(headers or {})},
    )
    with urllib.request.urlopen(request, timeout=10) as response:
        text = response.read()
        return json.loads(text) if text else None


def wait_until_up():
    deadline = time.time() + 120
    while time.time() < deadline:
        try:
            urllib.request.urlopen(BASE + "/", timeout=2).close()
            return
        except urllib.error.HTTPError:
            return  # it answered
        except (OSError, http.client.HTTPException):
            time.sleep(0.5)
    sys.exit("The server did not come up. See: docker compose logs app")


def compose(*args):
    subprocess.run(["docker", "compose", *args], cwd=ROOT, check=True)


def books(auth):
    """Returns how many payments are posted, and fails if any is half posted.

    All balances come from one query, so they are a single moment in time.
    """
    balances = {a["code"]: a["balance"] for a in call("GET", "/v1/accounts", headers=auth)}
    held = balances.get("gateway:clearing", 0)
    fees = balances.get("income:fees", 0)
    owed = balances.get("merchant:demo", 0)
    posted = held // AMOUNT
    if (held, fees, owed) != (posted * AMOUNT, posted * FEE, posted * (AMOUNT - FEE)):
        sys.exit(f"FAILED: a payment is half posted. held={held} fees={fees} owed={owed}")
    return posted


def wait_for_books(auth):
    """The server answers before the database does, so ask for something stored."""
    deadline = time.time() + 120
    while True:
        try:
            return books(auth)
        except (OSError, http.client.HTTPException):
            if time.time() > deadline:
                sys.exit("FAILED: the books cannot be read")
            time.sleep(0.5)


def main():
    options = argparse.ArgumentParser()
    options.add_argument("--kill", choices=["app", "db"], default="app")
    options.add_argument("--after", type=int, default=PAYMENTS // 3, help="customers served first")
    args = options.parse_args()
    victim = "server" if args.kill == "app" else "database"
    wait_until_up()
    company = call("POST", "/admin/tenants", {"name": "Chaos demo"}, {"X-Admin-Key": admin_key()})
    auth = {"Authorization": f"Bearer {company['apiKey']}"}

    def create(number):
        return call(
            "POST",
            "/v1/payments",
            {"merchant": "demo", "amount": AMOUNT},
            {**auth, "Idempotency-Key": f"order-{number}"},
        )["payment"]

    with ThreadPoolExecutor(8) as pool:
        payments = list(pool.map(create, range(PAYMENTS)))
    print(f"1. Created {PAYMENTS} payments of Rs {AMOUNT // 100}.", flush=True)

    answered = []
    lock = threading.Lock()

    def pay(payment):
        """Returns the payment if the customer never heard back."""
        try:
            call("POST", f"/mock-gateway/orders/{payment['orderRef']}/pay", {"scenario": "SUCCESS"})
        except (OSError, http.client.HTTPException):
            return payment
        with lock:
            answered.append(payment["id"])
        return None

    def pay_after_a_moment(payment):
        time.sleep(0.1)  # customers do not all click at once
        return pay(payment)

    with ThreadPoolExecutor(4) as pool:
        futures = [pool.submit(pay_after_a_moment, p) for p in payments]
        while len(answered) < args.after and not all(f.done() for f in futures):
            time.sleep(0.01)
        print(f"2. Customers are paying. Killing the {victim} with SIGKILL now.", flush=True)
        compose("kill", "-s", "SIGKILL", args.kill)
        unanswered = [p for p in (f.result() for f in futures) if p]
    print(f"   {len(answered)} customers heard back, {len(unanswered)} did not.", flush=True)

    compose("up", "-d", "--wait", "db")
    compose("up", "-d", "app")
    wait_until_up()
    print(f"3. Restarted. {wait_for_books(auth)} payments are in the books, every one complete.", flush=True)

    print("4. The others press Pay again, and every order is sent again with its old key.", flush=True)
    for payment in unanswered:
        if pay(payment):
            sys.exit("FAILED: a retry got no answer")
    if [create(n)["id"] for n in range(PAYMENTS)] != [p["id"] for p in payments]:
        sys.exit("FAILED: repeating a request made a new payment")

    deadline = time.time() + 150
    while books(auth) < PAYMENTS:
        if time.time() > deadline:
            sys.exit(f"FAILED: only {books(auth)} of {PAYMENTS} payments were posted")
        time.sleep(1)
    time.sleep(3)  # time for any repeated news to be posted twice, if it could be

    succeeded = sum(p["status"] == "SUCCEEDED" for p in call("GET", "/v1/payments", headers=auth))
    if books(auth) != PAYMENTS or succeeded != PAYMENTS:
        sys.exit(f"FAILED: {books(auth)} posted, {succeeded} succeeded")
    print(f"PASSED: {PAYMENTS} payments, each posted exactly once. The books balance.")


if __name__ == "__main__":
    main()
