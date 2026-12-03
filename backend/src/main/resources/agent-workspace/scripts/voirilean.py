#!/usr/bin/env python3
"""Zero-dependency CLI client for Voirilean central server /work/** APIs."""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

WORKSPACE_ROOT = Path(__file__).resolve().parents[1]
CREDENTIALS_FILE = WORKSPACE_ROOT / ".voirilean" / "credentials.json"
SESSION_FILE = WORKSPACE_ROOT / ".voirilean" / "session.json"
TERMINAL_JOB_STATES = {
    "PASSED",
    "FAILED",
    "CONFLICT",
    "RESOURCE_FAILED",
    "CANCELLED",
    "STALE",
}
TERMINAL_SESSION_STATES = {"COMPLETED", "GIVEN_UP", "TIMED_OUT"}


def load_credentials():
    if not CREDENTIALS_FILE.is_file():
        raise RuntimeError(f"Credentials file not found: {CREDENTIALS_FILE}")
    data = json.loads(CREDENTIALS_FILE.read_text(encoding="utf-8"))
    server_url = str(data.get("serverUrl", "")).rstrip("/")
    user_uuid = str(data.get("userUuid", "")).strip()
    protocol = int(data.get("protocolVersion", 1))
    if not server_url or not user_uuid:
        raise RuntimeError("Invalid credentials.json: missing serverUrl or userUuid")
    return server_url, user_uuid, protocol


def resolve_session_id(explicit_id):
    if explicit_id:
        return explicit_id
    if SESSION_FILE.is_file():
        data = json.loads(SESSION_FILE.read_text(encoding="utf-8"))
        sid = data.get("sessionId")
        if sid:
            return sid
    raise RuntimeError("No active sessionId found; pass --session or run `start <cardId>` first.")


def save_session(payload):
    SESSION_FILE.parent.mkdir(parents=True, exist_ok=True)
    SESSION_FILE.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def clear_session():
    if SESSION_FILE.exists():
        SESSION_FILE.unlink()


def api_request(method, path, *, query=None, body=None, timeout=60):
    server_url, user_uuid, protocol = load_credentials()
    url = server_url + path
    if query:
        filtered = {k: v for k, v in query.items() if v is not None}
        if filtered:
            url += "?" + urllib.parse.urlencode(filtered)
    headers = {
        "X-User-UUID": user_uuid,
        "X-Voirilean-Protocol": str(protocol),
        "Accept": "application/json",
    }
    raw = None
    if body is not None:
        headers["Content-Type"] = "application/json; charset=utf-8"
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=raw, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            text = resp.read().decode("utf-8")
            parsed = json.loads(text)
            return parsed
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(err_body)
            print(json.dumps(parsed, ensure_ascii=False, indent=2), file=sys.stderr)
        except Exception:
            print(f"HTTP {exc.code}: {err_body}", file=sys.stderr)
        raise SystemExit(1)


def print_json(data):
    print(json.dumps(data, ensure_ascii=False, indent=2))


def cmd_cards(args):
    query = {
        "status": args.status,
        "kind": args.kind,
        "group": args.group,
        "campaign": args.campaign,
        "readyOnly": "true" if args.ready else None,
        "q": args.q,
        "begin": args.begin,
        "count": args.count,
    }
    print_json(api_request("GET", "/work/card/list", query=query))


def cmd_card(args):
    card_id = urllib.parse.quote(args.card_id, safe="")
    print_json(api_request("GET", f"/work/card/{card_id}"))


def cmd_start(args):
    resp = api_request("POST", "/work/session", body={"cardId": args.card_id})
    data = resp.get("data")
    if isinstance(data, dict) and data.get("sessionId"):
        save_session(data)
    print_json(resp)


def cmd_heartbeat(args):
    sid = resolve_session_id(args.session)
    print_json(api_request("POST", f"/work/session/{sid}/heartbeat", body={}))


def cmd_status(args):
    sid = resolve_session_id(args.session)
    print_json(api_request("GET", f"/work/session/{sid}/status", query={"limit": args.limit}))


def cmd_giveup(args):
    sid = resolve_session_id(args.session)
    body = {"reason": args.reason} if args.reason else {}
    resp = api_request("POST", f"/work/session/{sid}/giveup", body=body)
    clear_session()
    print_json(resp)


def cmd_refresh(args):
    sid = resolve_session_id(args.session)
    print_json(api_request("POST", f"/work/session/{sid}/refresh", body={}))


def stream_job_log(sid, category, job_id, interval=2.0):
    offset = 0
    while True:
        resp = api_request(
            "GET",
            f"/work/session/{sid}/{category}/{job_id}/log",
            query={"offset": offset, "limit": 65536},
        )
        data = resp.get("data") or {}
        chunk = data.get("content") or ""
        if chunk:
            sys.stdout.write(chunk)
            sys.stdout.flush()
        offset = int(data.get("nextOffset", offset))
        state = data.get("state", "")
        if data.get("eof") and state in TERMINAL_JOB_STATES:
            return state
        time.sleep(interval)


def cmd_check(args):
    sid = resolve_session_id(args.session)
    body = {}
    if args.kind:
        body["kind"] = args.kind
    if args.path:
        body["path"] = args.path
    resp = api_request("POST", f"/work/session/{sid}/check", body=body)
    print_json(resp)
    if not args.wait:
        return
    diag_id = (resp.get("data") or {}).get("diagnosticId")
    if not diag_id:
        return
    final_state = stream_job_log(sid, "diagnostic", diag_id, args.interval)
    status_resp = api_request("GET", f"/work/session/{sid}/status", query={"limit": 5})
    print_json(status_resp)
    if final_state != "PASSED":
        raise SystemExit(1)


def cmd_finish(args):
    sid = resolve_session_id(args.session)
    if args.review_file:
        review = Path(args.review_file).read_text(encoding="utf-8")
    elif args.review is not None:
        review = args.review
    else:
        raise RuntimeError("Provide --review-file or --review")
    resp = api_request("POST", f"/work/session/{sid}/finish", body={"review": review})
    print_json(resp)
    if not args.wait:
        return
    acc_id = (resp.get("data") or {}).get("acceptanceId")
    if not acc_id:
        return
    final_state = stream_job_log(sid, "acceptance", acc_id, args.interval)
    status_resp = api_request("GET", f"/work/session/{sid}/status", query={"limit": 5})
    print_json(status_resp)
    sess_state = (status_resp.get("data") or {}).get("state")
    if sess_state in TERMINAL_SESSION_STATES:
        clear_session()
    if final_state != "PASSED":
        raise SystemExit(1)


def cmd_ls(args):
    sid = resolve_session_id(args.session)
    max_depth = args.max_depth if args.max_depth is not None else (8 if args.recursive else 1)
    body = {"path": args.path or "", "recursive": args.recursive, "maxDepth": max_depth}
    print_json(api_request("POST", f"/work/session/{sid}/list_files", body=body))


def cmd_read(args):
    sid = resolve_session_id(args.session)
    body = {"path": args.path}
    if args.start is not None:
        body["startLine"] = args.start
    if args.end is not None:
        body["endLine"] = args.end
    print_json(api_request("POST", f"/work/session/{sid}/read_file", body=body))


def cmd_write(args):
    sid = resolve_session_id(args.session)
    if args.from_file:
        content = Path(args.from_file).read_text(encoding="utf-8")
    elif args.stdin:
        content = sys.stdin.read()
    elif args.content is not None:
        content = args.content
    else:
        raise RuntimeError("Provide --from, --stdin, or --content")
    body = {"path": args.path, "content": content}
    if args.expected_sha256:
        body["expectedSha256"] = args.expected_sha256
    print_json(api_request("POST", f"/work/session/{sid}/write_file", body=body))


def cmd_delete(args):
    sid = resolve_session_id(args.session)
    body = {"path": args.path}
    if args.expected_sha256:
        body["expectedSha256"] = args.expected_sha256
    print_json(api_request("POST", f"/work/session/{sid}/delete_file", body=body))


def cmd_replace(args):
    sid = resolve_session_id(args.session)
    old_text = Path(args.old_file).read_text(encoding="utf-8") if args.old_file else args.old
    new_text = Path(args.new_file).read_text(encoding="utf-8") if args.new_file else args.new
    if old_text is None or new_text is None:
        raise RuntimeError("Provide --old/--old-file and --new/--new-file")
    body = {
        "path": args.path,
        "oldText": old_text,
        "newText": new_text,
        "replaceAll": args.all,
        "expectedOccurrences": args.expected_occurrences,
    }
    if args.expected_sha256:
        body["expectedSha256"] = args.expected_sha256
    print_json(api_request("POST", f"/work/session/{sid}/replace_file", body=body))


def cmd_log(args):
    sid = resolve_session_id(args.session)
    if args.diagnostic:
        category, job_id = "diagnostic", args.diagnostic
    elif args.acceptance:
        category, job_id = "acceptance", args.acceptance
    else:
        raise RuntimeError("Provide --diagnostic <id> or --acceptance <id>")
    if args.follow:
        stream_job_log(sid, category, job_id, args.interval)
    else:
        print_json(
            api_request(
                "GET",
                f"/work/session/{sid}/{category}/{job_id}/log",
                query={"offset": args.offset, "limit": args.limit},
            )
        )


def build_parser():
    parser = argparse.ArgumentParser(description="Voirilean workspace CLI")
    parser.add_argument("--session", help="Override active session UUID")
    sub = parser.add_subparsers(dest="command", required=True)

    p_cards = sub.add_parser("cards", help="List cards")
    p_cards.add_argument("--status")
    p_cards.add_argument("--kind")
    p_cards.add_argument("--group")
    p_cards.add_argument("--campaign")
    p_cards.add_argument("--ready", action="store_true")
    p_cards.add_argument("--q")
    p_cards.add_argument("--begin", type=int, default=0)
    p_cards.add_argument("--count", type=int, default=20)
    p_cards.set_defaults(func=cmd_cards)

    p_card = sub.add_parser("card", help="Get card details")
    p_card.add_argument("card_id")
    p_card.set_defaults(func=cmd_card)

    p_start = sub.add_parser("start", help="Claim card and create session")
    p_start.add_argument("card_id")
    p_start.set_defaults(func=cmd_start)

    p_hb = sub.add_parser("heartbeat", help="Refresh session heartbeat")
    p_hb.set_defaults(func=cmd_heartbeat)

    p_st = sub.add_parser("status", help="Get session status")
    p_st.add_argument("--limit", type=int, default=20)
    p_st.set_defaults(func=cmd_status)

    p_gu = sub.add_parser("giveup", help="Give up current session")
    p_gu.add_argument("--reason")
    p_gu.set_defaults(func=cmd_giveup)

    p_rf = sub.add_parser("refresh", help="Refresh unowned files from mainline")
    p_rf.set_defaults(func=cmd_refresh)

    p_chk = sub.add_parser("check", help="Run diagnostic check")
    p_chk.add_argument("--kind", choices=["LEAN", "CHECK", "SOURCE"])
    p_chk.add_argument("--path")
    p_chk.add_argument("--wait", action="store_true")
    p_chk.add_argument("--interval", type=float, default=2.0)
    p_chk.set_defaults(func=cmd_check)

    p_fin = sub.add_parser("finish", help="Submit central acceptance")
    p_fin.add_argument("--review-file")
    p_fin.add_argument("--review")
    p_fin.add_argument("--wait", action="store_true")
    p_fin.add_argument("--interval", type=float, default=2.0)
    p_fin.set_defaults(func=cmd_finish)

    p_ls = sub.add_parser("ls", help="List workspace files")
    p_ls.add_argument("path", nargs="?", default="")
    p_ls.add_argument("--recursive", action="store_true")
    p_ls.add_argument("--max-depth", type=int, default=None)
    p_ls.set_defaults(func=cmd_ls)

    p_rd = sub.add_parser("read", help="Read workspace file")
    p_rd.add_argument("path")
    p_rd.add_argument("--start", type=int)
    p_rd.add_argument("--end", type=int)
    p_rd.set_defaults(func=cmd_read)

    p_wr = sub.add_parser("write", help="Write workspace file")
    p_wr.add_argument("path")
    p_wr.add_argument("--from", dest="from_file")
    p_wr.add_argument("--stdin", action="store_true")
    p_wr.add_argument("--content")
    p_wr.add_argument("--expected-sha256")
    p_wr.set_defaults(func=cmd_write)

    p_del = sub.add_parser("delete", help="Delete workspace file")
    p_del.add_argument("path")
    p_del.add_argument("--expected-sha256")
    p_del.set_defaults(func=cmd_delete)

    p_rep = sub.add_parser("replace", help="Replace text in workspace file")
    p_rep.add_argument("path")
    p_rep.add_argument("--old")
    p_rep.add_argument("--old-file")
    p_rep.add_argument("--new")
    p_rep.add_argument("--new-file")
    p_rep.add_argument("--all", action="store_true")
    p_rep.add_argument("--expected-occurrences", type=int, default=1)
    p_rep.add_argument("--expected-sha256")
    p_rep.set_defaults(func=cmd_replace)

    p_log = sub.add_parser("log", help="Read diagnostic or acceptance log")
    p_log.add_argument("--diagnostic")
    p_log.add_argument("--acceptance")
    p_log.add_argument("--offset", type=int, default=0)
    p_log.add_argument("--limit", type=int, default=65536)
    p_log.add_argument("--follow", action="store_true")
    p_log.add_argument("--interval", type=float, default=2.0)
    p_log.set_defaults(func=cmd_log)

    return parser


def main():
    parser = build_parser()
    args = parser.parse_args()
    try:
        args.func(args)
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(2)


if __name__ == "__main__":
    main()
