#!/usr/bin/env python3
"""Sends the API the requests nobody meant to send.

Each must get the expected status, and every refusal must look the same:
{"error": "...", "message": "..."}. Needs a running server and APP_ADMIN_KEY.
"""
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

BASE = os.environ.get("BASE_URL", "http://127.0.0.1:8080")
ADMIN = os.environ.get("APP_ADMIN_KEY", "")
found = []
checked = 0


def send(method, path, body=None, headers=None, raw=None):
    data = raw if raw is not None else (None if body is None else json.dumps(body).encode())
    headers = dict(headers or {})
    if data is not None:
        headers.setdefault("Content-Type", "application/json")
    request = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return response.status, response.read().decode()
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode(errors="replace")


def expect(name, want, method, path, body=None, headers=None, raw=None):
    global checked
    checked += 1
    status, text = send(method, path, body, headers, raw)
    wanted = want if isinstance(want, tuple) else (want,)
    if status not in wanted:
        found.append(f"{name}: got {status}, wanted {want}. {text[:150]}")
    elif status >= 400:
        try:
            refusal = json.loads(text)
            if not refusal.get("error") or not refusal.get("message"):
                found.append(f"{name}: {status} not in our error format. {text[:150]}")
        except (ValueError, AttributeError):
            found.append(f"{name}: {status} with a body that is not JSON. {text[:80]!r}")
    return status, text


def company():
    status, text = send("POST", "/admin/tenants", {"name": "Probe"}, {"X-Admin-Key": ADMIN})
    assert status == 201, text
    return json.loads(text)


def main():
    one, two = company(), company()
    auth = {"Authorization": "Bearer " + one["apiKey"]}
    other = {"Authorization": "Bearer " + two["apiKey"]}

    def keyed(key=None, who=auth):
        return {**who, "Idempotency-Key": key or str(uuid.uuid4())}

    good = {"merchant": "shop", "amount": 10000}

    # Who is asking
    expect("no API key", 401, "GET", "/v1/payments")
    expect("wrong API key", 401, "GET", "/v1/payments", headers={"Authorization": "Bearer nope"})
    expect("wrong admin key", 401, "POST", "/admin/tenants", {"name": "x"}, {"X-Admin-Key": "nope"})
    expect("no admin key", 401, "POST", "/admin/tenants", {"name": "x"})
    expect("unknown gateway", (400, 404), "POST", "/admin/tenants", {"name": "x", "gateway": "bank"}, {"X-Admin-Key": ADMIN})
    expect("blank company name", 400, "POST", "/admin/tenants", {"name": " "}, {"X-Admin-Key": ADMIN})

    expect("encoded address without a key", 401, "GET", "/%761/accounts")
    expect("address with a path parameter, no key", (400, 401, 404), "GET", "/v1;x=1/accounts")
    expect("doubled slash without a key", (400, 401, 404), "GET", "//v1/accounts")

    # Creating a payment
    expect("no Idempotency-Key", 400, "POST", "/v1/payments", good, auth)
    expect("blank Idempotency-Key", 400, "POST", "/v1/payments", good, keyed("   "))
    expect("long Idempotency-Key", 400, "POST", "/v1/payments", good, keyed("k" * 201))
    for name, amount in [
        ("amount with a fraction of a paisa", 150.75),
        ("amount as text", "500"),
        ("amount below one rupee", 99),
        ("amount above the limit", 50_000_001),
        ("negative amount", -100),
        ("enormous amount", 10**30),
        ("amount true", True),
        ("no amount", None),
    ]:
        expect(name, 400, "POST", "/v1/payments", {"merchant": "shop", "amount": amount}, keyed())
    for name, merchant in [("merchant with spaces", "Chai Corner"), ("no merchant", None), ("long merchant", "a" * 41)]:
        expect(name, 400, "POST", "/v1/payments", {"merchant": merchant, "amount": 500}, keyed())
    expect("broken JSON", 400, "POST", "/v1/payments", headers=keyed(), raw=b"{")
    expect("empty body", 400, "POST", "/v1/payments", headers=keyed(), raw=b"")
    expect("JSON list", 400, "POST", "/v1/payments", headers=keyed(), raw=b"[1]")
    expect("form body", 415, "POST", "/v1/payments", headers={**keyed(), "Content-Type": "text/plain"}, raw=b"x")

    # Addresses that do not exist
    expect("payment id that is not an id", 400, "GET", "/v1/payments/abc", headers=auth)
    expect("payment that does not exist", 404, "GET", f"/v1/payments/{uuid.uuid4()}", headers=auth)
    expect("unknown address", 404, "GET", "/v1/nothing", headers=auth)
    expect("wrong method", 405, "DELETE", "/v1/payments", headers=auth)

    # One company must never see another's records
    status, text = send("POST", "/v1/payments", good, keyed("order-1"))
    payment = json.loads(text)["payment"]
    pid = payment["id"]
    expect("another company reads a payment", 404, "GET", f"/v1/payments/{pid}", headers=other)
    expect("another company refunds a payment", 404, "POST", f"/v1/payments/{pid}/refunds", {"amount": 100}, keyed(who=other))

    # Refunds and payouts that must be refused
    expect("refund of an unpaid payment", 422, "POST", f"/v1/payments/{pid}/refunds", {"amount": 100}, keyed())
    expect("refund of nothing", 400, "POST", f"/v1/payments/{pid}/refunds", {"amount": 0}, keyed())
    expect("refund of a fraction", 400, "POST", f"/v1/payments/{pid}/refunds", {"amount": 100.5}, keyed())
    expect("payout to a stranger", 422, "POST", "/v1/payouts", {"merchant": "nobody"}, keyed())
    expect("resolving a payout that is not there", 404, "POST", f"/v1/payouts/{uuid.uuid4()}/simulate", {"result": "PROCESSED"}, auth)
    expect("paying an order that is not there", 404, "POST", "/mock-gateway/orders/nope/pay", {"scenario": "SUCCESS"})
    expect("unknown scenario", 400, "POST", f"/mock-gateway/orders/{payment['orderRef']}/pay", {"scenario": "MAGIC"})

    # A rupee and a half: no refund may strand the last 50 paise
    status, text = send("POST", "/v1/payments", {"merchant": "shop", "amount": 150}, keyed())
    small = json.loads(text)["payment"]
    send("POST", f"/mock-gateway/orders/{small['orderRef']}/pay", {"scenario": "SUCCESS"})
    for _ in range(50):
        if json.loads(send("GET", f"/v1/payments/{small['id']}", headers=auth)[1])["payment"]["status"] == "SUCCEEDED":
            break
        time.sleep(0.2)
    expect("a refund that would strand 50 paise", 422, "POST", f"/v1/payments/{small['id']}/refunds", {"amount": 100}, keyed())
    expect("the whole small payment", 201, "POST", f"/v1/payments/{small['id']}/refunds", {"amount": 150}, keyed())

    # Reconciliation
    for name, report in [
        ("report id with spaces", {"reportId": "a b", "lines": []}),
        ("report without lines", {"reportId": "r"}),
        ("report line without an amount", {"reportId": "r", "lines": [{"orderRef": "a", "paymentRef": "b"}]}),
        ("report line that is null", {"reportId": "r", "lines": [None]}),
        ("report amount with a fraction", {"reportId": "r", "lines": [{"orderRef": "a", "paymentRef": "b", "amount": 1.5}]}),
    ]:
        expect(name, 400, "POST", "/v1/reconciliation", report, auth)

    # Webhooks
    hook = f"/hooks/mock/{one['tenantId']}"
    secret = one["webhookSecret"].encode()

    def signed(text):
        return {"X-Signature": hmac.new(secret, text, hashlib.sha256).hexdigest()}

    expect("webhook with a wrong signature", 401, "POST", hook, raw=b"{}", headers={"X-Signature": "00"})
    expect("webhook with no signature", 401, "POST", hook, raw=b"{}")
    expect("webhook for no company", 404, "POST", f"/hooks/mock/{uuid.uuid4()}", raw=b"{}")
    expect("webhook for no gateway", 404, "POST", f"/hooks/bank/{one['tenantId']}", raw=b"{}")
    for name, body in [
        ("signed webhook that is not JSON", b"hello"),
        ("signed webhook with no event id", b'{"type":"payment.captured"}'),
    ]:
        expect(name, 400, "POST", hook, raw=body, headers=signed(body))
    # Accepted and set aside; a worker must not choke on these for ever.
    for body in [b'{"eventId":"e-no-type"}', b'{"eventId":"e-odd","type":"order.paid"}']:
        expect("signed webhook of an unknown kind", (200, 400), "POST", hook, raw=body, headers=signed(body))

    print(f"{checked} bad or unusual requests sent, {len(found)} handled wrongly.")
    for problem in found:
        print("  FLAW " + problem)
    sys.exit(1 if found else 0)


if __name__ == "__main__":
    main()
