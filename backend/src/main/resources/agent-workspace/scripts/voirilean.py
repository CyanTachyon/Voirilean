#!/usr/bin/env python3
"""Zero-dependency CLI client for Voirilean central server /work/** APIs."""

import argparse
import json
import mimetypes
import os
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

WORKSPACE_ROOT = Path(__file__).resolve().parents[1]
CREDENTIALS_FILE = WORKSPACE_ROOT / ".voirilean" / "credentials.json"
SESSION_FILE = WORKSPACE_ROOT / ".voirilean" / "session.json"
SESSIONS_DIR = WORKSPACE_ROOT / "sessions"
TERMINAL_JOB_STATES = {"PASSED", "FAILED", "RESOURCE_FAILED", "CANCELLED"}
TERMINAL_SESSION_STATES = {"COMPLETED", "GIVEN_UP", "TIMED_OUT", "ROLLED_BACK"}


def compact(d):
    return {k: v for k, v in d.items() if v is not None}


_CACHED_CREDENTIALS = None


def load_credentials():
    global _CACHED_CREDENTIALS
    if _CACHED_CREDENTIALS is not None:
        return _CACHED_CREDENTIALS
    if not CREDENTIALS_FILE.is_file():
        raise RuntimeError(f"Credentials file not found: {CREDENTIALS_FILE}")
    data = json.loads(CREDENTIALS_FILE.read_text(encoding="utf-8"))
    server_url = str(data.get("serverUrl", "")).rstrip("/")
    user_uuid = str(data.get("userUuid", "")).strip()
    raw_ws_version = data.get("workspaceVersion")
    if not server_url or not user_uuid or raw_ws_version is None:
        raise RuntimeError("Invalid credentials.json: missing serverUrl, userUuid, or workspaceVersion")
    workspace_version = int(raw_ws_version)
    _CACHED_CREDENTIALS = (server_url, user_uuid, workspace_version)
    return _CACHED_CREDENTIALS


def load_session_data():
    return json.loads(SESSION_FILE.read_text(encoding="utf-8")) if SESSION_FILE.is_file() else {}


def resolve_session_id(explicit_id):
    sid = explicit_id or os.environ.get("VOIRILEAN_SESSION", "").strip() or load_session_data().get("sessionId")
    if not sid:
        raise RuntimeError("No active sessionId found; pass --session or run `start --project <slug> <cardCode>` first.")
    return sid


def resolve_project_id(explicit_project, required=False):
    pid = explicit_project or load_session_data().get("projectId")
    if required and not pid:
        raise RuntimeError("Specify --project <slug>")
    return pid


def session_path(sid, suffix):
    return f"/work/session/{urllib.parse.quote(str(sid), safe='')}{suffix}"


def session_temp_dir(sid) -> Path:
    sid_str = str(sid).strip()
    if (
        not sid_str
        or sid_str in (".", "..")
        or "/" in sid_str
        or "\\" in sid_str
        or "\x00" in sid_str
        or Path(sid_str).name != sid_str
    ):
        raise RuntimeError(f"Invalid sessionId for local directory: {sid!r}")
    sessions_root = SESSIONS_DIR.resolve()
    target = (sessions_root / sid_str).resolve()
    if target.parent != sessions_root:
        raise RuntimeError(f"Unsafe session directory path for sessionId: {sid!r}")
    return target


def ensure_session_dir(sid) -> Path:
    target = session_temp_dir(sid)
    target.mkdir(parents=True, exist_ok=True)
    return target


def atomic_write(target: Path, writer, *, mode="w", prefix=".tmp."):
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=prefix, suffix=".tmp", dir=str(target.parent))
    try:
        kwargs = {"encoding": "utf-8"} if "b" not in mode else {}
        with os.fdopen(fd, mode, **kwargs) as fh:
            result = writer(fh)
            fh.flush()
            if "b" not in mode:
                os.fsync(fh.fileno())
        os.replace(tmp_name, target)
        return result
    except BaseException:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def save_session(payload):
    text = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
    atomic_write(SESSION_FILE, lambda fh: fh.write(text), prefix=".session.")


def clear_session_if_matches(sid):
    if load_session_data().get("sessionId") == sid and SESSION_FILE.exists():
        SESSION_FILE.unlink()


def read_text_arg(file_path=None, text=None, *, use_stdin=False, err_msg="Missing text argument"):
    if file_path:
        return Path(file_path).read_text(encoding="utf-8")
    if use_stdin:
        return sys.stdin.read()
    if text is not None:
        return text
    raise RuntimeError(err_msg)


def print_http_error(exc):
    err_body = exc.read().decode("utf-8", errors="replace")
    try:
        print(json.dumps(json.loads(err_body), ensure_ascii=False, indent=2), file=sys.stderr)
    except Exception:
        print(f"HTTP {exc.code}: {err_body}", file=sys.stderr)


def encode_multipart_form_data(fields, files):
    """Build RFC 7578 multipart/form-data payload using only Python standard library."""
    while True:
        boundary = f"----VoirileanFormBoundary{uuid.uuid4().hex}"
        boundary_bytes = boundary.encode("ascii")
        if all(boundary_bytes not in content for _, _, content, _ in files):
            break

    chunks = []
    for name, value in fields:
        if value is None:
            continue
        safe_name = str(name).replace("\\", "\\\\").replace('"', '\\"').replace("\r", "").replace("\n", "")
        chunks.append(f"--{boundary}\r\n".encode("ascii"))
        chunks.append(f'Content-Disposition: form-data; name="{safe_name}"\r\n\r\n'.encode("utf-8"))
        chunks.append(str(value).encode("utf-8"))
        chunks.append(b"\r\n")

    for field_name, filename, content, content_type in files:
        safe_field = str(field_name).replace("\\", "\\\\").replace('"', '\\"').replace("\r", "").replace("\n", "")
        safe_filename = str(filename).replace("\\", "\\\\").replace('"', '\\"').replace("\r", "").replace("\n", "")
        chunks.append(f"--{boundary}\r\n".encode("ascii"))
        chunks.append(
            f'Content-Disposition: form-data; name="{safe_field}"; filename="{safe_filename}"\r\n'.encode("utf-8")
        )
        chunks.append(f"Content-Type: {content_type}\r\n\r\n".encode("ascii"))
        chunks.append(content)
        chunks.append(b"\r\n")

    chunks.append(f"--{boundary}--\r\n".encode("ascii"))
    return f"multipart/form-data; boundary={boundary}", b"".join(chunks)


def open_request(method, path, *, query=None, body=None, raw_body=None, content_type=None, accept="application/json", timeout=60):
    server_url, user_uuid, workspace_version = load_credentials()
    url = server_url + path
    if query:
        filtered = compact(query)
        if filtered:
            url += "?" + urllib.parse.urlencode(filtered)
    headers = {"X-User-UUID": user_uuid, "X-Voirilean-Workspace-Version": str(workspace_version)}
    if accept:
        headers["Accept"] = accept
    raw = None
    if raw_body is not None:
        if content_type:
            headers["Content-Type"] = content_type
        raw = raw_body
    elif body is not None:
        headers["Content-Type"] = "application/json; charset=utf-8"
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=raw, headers=headers, method=method)
    try:
        return urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as exc:
        print_http_error(exc)
        raise SystemExit(1)


def api_request(method, path, *, query=None, body=None, raw_body=None, content_type=None, timeout=60):
    with open_request(method, path, query=query, body=body, raw_body=raw_body, content_type=content_type, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def print_json(data):
    print(json.dumps(data, ensure_ascii=False, indent=2))
    if isinstance(data, dict) and isinstance(data.get("data"), dict) and data["data"].get("warning"):
        print(f"[WARNING] {data['data']['warning']}", file=sys.stderr)


def bounded_timeout(requested, default_val, max_val):
    t = default_val if requested is None else int(requested)
    if t <= 0:
        raise RuntimeError("--timeout must be > 0")
    if t > max_val:
        print(f"[INFO] Clamping --timeout {t}s to maximum allowed {max_val}s.", file=sys.stderr)
        return max_val
    return t


def stream_job_log(sid, job_id, interval, max_timeout, *, initial_offset=0, limit=65536, output_stream=None, raise_on_fail=True):
    if interval <= 0:
        raise RuntimeError("--interval must be > 0")
    out = output_stream or sys.stdout
    log_path = session_path(sid, f"/job/{urllib.parse.quote(str(job_id), safe='')}/log")
    offset, queued_since, warned_queued, net_errors = max(0, int(initial_offset)), None, False, 0
    chunk_limit = max(1, int(limit))
    deadline = time.monotonic() + max_timeout
    while True:
        try:
            resp = api_request("GET", log_path, query={"offset": offset, "limit": chunk_limit})
            net_errors = 0
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            net_errors += 1
            if net_errors > 5 or time.monotonic() >= deadline:
                raise RuntimeError(f"Network error polling job {job_id}: {exc}") from exc
            wait = min(float(2 ** (net_errors - 1)), 10.0, max(0.2, deadline - time.monotonic()))
            print(f"[WARNING] transient network error polling job {job_id} ({exc}); retrying in {wait:.1f}s", file=sys.stderr)
            time.sleep(wait)
            continue

        data = resp.get("data") or {}
        content = data.get("content") or ""
        if content:
            out.write(content)
            out.flush()
        offset = int(data.get("nextOffset", offset))
        state = str(data.get("state") or "")

        if state == "QUEUED":
            queued_since = queued_since or time.monotonic()
            if not warned_queued and time.monotonic() - queued_since > 30:
                print(f"[WARNING] job {job_id} has been QUEUED for >30s (check online workers / runtime provisioning).", file=sys.stderr)
                warned_queued = True
        else:
            queued_since = None

        if bool(data.get("eof")) or (state in TERMINAL_JOB_STATES and not content):
            print(f"\n[job {job_id}] finished with state={state}", file=sys.stderr)
            if raise_on_fail and state != "PASSED":
                raise SystemExit(1)
            return state

        if time.monotonic() >= deadline:
            print(
                f"\n[TIMEOUT] Timed out after {max_timeout}s waiting for job {job_id} (last state={state}). "
                f"Backend job remains queued/running; resume with: bash scripts/vl.sh log --session {sid} --job {job_id} --follow "
                f"or cancel with: bash scripts/vl.sh cancel --session {sid} --job {job_id}",
                file=sys.stderr,
            )
            raise SystemExit(124)

        time.sleep(min(0.2 if content else interval, max(0.2, deadline - time.monotonic())))


def submit_and_wait(args, suffix, body, *, job_key="jobId", default_timeout=1200, max_timeout=3600, clear_on_pass=True):
    sid = resolve_session_id(args.session)
    resp = api_request("POST", session_path(sid, suffix), body=body)
    print_json(resp)
    data = resp.get("data") or {}
    job_id = data.get(job_key)
    if args.wait and job_id:
        stream_job_log(sid, job_id, args.interval, bounded_timeout(args.timeout, default_timeout, max_timeout), output_stream=sys.stderr)
        if clear_on_pass:
            clear_session_if_matches(sid)
    return resp


def cmd_doctor(_args):
    server_url, user_uuid, workspace_version = load_credentials()
    me = api_request("GET", "/work/me")
    local_sess = load_session_data()
    print(json.dumps({
        "ok": True,
        "workspaceRoot": str(WORKSPACE_ROOT),
        "sessionsDir": str(SESSIONS_DIR),
        "serverUrl": server_url,
        "workspaceVersion": workspace_version,
        "userUuidPrefix": user_uuid[:8] + "...",
        "localSession": {
            "sessionId": local_sess.get("sessionId"),
            "projectId": local_sess.get("projectId"),
            "cardCode": local_sess.get("cardCode"),
            "sessionDir": local_sess.get("sessionDir"),
        } if local_sess else None,
        "account": me.get("data") if isinstance(me, dict) else {},
    }, ensure_ascii=False, indent=2))


def cmd_projects(_args):
    print_json(api_request("GET", "/work/projects"))


def cmd_docs(args):
    pid = resolve_project_id(args.project, required=True)
    req_dir = "" if args.dir in (".", "/", None) else args.dir
    print_json(api_request("GET", f"/work/project/{urllib.parse.quote(pid, safe='')}/docs",
                           query={"dir": req_dir, "recursive": "true" if args.recursive else "false"}))


def cmd_doc(args):
    pid = resolve_project_id(args.project, required=True)
    print_json(api_request("GET", f"/work/project/{urllib.parse.quote(pid, safe='')}/doc",
                           query={"path": args.path, "startLine": args.start, "endLine": args.end}))


def cmd_download(args):
    pid = resolve_project_id(args.project, required=True)
    remote_path = str(args.path).lstrip("/")
    if args.out:
        out_path = Path(args.out).resolve()
    else:
        rel_safe = Path(*[p for p in Path(remote_path).parts if p not in ("", ".", "..")])
        out_path = (WORKSPACE_ROOT / "downloads" / pid / rel_safe).resolve()

    with open_request("GET", f"/work/project/{urllib.parse.quote(pid, safe='')}/doc/download",
                      query={"path": remote_path}, accept=None, timeout=120) as resp:
        def write_stream(fh):
            total = 0
            while chunk := resp.read(65536):
                fh.write(chunk)
                total += len(chunk)
            return total

        total_bytes = atomic_write(out_path, write_stream, mode="wb", prefix=".dl.")
    print(json.dumps({"ok": True, "projectId": pid, "remotePath": remote_path,
                      "localPath": str(out_path), "bytes": total_bytes}, ensure_ascii=False, indent=2))


def cmd_doc_write(args):
    pid = resolve_project_id(args.project, required=True)
    content = read_text_arg(
        args.from_file,
        args.content,
        use_stdin=args.stdin,
        err_msg="Provide --from <file>, --stdin, or --content <text>",
    )
    print_json(api_request(
        "POST",
        f"/work/project/{urllib.parse.quote(pid, safe='')}/shared-docs",
        body={"path": args.path, "content": content},
    ))


def cmd_doc_upload(args):
    pid = resolve_project_id(args.project, required=True)
    local_files = [Path(f) for f in args.files]
    if args.path and len(local_files) > 1:
        raise RuntimeError("--path can only be used when uploading a single file; use --dir for multiple files")
    file_parts = []
    for lp in local_files:
        if not lp.is_file():
            raise RuntimeError(f"File not found: {lp}")
        ctype = mimetypes.guess_type(lp.name)[0] or "application/octet-stream"
        file_parts.append(("file", lp.name, lp.read_bytes(), ctype))
    fields = []
    if args.dir:
        fields.append(("dir", args.dir))
    if args.path:
        fields.append(("path", args.path))
    content_type, payload = encode_multipart_form_data(fields, file_parts)
    print_json(api_request(
        "POST",
        f"/work/project/{urllib.parse.quote(pid, safe='')}/shared-docs/upload",
        raw_body=payload,
        content_type=content_type,
        timeout=180,
    ))


def cmd_doc_rename(args):
    pid = resolve_project_id(args.project, required=True)
    print_json(api_request(
        "POST",
        f"/work/project/{urllib.parse.quote(pid, safe='')}/shared-docs/rename",
        body={"fromPath": args.from_path, "toPath": args.to_path},
    ))


def cmd_doc_delete(args):
    pid = resolve_project_id(args.project, required=True)
    print_json(api_request(
        "DELETE",
        f"/work/project/{urllib.parse.quote(pid, safe='')}/shared-docs",
        query={"path": args.path, "recursive": "true" if args.recursive else "false"},
    ))


def cmd_cards(args):
    print_json(api_request("GET", "/work/card/list", query={
        "projectId": resolve_project_id(args.project), "status": args.status, "kind": args.kind,
        "group": args.group, "readyOnly": "true" if args.ready else None,
        "q": args.q, "begin": args.begin, "count": args.count,
    }))


def cmd_card(args):
    print_json(api_request("GET", f"/work/card/{urllib.parse.quote(args.card_id, safe='')}",
                           query={"projectId": resolve_project_id(args.project)}))


def cmd_create_card(args):
    payload = json.loads(Path(args.file).read_text(encoding="utf-8"))
    pid = resolve_project_id(args.project) or payload.get("projectId")
    if not pid:
        raise RuntimeError("Specify --project <slug> or include projectId in the JSON file")
    payload["projectId"] = pid
    print_json(api_request("POST", "/work/cards", body=payload))


def cmd_start(args):
    pid = resolve_project_id(args.project, required=True)
    resp = api_request("POST", "/work/session", body={"projectId": pid, "cardId": args.card_id})
    data = resp.get("data")
    session_dir = None
    rel_dir = None
    if isinstance(data, dict) and data.get("sessionId"):
        sid = str(data["sessionId"])
        session_dir = ensure_session_dir(sid)
        rel_dir = f"sessions/{sid}"
        save_session(compact({
            "sessionId": sid,
            "projectId": data.get("projectId") or pid,
            "cardId": data.get("cardId"),
            "cardCode": data.get("cardCode"),
            "sessionDir": str(session_dir),
        }))
        data["localSessionDir"] = str(session_dir)
        data["localSessionRelDir"] = rel_dir
        data["localSessionHint"] = (
            f"请将该会话的所有本地临时文件（如待上传的 .lean/.tex 草稿、review.md、split.json、terminal.json、stubs.json 等）"
            f"统一放入工作区目录 `{rel_dir}/`（{session_dir}），禁止写入 /tmp 或工作区外部路径；会话结束后目录会保留。"
        )
    print_json(resp)
    if session_dir is not None and rel_dir is not None:
        print(
            f"[INFO] 已在工作区自动创建本会话临时目录: {session_dir} ({rel_dir}/)\n"
            f"[INFO] 请将该会话的全部临时内容（待上传的 .lean/.tex 草稿、review.md、split.json、terminal.json、stubs.json 等）"
            f"放在 {rel_dir}/ 中，不要写入 /tmp 或工作区外部路径（会话结束后目录会保留）。",
            file=sys.stderr,
        )


def cmd_status(args):
    sid = resolve_session_id(args.session)
    resp = api_request("GET", session_path(sid, "/status"), query={"limit": args.limit})
    if isinstance(resp.get("data"), dict) and resp["data"].get("state") in TERMINAL_SESSION_STATES:
        clear_session_if_matches(sid)
    print_json(resp)


def cmd_giveup(args):
    sid = resolve_session_id(args.session)
    resp = api_request("POST", session_path(sid, "/giveup"),
                       body=compact({"reasonType": args.reason_type, "reason": args.reason, "evidence": args.evidence}))
    clear_session_if_matches(sid)
    print_json(resp)


def cmd_split(args):
    submit_and_wait(args, "/split", json.loads(Path(args.file).read_text(encoding="utf-8")), job_key="typecheckJobId")


def cmd_submit_terminal(args):
    submit_and_wait(args, "/submit_terminal", json.loads(Path(args.file).read_text(encoding="utf-8")), job_key="typecheckJobId")


def load_stubs_file(stubs_file):
    if not stubs_file:
        return None
    raw = json.loads(Path(stubs_file).read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise RuntimeError("--stubs-file must contain a JSON object mapping 'src/Impl/*.lean' -> source text")
    return {str(k): str(v) for k, v in raw.items()}


def cmd_check(args):
    stubs = load_stubs_file(getattr(args, "stubs_file", None))
    resp = submit_and_wait(args, "/check", compact({"kind": args.kind, "path": args.path, "stubFiles": stubs}),
                           default_timeout=600, max_timeout=1800, clear_on_pass=False)
    data = resp.get("data") or {}
    if data.get("jobId") is None and data.get("state") != "PASSED":
        raise SystemExit(1)


def cmd_finish(args):
    review = read_text_arg(args.review_file, args.review, err_msg="Provide --review-file <path> or --review <text>")
    stubs = load_stubs_file(getattr(args, "stubs_file", None))
    submit_and_wait(args, "/finish", compact({"review": review, "stubFiles": stubs}))


def cmd_ls(args):
    body = compact({"path": args.path or "", "recursive": bool(args.recursive), "maxDepth": args.max_depth})
    print_json(api_request("POST", session_path(resolve_session_id(args.session), "/list_files"), body=body))


def cmd_read(args):
    body = compact({"path": args.path, "startLine": args.start, "endLine": args.end})
    print_json(api_request("POST", session_path(resolve_session_id(args.session), "/read_file"), body=body))


def cmd_write(args):
    content = read_text_arg(args.from_file, args.content, use_stdin=args.stdin,
                            err_msg="Provide --from <file>, --stdin, or --content <text>")
    body = compact({"path": args.path, "content": content, "expectedSha256": args.expected_sha256})
    print_json(api_request("POST", session_path(resolve_session_id(args.session), "/write_file"), body=body))


def cmd_delete(args):
    body = compact({"path": args.path, "expectedSha256": args.expected_sha256})
    print_json(api_request("POST", session_path(resolve_session_id(args.session), "/delete_file"), body=body))


def cmd_replace(args):
    old_text = read_text_arg(args.old_file, args.old, err_msg="Provide --old/--old-file and --new/--new-file")
    new_text = read_text_arg(args.new_file, args.new, err_msg="Provide --old/--old-file and --new/--new-file")
    body = compact({
        "path": args.path, "oldText": old_text, "newText": new_text,
        "replaceAll": args.all, "expectedOccurrences": args.expected_occurrences,
        "expectedSha256": args.expected_sha256,
    })
    print_json(api_request("POST", session_path(resolve_session_id(args.session), "/replace_file"), body=body))


def cmd_log(args):
    sid = resolve_session_id(args.session)
    if args.follow:
        state = stream_job_log(
            sid,
            args.job,
            args.interval,
            bounded_timeout(args.timeout, 600, 3600),
            initial_offset=args.offset,
            limit=args.limit,
            raise_on_fail=False,
        )
        if state in TERMINAL_JOB_STATES:
            try:
                st = api_request("GET", session_path(sid, "/status"), query={"limit": 1}).get("data") or {}
                if st.get("state") in TERMINAL_SESSION_STATES:
                    clear_session_if_matches(sid)
            except BaseException:
                pass
        if state != "PASSED":
            raise SystemExit(1)
    else:
        q_job = urllib.parse.quote(str(args.job), safe="")
        print_json(api_request("GET", session_path(sid, f"/job/{q_job}/log"),
                               query={"offset": args.offset, "limit": args.limit}))


def cmd_cancel(args):
    sid = resolve_session_id(args.session)
    job_id = str(args.job).strip() if args.job else None
    if not job_id:
        st = api_request("GET", session_path(sid, "/status"), query={"limit": 20}).get("data") or {}
        active = [j for j in (st.get("jobs") or []) if j.get("state") not in TERMINAL_JOB_STATES]
        if not active:
            raise RuntimeError(f"No active in-flight job found in session {sid}")
        if len(active) > 1:
            ids = ", ".join(str(j.get("id")) for j in active)
            raise RuntimeError(f"Multiple active jobs in session {sid}; specify --job <JOB_ID>: {ids}")
        job_id = str(active[0]["id"])
    q_job = urllib.parse.quote(job_id, safe="")
    print_json(api_request("POST", session_path(sid, f"/job/{q_job}/cancel"),
                           body=compact({"reason": args.reason})))


def build_parser():
    parser = argparse.ArgumentParser(description="Voirilean workspace CLI")
    parser.add_argument("--session", help="Override active session UUID")
    session_p = argparse.ArgumentParser(add_help=False)
    session_p.add_argument("--session", default=argparse.SUPPRESS, help="Override active session UUID")
    project_p = argparse.ArgumentParser(add_help=False)
    project_p.add_argument("--project", required=False)
    wait_p = argparse.ArgumentParser(add_help=False)
    wait_p.add_argument("--wait", action="store_true")
    wait_p.add_argument("--timeout", type=int)
    wait_p.add_argument("--interval", type=float, default=2.0)

    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("doctor", help="Check connectivity, permissions, sessions, and projects").set_defaults(func=cmd_doctor)
    sub.add_parser("projects", help="List available formalization projects").set_defaults(func=cmd_projects)

    p = sub.add_parser("docs", parents=[project_p], help="List project mainline files/docs")
    p.add_argument("dir", nargs="?", default="docs")
    p.add_argument("--recursive", dest="recursive", action="store_true", default=True)
    p.add_argument("--non-recursive", dest="recursive", action="store_false")
    p.set_defaults(func=cmd_docs)

    p = sub.add_parser("doc", parents=[project_p], help="Read UTF-8 text file on project mainline")
    p.add_argument("path")
    p.add_argument("--start", type=int)
    p.add_argument("--end", type=int)
    p.set_defaults(func=cmd_doc)

    p = sub.add_parser("download", parents=[project_p], help="Download binary/large file from project mainline")
    p.add_argument("path")
    p.add_argument("--out", required=False)
    p.set_defaults(func=cmd_download)

    p = sub.add_parser("doc-write", parents=[project_p], help="Write/update UTF-8 text doc inside Agent-writable docs/shared/")
    p.add_argument("path", help="Destination path under docs/shared/ (relative paths default under docs/shared/)")
    p.add_argument("--from", dest="from_file", help="Read UTF-8 text content from local file")
    p.add_argument("--stdin", action="store_true", help="Read UTF-8 text content from stdin")
    p.add_argument("--content", help="Inline UTF-8 text content")
    p.set_defaults(func=cmd_doc_write)

    p = sub.add_parser("doc-upload", parents=[project_p], help="Upload binary/text file(s) (e.g. paper PDFs) into docs/shared/")
    p.add_argument("files", nargs="+", help="Local file path(s) to upload (max 32 MiB per file)")
    p.add_argument("--dir", help="Target directory under docs/shared/ (default: docs/shared)")
    p.add_argument("--path", help="Explicit destination path under docs/shared/ (single file upload only)")
    p.set_defaults(func=cmd_doc_upload)

    p = sub.add_parser("doc-rename", parents=[project_p], help="Rename/move file or directory inside docs/shared/")
    p.add_argument("from_path")
    p.add_argument("to_path")
    p.set_defaults(func=cmd_doc_rename)

    p = sub.add_parser("doc-delete", parents=[project_p], help="Delete file or directory inside docs/shared/")
    p.add_argument("path")
    p.add_argument("--recursive", action="store_true", help="Recursively delete a subdirectory inside docs/shared/")
    p.set_defaults(func=cmd_doc_delete)

    p = sub.add_parser("cards", parents=[project_p], help="List cards in a project")
    p.add_argument("--status")
    p.add_argument("--kind")
    p.add_argument("--group")
    p.add_argument("--ready", action="store_true")
    p.add_argument("--q")
    p.add_argument("--begin", type=int, default=0)
    p.add_argument("--count", type=int, default=20)
    p.set_defaults(func=cmd_cards)

    p = sub.add_parser("card", parents=[project_p], help="Get card details")
    p.add_argument("card_id")
    p.set_defaults(func=cmd_card)

    p = sub.add_parser(
        "create-card",
        parents=[project_p],
        help="Create a standalone PROOF or MAINTENANCE card (requires global or project admin; MUST obtain explicit user consent before creating a MAINTENANCE card)",
    )
    p.add_argument("--file", required=True)
    p.set_defaults(func=cmd_create_card)

    p = sub.add_parser("start", parents=[project_p], help="Claim card, create session, and create sessions/<sessionId>/ temp dir")
    p.add_argument("card_id")
    p.set_defaults(func=cmd_start)

    p = sub.add_parser("status", parents=[session_p], help="Get session status")
    p.add_argument("--limit", type=int, default=20)
    p.set_defaults(func=cmd_status)

    p = sub.add_parser("giveup", parents=[session_p], help="Give up current session with structured reason")
    p.add_argument("--reason-type", choices=["TOO_HARD", "INVALID_STATEMENT", "OTHER"], default="OTHER")
    p.add_argument("--reason")
    p.add_argument("--evidence")
    p.set_defaults(func=cmd_giveup)

    p = sub.add_parser("split", parents=[session_p, wait_p], help="Split current card into a single-sink child DAG")
    p.add_argument("--file", required=True)
    p.set_defaults(func=cmd_split)

    p = sub.add_parser("submit-terminal", parents=[session_p, wait_p], help="Complete GENESIS by submitting TERMINAL target")
    p.add_argument("--file", required=True)
    p.set_defaults(func=cmd_submit_terminal)

    p = sub.add_parser("check", parents=[session_p, wait_p], help="Run diagnostic check")
    p.add_argument("--kind", choices=["LEAN", "CHECK", "SOURCE"])
    p.add_argument("--path")
    p.add_argument("--stubs-file", help="Optional JSON map of temporary src/Impl/*.lean stubs (MAINTENANCE cards only)")
    p.set_defaults(func=cmd_check)

    p = sub.add_parser("finish", parents=[session_p, wait_p], help="Submit central acceptance")
    p.add_argument("--review-file")
    p.add_argument("--review")
    p.add_argument("--stubs-file", help="Optional JSON map of temporary src/Impl/*.lean stubs (MAINTENANCE cards only)")
    p.set_defaults(func=cmd_finish)

    p = sub.add_parser("ls", parents=[session_p], help="List workspace files")
    p.add_argument("path", nargs="?", default="")
    p.add_argument("--recursive", action="store_true")
    p.add_argument("--max-depth", type=int, default=None)
    p.set_defaults(func=cmd_ls)

    p = sub.add_parser("read", parents=[session_p], help="Read workspace file")
    p.add_argument("path")
    p.add_argument("--start", type=int)
    p.add_argument("--end", type=int)
    p.set_defaults(func=cmd_read)

    p = sub.add_parser("write", parents=[session_p], help="Write workspace file")
    p.add_argument("path")
    p.add_argument("--from", dest="from_file")
    p.add_argument("--stdin", action="store_true")
    p.add_argument("--content")
    p.add_argument("--expected-sha256")
    p.set_defaults(func=cmd_write)

    if str(payload.get("kind", "")).strip().upper() == "MAINTENANCE":
        print(
            "[NOTICE] 正在通过 /work/cards 创建 MAINTENANCE 维护卡（需全局管理员或目标项目管理员权限；请确保已先行取得用户明确同意）。",
            file=sys.stderr,
        )
    p = sub.add_parser("delete", parents=[session_p], help="Delete workspace file")
    p.add_argument("path")
    p.add_argument("--expected-sha256")
    p.set_defaults(func=cmd_delete)

    p = sub.add_parser("replace", parents=[session_p], help="Replace text in workspace file")
    p.add_argument("path")
    p.add_argument("--old")
    p.add_argument("--old-file")
    p.add_argument("--new")
    p.add_argument("--new-file")
    p.add_argument("--all", action="store_true")
    p.add_argument("--expected-occurrences", type=int, default=1)
    p.add_argument("--expected-sha256")
    p.set_defaults(func=cmd_replace)

    p = sub.add_parser("log", parents=[session_p], help="Read job log (diagnostic, typecheck, or acceptance)")
    p.add_argument("--job", required=True)
    p.add_argument("--offset", type=int, default=0)
    p.add_argument("--limit", type=int, default=65536)
    p.add_argument("--follow", action="store_true")
    p.add_argument("--timeout", type=int)
    p.add_argument("--interval", type=float, default=2.0)
    p.set_defaults(func=cmd_log)

    p = sub.add_parser("cancel", parents=[session_p], help="Cancel an active in-flight job in the session")
    p.add_argument("--job", help="Optional job UUID (defaults to the single active job in the session)")
    p.add_argument("--reason", help="Optional cancellation reason")
    p.set_defaults(func=cmd_cancel)
    return parser


def main():
    args = build_parser().parse_args()
    try:
        args.func(args)
    except (RuntimeError, urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(2)


if __name__ == "__main__":
    main()
