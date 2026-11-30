#!/usr/bin/env python3
"""End-to-end check of a deployed Snapcrack Matrix homeserver (stdlib only).

Registers two users with the registration token, checks that the server is closed (no token,
no federation, no admin API from outside), creates an encrypted DM, lets one user register a
UnifiedPush pusher on the own ntfy and checks that a message wakes it, then redacts the message.

Usage: matrix_smoke.py --homeserver https://matrix.example.org --token TOKEN \
           --ntfy-public https://push.example.org --ntfy-local http://127.0.0.1:8088 [--cafile ca.pem]
"""
import argparse
import json
import ssl
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid

parser = argparse.ArgumentParser()
parser.add_argument("--homeserver", required=True)
parser.add_argument("--token", required=True)
parser.add_argument("--ntfy-public", required=True, help="ntfy base URL as configured (NTFY_BASE_URL)")
parser.add_argument("--ntfy-local", required=True, help="where this script can subscribe to ntfy")
parser.add_argument("--cafile")
parser.add_argument("--resolve", action="append", default=[], help="host:ip, like curl --resolve (repeatable)")
args = parser.parse_args()

ctx = ssl.create_default_context(cafile=args.cafile)
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=ctx))

if args.resolve:
    import socket
    overrides = dict(entry.split(":", 1) for entry in args.resolve)
    real_getaddrinfo = socket.getaddrinfo
    socket.getaddrinfo = lambda h, *a, **k: real_getaddrinfo(overrides.get(h, h), *a, **k)


def call(method, path, body=None, token=None, base=None, expect=(200,)):
    url = (base or args.homeserver) + path
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with opener.open(req, timeout=30) as resp:
            status, raw = resp.status, resp.read()
    except urllib.error.HTTPError as e:
        status, raw = e.code, e.read()
    parsed = json.loads(raw) if raw[:1] in (b"{", b"[") else raw
    if status not in expect:
        sys.exit(f"FAIL {method} {path}: {status} {parsed}")
    return status, parsed


def check(cond, what):
    if not cond:
        sys.exit("FAIL " + what)
    print("ok  " + what)


def register(username, password, token):
    body = {"username": username, "password": password, "inhibit_login": False,
            "initial_device_display_name": "smoke test"}
    status, resp = call("POST", "/_matrix/client/v3/register", body, expect=(200, 401))
    session = resp.get("session")
    for _ in range(4):
        if status == 200:
            return resp
        done = resp.get("completed", [])
        stage = next(s for flow in resp["flows"] for s in flow["stages"] if s not in done)
        auth = {"type": stage, "session": session}
        if stage == "m.login.registration_token":
            auth["token"] = token
        body["auth"] = auth
        status, resp = call("POST", "/_matrix/client/v3/register", body, expect=(200, 401, 403))
        if status == 403 or (status == 401 and "errcode" in resp):
            return None  # e.g. an invalid token
    sys.exit("registration did not finish")


_, versions = call("GET", "/_matrix/client/versions")
check(versions.get("unstable_features", {}).get("org.matrix.simplified_msc3575") is True,
      "simplified sliding sync is available (needed by the Matrix SDK)")

status, flows = call("POST", "/_matrix/client/v3/register", {"username": "x", "password": "y" * 12}, expect=(401,))
check(all("m.login.registration_token" in f["stages"] for f in flows["flows"]), "registration requires a token")
check(register("smoke_" + uuid.uuid4().hex[:6], "correct horse battery", "wrong-token") is None,
      "a wrong token is rejected")

suffix = uuid.uuid4().hex[:6]
anna = register("anna_" + suffix, "correct horse battery", args.token)
ben = register("ben_" + suffix, "correct horse battery", args.token)
check(anna and ben, "two users registered with the token")
ta, tb = anna["access_token"], ben["access_token"]

for path in ("/_matrix/federation/v1/version", "/_matrix/key/v2/server", "/_synapse/admin/v1/server_version"):
    status, _ = call("GET", path, expect=(404,))
check(True, "federation and admin API are not reachable from outside")

_, room = call("POST", "/_matrix/client/v3/createRoom",
               {"preset": "trusted_private_chat", "is_direct": True, "invite": [ben["user_id"]]}, token=ta)
room_id = room["room_id"]
call("POST", f"/_matrix/client/v3/join/{room_id}", {}, token=tb)
_, enc = call("GET", f"/_matrix/client/v3/rooms/{room_id}/state/m.room.encryption/", token=ta)
check(enc.get("algorithm") == "m.megolm.v1.aes-sha2", "new rooms are end-to-end encrypted by default")

# Ben's phone: UnifiedPush endpoint on the own ntfy, Matrix gateway of that ntfy.
topic = "upSmoke" + uuid.uuid4().hex[:10]
pushkey = f"{args.ntfy_public}/{topic}?up=1"
_, gw = call("GET", "/_matrix/push/v1/notify", base=args.ntfy_public)
check(gw.get("unifiedpush", {}).get("gateway") == "matrix", "ntfy offers the Matrix push gateway")
call("POST", "/_matrix/client/v3/pushers/set", {
    "kind": "http", "app_id": "io.github.oberlellek.snapcrack.matrix", "pushkey": pushkey,
    "app_display_name": "Snapcrack Matrix", "device_display_name": "smoke test", "lang": "de",
    "data": {"url": f"{args.ntfy_public}/_matrix/push/v1/notify"},
}, token=tb)

received = []


def listen():
    req = urllib.request.Request(f"{args.ntfy_local}/{topic}/json")
    with opener.open(req, timeout=40) as stream:
        for line in stream:
            event = json.loads(line)
            if event.get("event") == "message":
                received.append(event)
                return


listener = threading.Thread(target=listen, daemon=True)
listener.start()
time.sleep(2)
txn = uuid.uuid4().hex
_, sent = call("PUT", f"/_matrix/client/v3/rooms/{room_id}/send/m.room.message/{txn}",
               {"msgtype": "m.text", "body": "Wach auf"}, token=ta)
listener.join(30)
check(received, "a message wakes the recipient through the own ntfy")
check("Wach auf" not in received[0].get("message", ""), "the push does not contain the message")

event_id = sent["event_id"]
call("PUT", f"/_matrix/client/v3/rooms/{room_id}/redact/{event_id}/{uuid.uuid4().hex}", {}, token=tb)
_, event = call("GET", f"/_matrix/client/v3/rooms/{room_id}/event/{event_id}", token=ta)
check(event.get("content") == {}, "the recipient can delete (redact) a message after viewing")

print("All checks passed.")
