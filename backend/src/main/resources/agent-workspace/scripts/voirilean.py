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
    "RESOURCE_FAILED",
    "CANCELLED",
}
TERMINAL_SESSION_STATES = {"COMPLETED", "GIVEN_UP", "TIMED_OUT", "ROLLED_BACK"}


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


def load_session_data():
    if SESSION_FILE.is_file():
        return json.loads(SESSION_FILE.read_text(encoding="utf-8"))
    return {}


def resolve_session_id(explicit_id):
    if explicit_id:
        return explicit_id
    env_sid = os.environ.get("VOIRILEAN_SESSION", "").strip()
    if env_sid:
        return env_sid
    sid = load_session_data().get("sessionId")
    if sid:
        return sid
    raise RuntimeError("No active sessionId found; pass --session or run `start --project <slug> <cardCode>` first.")


def resolve_project_id(explicit_project):
    if explicit_project:
        return explicit_project
    pid = load_session_data().get("projectId")
    if pid:
        return pid
    return None


def save_session(payload):
    SESSION_FILE.parent.mkdir(parents=True, exist_ok=True)
    SESSION_FILE.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def clear_session():
    if SESSION_FILE.exists():
        SESSION_FILE.unlink()


def clear_session_if_matches(sid):
    cur = load_session_data().get("sessionId")
    if cur and cur == sid:
        clear_session()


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
            return json.loads(text)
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
    if isinstance(data, dict):
        d = data.get("data")
        if isinstance(d, dict) and d.get("warning"):
            print(f"[WARNING] {d['warning']}", file=sys.stderr)


def bounded_timeout(requested, default_val, max_val):
    t = default_val if requested is None else int(requested)
    if t <= 0:
        raise RuntimeError("--timeout must be > 0")
    if t > max_val:
        print(f"[INFO] Clamping --timeout {t}s to maximum allowed {max_val}s.", file=sys.stderr)
        return max_val
    return t


def stream_job_log(sid, job_id, interval, max_timeout):
    offset = 0
    queued_since = None
    warned_queued = False
    deadline = time.monotonic() + max_timeout
    while True:
        resp = api_request(
            "GET",
            f"/work/session/{sid}/job/{job_id}/log",
            query={"offset": offset, "limit": 65536},
        )
        data = resp.get("data") or {}
        content = data.get("content") or ""
        if content:
            sys.stdout.write(content)
            sys.stdout.flush()
        offset = int(data.get("nextOffset", offset))
        state = str(data.get("state") or "")
        eof = bool(data.get("eof"))

        if state == "QUEUED":
            if queued_since is None:
                queued_since = time.monotonic()
            elif not warned_queued and time.monotonic() - queued_since > 30:
                print(
                    f"[WARNING] job {job_id} has been QUEUED for >30s "
                    "(check online workers / runtime provisioning).",
                    file=sys.stderr,
                )
                warned_queued = True
        else:
            queued_since = None

        if eof or (state in TERMINAL_JOB_STATES and not content):
            print(f"\n[job {job_id}] finished with state={state}", file=sys.stderr)
            if state != "PASSED":
                raise SystemExit(1)
            return

        if time.monotonic() >= deadline:
            print(
                f"\n[TIMEOUT] Timed out after {max_timeout}s waiting for job {job_id} (last state={state}). "
                f"Backend job remains queued/running; resume with: vl.sh log --job {job_id} --follow",
                file=sys.stderr,
            )
            raise SystemExit(124)

        time.sleep(min(interval, max(0.2, deadline - time.monotonic())))


def cmd_doctor(_args):
    server_url, user_uuid, protocol = load_credentials()
    me = api_request("GET", "/work/me")
    data = me.get("data") if isinstance(me, dict) else {}
    local_sess = load_session_data()
    out = {
        "ok": True,
        "workspaceRoot": str(WORKSPACE_ROOT),
        "serverUrl": server_url,
        "protocolVersion": protocol,
        "userUuidPrefix": user_uuid[:8] + "...",
        "localSession": {
            "sessionId": local_sess.get("sessionId"),
            "projectId": local_sess.get("projectId"),
            "cardCode": local_sess.get("cardCode") or local_sess.get("cardId"),
        } if local_sess else None,
        "account": data,
    }
    print(json.dumps(out, ensure_ascii=False, indent=2))


def cmd_projects(_args):
    print_json(api_request("GET", "/work/projects"))


def cmd_docs(args):
    pid = resolve_project_id(args.project)
    if not pid:
        raise RuntimeError("Specify --project <slug>")
    req_dir = "" if args.dir in (".", "/", None) else args.dir
    print_json(
        api_request(
            "GET",
            f"/work/project/{urllib.parse.quote(pid, safe='')}/docs",
            query={"dir": req_dir, "recursive": "true" if args.recursive else "false"},
        )
    )


def cmd_doc(args):
    pid = resolve_project_id(args.project)
    if not pid:
        raise RuntimeError("Specify --project <slug>")
    print_json(
        api_request(
            "GET",
            f"/work/project/{urllib.parse.quote(pid, safe='')}/doc",
            query={"path": args.path, "startLine": args.start, "endLine": args.end},
        )
    )


def cmd_download(args):
    pid = resolve_project_id(args.project)
    if not pid:
        raise RuntimeError("Specify --project <slug>")
    server_url, user_uuid, protocol = load_credentials()
    remote_path = str(args.path).lstrip("/")
    url = f"{server_url}/work/project/{urllib.parse.quote(pid, safe='')}/doc/download?" + urllib.parse.urlencode({"path": remote_path})
    headers = {
        "X-User-UUID": user_uuid,
        "X-Voirilean-Protocol": str(protocol),
    }
    if args.out:
        out_path = Path(args.out).resolve()
    else:
        rel_safe = Path(*[part for part in Path(remote_path).parts if part not in ("", ".", "..")])
        out_path = (WORKSPACE_ROOT / "downloads" / pid / rel_safe).resolve()
    req = urllib.request.Request(url, headers=headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            raw = resp.read()
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace")
        try:
            print(json.dumps(json.loads(err_body), ensure_ascii=False, indent=2), file=sys.stderr)
        except Exception:
            print(f"HTTP {exc.code}: {err_body}", file=sys.stderr)
        raise SystemExit(1)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(raw)
    print(
        json.dumps(
            {
                "ok": True,
                "projectId": pid,
                "remotePath": remote_path,
                "localPath": str(out_path),
                "bytes": len(raw),
            },
            ensure_ascii=False,
            indent=2,
        )
    )


def cmd_cards(args):
    query = {
        "projectId": resolve_project_id(args.project),
        "status": args.status,
        "kind": args.kind,
        "group": args.group,
        "readyOnly": "true" if args.ready else None,
        "q": args.q,
        "begin": args.begin,
        "count": args.count,
    }
    print_json(api_request("GET", "/work/card/list", query=query))


def cmd_card(args):
    card_id = urllib.parse.quote(args.card_id, safe="")
    query = {"projectId": resolve_project_id(args.project)}
    print_json(api_request("GET", f"/work/card/{card_id}", query=query))


def cmd_create_card(args):
    pid = resolve_project_id(args.project)
    if not pid:
        raise RuntimeError("Specify --project <slug>")
    payload = json.loads(Path(args.file).read_text(encoding="utf-8"))
    payload["projectId"] = pid
    print_json(api_request("POST", "/work/cards", body=payload))


def cmd_start(args):
    pid = resolve_project_id(args.project)
    if not pid:
        raise RuntimeError("Specify --project <slug> when starting a session")
    resp = api_request("POST", "/work/session", body={"projectId": pid, "cardId": args.card_id})
    data = resp.get("data")
    if isinstance(data, dict) and data.get("sessionId"):
        save_session(data)
    print_json(resp)


def cmd_heartbeat(args):
    sid = resolve_session_id(args.session)
    print_json(api_request("POST", f"/work/session/{sid}/heartbeat"))


def cmd_status(args):
    sid = resolve_session_id(args.session)
    resp = api_request("GET", f"/work/session/{sid}/status", query={"limit": args.limit})
    data = resp.get("data")
    if isinstance(data, dict) and data.get("state") in TERMINAL_SESSION_STATES:
        clear_session_if_matches(sid)
    print_json(resp)


def cmd_giveup(args):
    sid = resolve_session_id(args.session)
    body = {"reasonType": args.reason_type}
    if args.reason is not None:
        body["reason"] = args.reason
    if args.evidence is not None:
        body["evidence"] = args.evidence
    resp = api_request("POST", f"/work/session/{sid}/giveup", body=body)
    clear_session_if_matches(sid)
    print_json(resp)


def cmd_split(args):
    sid = resolve_session_id(args.session)
    payload = json.loads(Path(args.file).read_text(encoding="utf-8"))
    resp = api_request("POST", f"/work/session/{sid}/split", body=payload)
    print_json(resp)
    if args.wait:
        timeout = bounded_timeout(args.timeout, 1200, 3600)
        data = resp.get("data") or {}
        job_id = data.get("typecheckJobId") or data.get("typecheckDiagnosticId")
        if job_id:
            stream_job_log(sid, job_id, args.interval, timeout)
            clear_session_if_matches(sid)


def cmd_submit_terminal(args):
    sid = resolve_session_id(args.session)
    payload = json.loads(Path(args.file).read_text(encoding="utf-8"))
    resp = api_request("POST", f"/work/session/{sid}/submit_terminal", body=payload)
    print_json(resp)
    if args.wait:
        timeout = bounded_timeout(args.timeout, 1200, 3600)
        data = resp.get("data") or {}
        job_id = data.get("typecheckJobId") or data.get("typecheckDiagnosticId")
        if job_id:
            stream_job_log(sid, job_id, args.interval, timeout)
            clear_session_if_matches(sid)


def cmd_refresh(args):
    sid = resolve_session_id(args.session)
    resp = api_request("POST", f"/work/session/{sid}/refresh")
    cur = load_session_data()
    if cur.get("sessionId") == sid and isinstance(resp.get("data"), dict):
        cur["baseRevisionId"] = resp["data"].get("baseRevisionId")
        save_session(cur)
    print_json(resp)


def cmd_check(args):
    sid = resolve_session_id(args.session)
    body = {}
    if args.kind:
        body["kind"] = args.kind
    if args.path:
        body["path"] = args.path
    resp = api_request("POST", f"/work/session/{sid}/check", body=body)
    print_json(resp)
    data = resp.get("data") or {}
    job_id = data.get("jobId") or data.get("diagnosticId")
    if job_id is None:
        # Synchronous in-process SOURCE check
        if args.wait and data.get("state") != "PASSED":
            raise SystemExit(1)
        return
    if args.wait:
        timeout = bounded_timeout(args.timeout, 600, 1800)
        stream_job_log(sid, job_id, args.interval, timeout)


def cmd_finish(args):
    sid = resolve_session_id(args.session)
    if args.review_file:
        review = Path(args.review_file).read_text(encoding="utf-8")
    elif args.review:
        review = args.review
    else:
        raise RuntimeError("Provide --review-file <path> or --review <text>")
    resp = api_request("POST", f"/work/session/{sid}/finish", body={"review": review})
    print_json(resp)
    if args.wait:
        timeout = bounded_timeout(args.timeout, 1200, 3600)
        data = resp.get("data") or {}
        job_id = data.get("jobId") or data.get("acceptanceId")
        if job_id:
            stream_job_log(sid, job_id, args.interval, timeout)
            clear_session_if_matches(sid)


def cmd_ls(args):
    sid = resolve_session_id(args.session)
    body = {"path": args.path or "", "recursive": bool(args.recursive)}
    if args.max_depth is not None:
        body["maxDepth"] = args.max_depth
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
        raise RuntimeError("Provide --from <file>, --stdin, or --content <text>")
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
    job_id = args.job or args.diagnostic or args.acceptance
    if not job_id:
        raise RuntimeError("Provide --job <id> (or alias --diagnostic / --acceptance)")
    if args.follow:
        timeout = bounded_timeout(args.timeout, 600, 3600)
        stream_job_log(sid, job_id, args.interval, timeout)
    else:
        print_json(
            api_request(
                "GET",
                f"/work/session/{sid}/job/{job_id}/log",
                query={"offset": args.offset, "limit": args.limit},
            )
        )


def build_parser():
    parser = argparse.ArgumentParser(description="Voirilean workspace CLI")
    parser.add_argument("--session", help="Override active session UUID")
    session_parent = argparse.ArgumentParser(add_help=False)
    session_parent.add_argument("--session", default=argparse.SUPPRESS, help="Override active session UUID")
    sub = parser.add_subparsers(dest="command", required=True)

    p_doc_check = sub.add_parser("doctor", aliases=["whoami"], help="Check central connectivity, capabilities, active sessions, and projects")
    p_doc_check.set_defaults(func=cmd_doctor)

    p_projects = sub.add_parser("projects", help="List available formalization projects")
    p_projects.set_defaults(func=cmd_projects)

    p_docs = sub.add_parser("docs", help="List project mainline files/docs")
    p_docs.add_argument("--project", required=False)
    p_docs.add_argument("dir", nargs="?", default="docs")
    p_docs.add_argument("--recursive", action="store_true", default=True)
    p_docs.set_defaults(func=cmd_docs)

    p_doc = sub.add_parser("doc", help="Read UTF-8 text file on project mainline (OVERVIEW.md, docs/*.md, etc.)")
    p_doc.add_argument("--project", required=False)
    p_doc.add_argument("path")
    p_doc.add_argument("--start", type=int)
    p_doc.add_argument("--end", type=int)
    p_doc.set_defaults(func=cmd_doc)

    p_dl = sub.add_parser("download", help="Download binary/large file (PDF, image, paper) from project mainline to local downloads/")
    p_dl.add_argument("--project", required=False)
    p_dl.add_argument("path")
    p_dl.add_argument("--out", required=False, help="Optional destination path on local machine")
    p_dl.set_defaults(func=cmd_download)

    p_cards = sub.add_parser("cards", help="List cards in a project")
    p_cards.add_argument("--project")
    p_cards.add_argument("--status")
    p_cards.add_argument("--kind")
    p_cards.add_argument("--group")
    p_cards.add_argument("--ready", action="store_true")
    p_cards.add_argument("--q")
    p_cards.add_argument("--begin", type=int, default=0)
    p_cards.add_argument("--count", type=int, default=20)
    p_cards.set_defaults(func=cmd_cards)

    p_card = sub.add_parser("card", help="Get card details")
    p_card.add_argument("--project")
    p_card.add_argument("card_id")
    p_card.set_defaults(func=cmd_card)

    p_cc = sub.add_parser("create-card", help="Create a standalone card (requires canCreateCard)")
    p_cc.add_argument("--project")
    p_cc.add_argument("--file", required=True)
    p_cc.set_defaults(func=cmd_create_card)

    p_start = sub.add_parser("start", help="Claim card and create session")
    p_start.add_argument("--project")
    p_start.add_argument("card_id")
    p_start.set_defaults(func=cmd_start)

    p_hb = sub.add_parser("heartbeat", parents=[session_parent], help="Refresh session heartbeat")
    p_hb.set_defaults(func=cmd_heartbeat)

    p_st = sub.add_parser("status", parents=[session_parent], help="Get session status")
    p_st.add_argument("--limit", type=int, default=20)
    p_st.set_defaults(func=cmd_status)

    p_gu = sub.add_parser("giveup", parents=[session_parent], help="Give up current session with structured reason")
    p_gu.add_argument(
        "--reason-type",
        choices=["TOO_HARD", "NEED_SPLIT", "INVALID_STATEMENT", "OTHER"],
        default="OTHER",
    )
    p_gu.add_argument("--reason")
    p_gu.add_argument("--evidence")
    p_gu.set_defaults(func=cmd_giveup)

    p_split = sub.add_parser("split", parents=[session_parent], help="Split current card into a single-sink child DAG")
    p_split.add_argument("--file", required=True)
    p_split.add_argument("--wait", action="store_true")
    p_split.add_argument("--timeout", type=int)
    p_split.add_argument("--interval", type=float, default=2.0)
    p_split.set_defaults(func=cmd_split)

    p_term = sub.add_parser("submit-terminal", parents=[session_parent], help="Complete GENESIS by submitting TERMINAL target")
    p_term.add_argument("--file", required=True)
    p_term.add_argument("--wait", action="store_true")
    p_term.add_argument("--timeout", type=int)
    p_term.add_argument("--interval", type=float, default=2.0)
    p_term.set_defaults(func=cmd_submit_terminal)

    p_rf = sub.add_parser("refresh", parents=[session_parent], help="Refresh unowned files from mainline")
    p_rf.set_defaults(func=cmd_refresh)

    p_chk = sub.add_parser("check", parents=[session_parent], help="Run diagnostic check")
    p_chk.add_argument("--kind", choices=["LEAN", "CHECK", "SOURCE"])
    p_chk.add_argument("--path")
    p_chk.add_argument("--wait", action="store_true")
    p_chk.add_argument("--timeout", type=int)
    p_chk.add_argument("--interval", type=float, default=2.0)
    p_chk.set_defaults(func=cmd_check)

    p_fin = sub.add_parser("finish", parents=[session_parent], help="Submit central acceptance")
    p_fin.add_argument("--review-file")
    p_fin.add_argument("--review")
    p_fin.add_argument("--wait", action="store_true")
    p_fin.add_argument("--timeout", type=int)
    p_fin.add_argument("--interval", type=float, default=2.0)
    p_fin.set_defaults(func=cmd_finish)

    p_ls = sub.add_parser("ls", parents=[session_parent], help="List workspace files")
    p_ls.add_argument("path", nargs="?", default="")
    p_ls.add_argument("--recursive", action="store_true")
    p_ls.add_argument("--max-depth", type=int, default=None)
    p_ls.set_defaults(func=cmd_ls)

    p_rd = sub.add_parser("read", parents=[session_parent], help="Read workspace file")
    p_rd.add_argument("path")
    p_rd.add_argument("--start", type=int)
    p_rd.add_argument("--end", type=int)
    p_rd.set_defaults(func=cmd_read)

    p_wr = sub.add_parser("write", parents=[session_parent], help="Write workspace file")
    p_wr.add_argument("path")
    p_wr.add_argument("--from", dest="from_file")
    p_wr.add_argument("--stdin", action="store_true")
    p_wr.add_argument("--content")
    p_wr.add_argument("--expected-sha256")
    p_wr.set_defaults(func=cmd_write)

    p_del = sub.add_parser("delete", parents=[session_parent], help="Delete workspace file")
    p_del.add_argument("path")
    p_del.add_argument("--expected-sha256")
    p_del.set_defaults(func=cmd_delete)

    p_rep = sub.add_parser("replace", parents=[session_parent], help="Replace text in workspace file")
    p_rep.add_argument("path")
    p_rep.add_argument("--old")
    p_rep.add_argument("--old-file")
    p_rep.add_argument("--new")
    p_rep.add_argument("--new-file")
    p_rep.add_argument("--all", action="store_true")
    p_rep.add_argument("--expected-occurrences", type=int, default=1)
    p_rep.add_argument("--expected-sha256")
    p_rep.set_defaults(func=cmd_replace)

    p_log = sub.add_parser("log", parents=[session_parent], help="Read job log (diagnostic, typecheck, or acceptance)")
    p_log.add_argument("--job")
    p_log.add_argument("--diagnostic", help="Alias for --job")
    p_log.add_argument("--acceptance", help="Alias for --job")
    p_log.add_argument("--offset", type=int, default=0)
    p_log.add_argument("--limit", type=int, default=65536)
    p_log.add_argument("--follow", action="store_true")
    p_log.add_argument("--timeout", type=int)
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
