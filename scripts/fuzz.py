#!/usr/bin/env python3
"""Random sessions of everything the API can do, many of them at once.

Afterwards the balances are recomputed from the records alone and compared with
the ledger. Needs a running server (start it with --app.first-check-after=1s)
and APP_ADMIN_KEY.

    python scripts/fuzz.py --sessions 100 --seed 1
"""
import argparse
import collections
import json
import os
import random
import sys
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

BASE = os.environ.get("BASE_URL", "http://127.0.0.1:8080")
ADMIN = os.environ.get("APP_ADMIN_KEY", "")
flaws = []  # (kind, detail)
counts = collections.Counter()


def flaw(kind, detail=""):
    flaws.append((kind, detail))


class Session:
    def __init__(self, seed):
        self.seed = seed
        self.rng = random.Random(seed)
        reply = self.raw("POST", "/admin/tenants", {"name": f"Fuzz {seed}"}, {"X-Admin-Key": ADMIN})
        self.auth = {"Authorization": "Bearer " + reply[1]["apiKey"]}
        self.payments = {}  # key -> (payment, merchant, amount)
        self.paid = set()  # ids of payments whose money really moved
        self.settled_refunds = set()  # ids of refunds the gateway finished
        self.refunds = {}  # id -> refund
        self.payouts = []
        self.reports = 0

    def raw(self, method, path, body=None, headers=None):
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(
            BASE + path, data=data, method=method, headers={"Content-Type": "application/json", **(headers or {})}
        )
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                text = response.read()
                return response.status, json.loads(text) if text else None
        except urllib.error.HTTPError as error:
            text = error.read().decode(errors="replace")
            if error.code >= 500:
                flaw(f"server error on {method} {path.split('/')[1]}/{path.split('/')[2]}", f"seed {self.seed}: {text[:200]}")
            try:
                return error.code, json.loads(text)
            except ValueError:
                return error.code, None

    def call(self, method, path, body=None, key=None):
        headers = dict(self.auth)
        if key:
            headers["Idempotency-Key"] = key
        return self.raw(method, path, body, headers)

    def get(self, path):
        return self.call("GET", path)[1]

    def together(self, times, action):
        """The same request from several clients at the same instant."""
        with ThreadPoolExecutor(times) as pool:
            return list(pool.map(lambda _: action(), range(times)))

    def same_answer(self, what, replies):
        ids = set()
        for status, body in replies:
            if status not in (200, 201):
                flaw(f"repeated {what} at once was refused", f"seed {self.seed}: {status} {body}")
                return
            ids.add(body.get("id") or body["payment"]["id"])
        if len(ids) != 1 or sum(status == 201 for status, _ in replies) != 1:
            flaw(f"repeated {what} at once made more than one", f"seed {self.seed}: {ids}")

    # ---- the things a client, a customer, a gateway and a bank can do ----

    def create(self):
        if len(self.payments) >= 40:
            return
        rng = self.rng
        amount = rng.choice([100, 101, 149, 150, 199, 999, 10_000, 12_345, 50_000_000, rng.randint(100, 200_000)])
        merchant = rng.choice(["a", "b", "c"])
        key = str(uuid.uuid4())
        body = {"merchant": merchant, "amount": amount}
        send = lambda: self.call("POST", "/v1/payments", body, key)
        if rng.random() < 0.15:
            replies = self.together(rng.randint(2, 6), send)
            self.same_answer("payment", replies)
        else:
            replies = [send()]
        status, reply = next((r for r in replies if r[0] in (200, 201)), replies[0])
        if status not in (200, 201):
            return flaw("a valid payment was refused", f"seed {self.seed}: {status} {reply}")
        self.payments[key] = (reply["payment"], merchant, amount)

    def replay(self):
        if not self.payments:
            return
        key = self.rng.choice(list(self.payments))
        payment, merchant, amount = self.payments[key]
        same = self.rng.random() < 0.5
        status, reply = self.call(
            "POST", "/v1/payments", {"merchant": merchant, "amount": amount if same else amount + 1}, key
        )
        if same and (status != 200 or reply["payment"]["id"] != payment["id"]):
            flaw("replaying a payment did not return it", f"seed {self.seed}: {status} {reply}")
        if not same and status not in (400, 409):
            flaw("a key was reused for a different amount", f"seed {self.seed}: {status}")

    def pay(self):
        if not self.payments:
            return
        payment = self.rng.choice(list(self.payments.values()))[0]
        scenario = self.rng.choice(["SUCCESS", "SUCCESS", "DECLINE", "LOST_WEBHOOK", "DUPLICATE_WEBHOOK", "OUT_OF_ORDER"])
        send = lambda: self.raw("POST", f"/mock-gateway/orders/{payment['orderRef']}/pay", {"scenario": scenario})
        replies = self.together(3, send) if self.rng.random() < 0.1 else [send()]
        if scenario != "DECLINE" and any(status == 200 for status, _ in replies):
            self.paid.add(payment["id"])

    def refund(self):
        if not self.payments:
            return
        rng = self.rng
        payment, _, amount = rng.choice(list(self.payments.values()))
        used = sum(r["amount"] for r in self.refunds.values() if r["paymentId"] == payment["id"] and r["status"] != "FAILED")
        part = rng.choice([100, amount, amount // 2, amount - 100, amount - used, amount + 1, rng.randint(1, amount)])
        key = str(uuid.uuid4())
        send = lambda: self.call("POST", f"/v1/payments/{payment['id']}/refunds", {"amount": part}, key)
        if rng.random() < 0.15:
            replies = self.together(rng.randint(2, 5), send)
            if any(status in (200, 201) for status, _ in replies):
                self.same_answer("refund", replies)
        else:
            replies = [send()]
        for status, reply in replies:
            if status in (200, 201):
                self.refunds[reply["id"]] = reply

    def settle_refund(self):
        self.reload_refunds()
        waiting = [r for r in self.refunds.values() if r["status"] == "PENDING" and r["gatewayRef"]]
        if not waiting:
            return
        refund = self.rng.choice(waiting)
        if refund["id"] in self.settled_refunds:
            return
        scenario = self.rng.choice(["SUCCESS", "SUCCESS", "FAIL", "LOST_WEBHOOK"])
        status, _ = self.raw("POST", f"/mock-gateway/refunds/{refund['gatewayRef']}/settle", {"scenario": scenario})
        if status == 200:
            self.settled_refunds.add(refund["id"])

    def reload_refunds(self):
        for refund in self.get("/v1/refunds") or []:
            self.refunds[refund["id"]] = refund

    def reconcile(self, clean=False):
        if self.reports >= 25:  # the history shows only 30
            return None
        rng = self.rng
        report = self.get("/v1/mock-report")
        lines, refunds = report["lines"], report["refunds"]
        if not clean and rng.random() < 0.5:
            change = rng.choice(["amount", "drop", "twice", "refund"])
            if change == "amount" and lines:
                rng.choice(lines)["amount"] += 1
            elif change == "drop" and lines:
                lines.remove(rng.choice(lines))
            elif change == "twice" and lines:
                lines.append(dict(rng.choice(lines)))
            elif change == "refund" and refunds:
                refunds.remove(rng.choice(refunds))
        self.reports += 1
        body = {"reportId": f"r{self.reports}", "lines": lines, "refunds": refunds}
        send = lambda: self.call("POST", "/v1/reconciliation", body)
        replies = self.together(3, send) if rng.random() < 0.1 else [send()]
        status, reply = replies[0]
        if status != 200:
            flaw("a report was refused outright", f"seed {self.seed}: {status} {reply}")
        return reply

    def payout(self):
        merchant = self.rng.choice(["a", "b", "c"])
        key = str(uuid.uuid4())
        send = lambda: self.call("POST", "/v1/payouts", {"merchant": merchant}, key)
        if self.rng.random() < 0.2:
            replies = self.together(4, send)
            if any(status in (200, 201) for status, _ in replies):
                self.same_answer("payout", replies)
        else:
            replies = [send()]
        for status, reply in replies:
            if status == 201:
                self.payouts.append(reply["id"])

    def resolve_payout(self):
        if not self.payouts:
            return
        payout = self.rng.choice(self.payouts)
        result = self.rng.choice(["PROCESSED", "REJECTED"])
        self.call("POST", f"/v1/payouts/{payout}/simulate", {"result": result})

    def balances(self):
        return {a["code"]: (a["type"], a["balance"]) for a in self.get("/v1/accounts")}

    def check_now(self):
        """True at every moment, however much is still in flight."""
        balances = self.balances()
        debit = sum(b if kind in ("ASSET", "EXPENSE") else -b for kind, b in balances.values())
        if debit != 0:
            flaw("the books do not balance", f"seed {self.seed}: off by {debit}")
        for code, (_, balance) in balances.items():
            if balance < 0 and code.startswith(("merchant:", "refunds:", "payouts:", "income:")):
                flaw(f"{code.split(':')[0]} balance went negative", f"seed {self.seed}: {code} {balance}")
            if balance < 0 and code == "bank:escrow":
                flaw("the bank balance went negative", f"seed {self.seed}: {balance}")

    def run(self, steps):
        actions = [self.create, self.pay, self.refund, self.settle_refund, self.replay,
                   self.reconcile, self.payout, self.resolve_payout]
        weights = [22, 26, 16, 12, 6, 7, 7, 4]
        for step in range(steps):
            action = self.rng.choices(actions, weights)[0]
            counts[action.__name__] += 1
            action()
            if step % 10 == 9:
                self.check_now()
        return self

    # ---- once everything has had time to arrive ----

    def unsettled(self):
        payments = {p["id"]: p for p in self.get("/v1/payments")}
        self.reload_refunds()
        late = [i for i in self.paid if payments[i]["status"] != "SUCCEEDED"]
        late += [i for i in self.settled_refunds if self.refunds[i]["status"] == "PENDING"]
        return late

    def check_against_records(self, when):
        payments = self.get("/v1/payments")
        refunds = self.get("/v1/refunds")
        payouts = self.get("/v1/payouts")
        closed = sum(r["total"] for r in self.get("/v1/reconciliation") if r["status"] == "CLOSED")
        by_id = {p["id"]: p for p in payments}
        good = [p for p in payments if p["status"] == "SUCCEEDED"]
        live = [r for r in refunds if r["status"] != "FAILED"]
        expected = collections.Counter()
        for p in good:
            expected["merchant:" + p["merchant"]] += p["amount"] - p["fee"]
            expected["income:fees"] += p["fee"]
            expected["gateway:clearing"] += p["amount"]
        for r in live:
            expected["merchant:" + by_id[r["paymentId"]]["merchant"]] -= r["amount"] - r["feeShare"]
            expected["income:fees"] -= r["feeShare"]
            if r["status"] == "PENDING":
                expected["refunds:pending"] += r["amount"]
            else:
                expected["gateway:clearing"] -= r["amount"]
        for o in payouts:
            if o["status"] != "REJECTED":
                expected["merchant:" + o["merchant"]] -= o["amount"]
            if o["status"] == "PROCESSING":
                expected["payouts:in_transit"] += o["amount"]
            if o["status"] == "PROCESSED":
                expected["bank:escrow"] -= o["amount"]
        expected["gateway:clearing"] -= closed
        expected["bank:escrow"] += closed
        actual = {code: balance for code, (_, balance) in self.balances().items()}
        for code in set(expected) | set(actual):
            if expected.get(code, 0) != actual.get(code, 0):
                flaw(f"ledger disagrees with the records ({when})",
                     f"seed {self.seed}: {code} ledger {actual.get(code, 0)}, records {expected.get(code, 0)}")
        for p in payments:
            returned = [r for r in live if r["paymentId"] == p["id"]]
            if sum(r["amount"] for r in returned) > p["amount"]:
                flaw("refunds exceed a payment", f"seed {self.seed}: {p['id']}")
            if sum(r["amount"] for r in returned) == p["amount"] and sum(r["feeShare"] for r in returned) != p["fee"]:
                flaw("a full refund kept part of the fee", f"seed {self.seed}: {p['id']}")
            if p["status"] == "SUCCEEDED" and p["id"] not in self.paid:
                flaw("a payment succeeded without money moving", f"seed {self.seed}: {p['id']}")

    def finish(self):
        """An honest report must close, and then every merchant can be paid."""
        self.check_against_records("after the random part")
        result = self.reconcile(clean=True)
        if result is None:
            return
        if result["status"] != "CLOSED":
            return flaw("an honest settlement report was blocked", f"seed {self.seed}: {result['exceptions'][:3]}")
        held = self.balances().get("gateway:clearing", ("ASSET", 0))[1]
        if held != 0:
            flaw("money left at the gateway after settling everything", f"seed {self.seed}: {held}")
        for code, (_, balance) in self.balances().items():
            if code.startswith("merchant:") and balance > 0:
                status, reply = self.call("POST", "/v1/payouts", {"merchant": code[9:]}, str(uuid.uuid4()))
                if status != 201:
                    flaw("a settled merchant could not be paid", f"seed {self.seed}: {code} {balance}: {reply}")
        self.check_against_records("after settling and paying out")
        self.check_now()


def main():
    options = argparse.ArgumentParser()
    options.add_argument("--sessions", type=int, default=100)
    options.add_argument("--steps", type=int, default=60)
    options.add_argument("--seed", type=int, default=1)
    args = options.parse_args()

    started = time.time()
    with ThreadPoolExecutor(8) as pool:
        sessions = list(pool.map(lambda n: Session(args.seed * 1000 + n).run(args.steps), range(args.sessions)))
    print(f"{args.sessions} sessions ran in {time.time() - started:.0f}s: {dict(counts)}", flush=True)

    deadline = time.time() + 180
    waiting = sessions
    while waiting and time.time() < deadline:
        time.sleep(5)
        waiting = [s for s in waiting if s.unsettled()]
    for session in waiting:
        flaw("money moved but was never recorded", f"seed {session.seed}: {len(session.unsettled())} items")
    with ThreadPoolExecutor(8) as pool:
        list(pool.map(lambda s: s.finish(), sessions))

    kinds = collections.Counter(kind for kind, _ in flaws)
    print(f"{len(flaws)} problems of {len(kinds)} kinds.")
    for kind, number in kinds.most_common():
        print(f"  FLAW {kind} ({number}x), e.g. {next(d for k, d in flaws if k == kind)}")
    sys.exit(1 if flaws else 0)


if __name__ == "__main__":
    main()
