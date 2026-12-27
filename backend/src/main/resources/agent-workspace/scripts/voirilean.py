#!/usr/bin/env python3
"""Zero-dependency CLI client for Voirilean central server /work/** APIs."""

import argparse
import json
import mimetypes
import os
import stat
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile
from pathlib import Path

WORKSPACE_ROOT = Path(__file__).resolve().parents[1]
CREDENTIALS_FILE = WORKSPACE_ROOT / ".voirilean" / "credentials.json"
SESSION_FILE = WORKSPACE_ROOT / ".voirilean" / "session.json"
SESSIONS_DIR = WORKSPACE_ROOT / "sessions"
PROTECTED_ROOT_NAMES = {"sessions", "downloads"}
PROTECTED_EXACT_PATHS = {".voirilean/session.json"}
TERMINAL_JOB_STATES = {"PASSED", "FAILED", "RESOURCE_FAILED", "CANCELLED"}
TERMINAL_SESSION_STATES = {"COMPLETED", "ABORTED"}


def compact(d):
    return {k: v for k, v in d.items() if v is not None}


_CACHED_CREDENTIALS = None


def load_credentials(*, require_version=True):
    global _CACHED_CREDENTIALS
    if require_version and _CACHED_CREDENTIALS is not None:
        return _CACHED_CREDENTIALS
    if not CREDENTIALS_FILE.is_file():
        raise RuntimeError(f"Credentials file not found: {CREDENTIALS_FILE}")
    data = json.loads(CREDENTIALS_FILE.read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise RuntimeError("Invalid credentials.json: expected JSON object")
    server_url = str(data.get("serverUrl", "")).rstrip("/")
    user_uuid = str(data.get("userUuid", "")).strip()
    raw_ws_version = data.get("workspaceVersion")
    workspace_version = None
    if raw_ws_version is not None and not isinstance(raw_ws_version, bool):
        try:
            workspace_version = int(raw_ws_version)
        except (TypeError, ValueError):
            workspace_version = None
    if not server_url or not user_uuid:
        raise RuntimeError("Invalid credentials.json: missing serverUrl or userUuid")
    if require_version:
        if workspace_version is None:
            raise RuntimeError("Invalid credentials.json: missing serverUrl, userUuid, or workspaceVersion")
        _CACHED_CREDENTIALS = (server_url, user_uuid, workspace_version)
    return server_url, user_uuid, workspace_version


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


def project_path(pid, suffix=""):
    return f"/work/project/{urllib.parse.quote(str(pid), safe='')}{suffix}"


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


def atomic_write(target: Path, data_or_writer, *, mode="w", posix_mode=None, prefix=".tmp."):
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=prefix, suffix=".tmp", dir=str(target.parent))
    try:
        kwargs = {"encoding": "utf-8"} if "b" not in mode else {}
        with os.fdopen(fd, mode, **kwargs) as fh:
            result = data_or_writer(fh) if callable(data_or_writer) else fh.write(data_or_writer)
            fh.flush()
            os.fsync(fh.fileno())
        if os.name != "nt" and posix_mode is not None:
            os.chmod(tmp_name, posix_mode)
        for attempt in range(10):
            try:
                os.replace(tmp_name, target)
                return result
            except PermissionError:
                if os.name != "nt" or attempt == 9:
                    raise
                time.sleep(0.05)
    except BaseException:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def save_session(payload):
    text = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
    atomic_write(SESSION_FILE, text, prefix=".session.")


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
    if exc.code == 426:
        print(
            "[HINT] 工作区版本与服务端不一致，请运行 bash scripts/vl.sh update（Windows：.\\scripts\\vl.ps1 update）自动更新工作区。",
            file=sys.stderr,
        )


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


def unwrap_data(resp):
    data = resp["data"] if isinstance(resp, dict) and "data" in resp and "code" in resp else resp
    if isinstance(data, dict) and data.get("warning"):
        print(f"[WARNING] {data['warning']}", file=sys.stderr)
    return data


def emit_json(payload, *, pretty=False):
    print(json.dumps(payload, ensure_ascii=False, **({"indent": 2} if pretty else {"separators": (",", ":")})))


def print_data(resp, *, pretty=False):
    emit_json(unwrap_data(resp), pretty=pretty)


def format_file_read(data):
    start = int(data.get("startLine") or 1)
    sha = data.get("sha256") or ""
    flags = "".join(f", {k}" for k in ("owned", "truncated") if data.get(k))
    print(f"# {data.get('path', '')} (lines {start}-{data.get('endLine') or start}/{data.get('totalLines') or 0}, "
          f"{data.get('size') or 0}B{f', sha256={sha}' if sha else ''}{flags})")
    content = data.get("content") or ""
    print("\n".join(f"{i}: {ln}" for i, ln in enumerate(content.split("\n"), start=start)) if content else "(empty)")


def format_entries(entries, *, header=None):
    if header:
        print(header)
    if not entries:
        print("(empty)")
        return
    for e in entries:
        tag = "D" if str(e.get("type") or "FILE").upper() == "DIRECTORY" else "F"
        sz = f" ({e.get('size', 0)}B)" if tag == "F" else ""
        print(f"{tag} {e.get('path') or e.get('name') or ''}{sz}{' [owned]' if e.get('owned') else ''}")


def format_projects(data):
    items = data.get("projects") if isinstance(data, dict) else data
    if not items:
        print("(no projects)")
        return
    for p in items:
        print(f"{p.get('id', '')} [{p.get('status', '')}] root={p.get('moduleRoot', '')} "
              f"cards={p.get('completedCards', 0)}/{p.get('totalCards', 0)} "
              f"workers={p.get('readyWorkers', 0)} tc={p.get('leanToolchain', '')} | {p.get('title', '')}")
        goal = " ".join(str(p.get("goal") or "").split())
        if goal:
            print(f"  goal: {goal[:200]}{'…' if len(goal) > 200 else ''}")
        if p.get("dependencies"):
            print("  deps: " + ", ".join(f"{d.get('dependsOnProjectId')}@{d.get('pinnedLeanRevisionSeq')}" for d in p["dependencies"]))


def summarize_job_log(text, rel_log_path, tail_lines=40):
    lines = text.splitlines()
    if not lines:
        return ""
    if len(lines) <= tail_lines:
        return text if text.endswith("\n") else text + "\n"
    return (f"... ({len(lines) - tail_lines} earlier lines omitted; full log: {rel_log_path}, pass --full-log for all) ...\n"
            + "\n".join(lines[-tail_lines:]) + "\n")


def bounded_timeout(requested, default_val, max_val):
    t = default_val if requested is None else int(requested)
    if t <= 0:
        raise RuntimeError("--timeout must be > 0")
    if t > max_val:
        print(f"[INFO] Clamping --timeout {t}s to maximum allowed {max_val}s.", file=sys.stderr)
        return max_val
    return t


def open_job_log_archive(sid, job_id, append=False):
    safe_jid = "".join(c if c.isalnum() or c in "_.-" else "_" for c in str(job_id).strip()) or "job"
    rel = f"sessions/{sid}/job-{safe_jid}.log"
    try:
        return (ensure_session_dir(sid) / f"job-{safe_jid}.log").open("a" if append else "w", encoding="utf-8"), rel
    except Exception:
        return None, rel


def stream_job_log(sid, job_id, interval, max_timeout, *, initial_offset=0, limit=65536, output_stream=None, raise_on_fail=True, full_log=False):
    if interval <= 0:
        raise RuntimeError("--interval must be > 0")
    out = output_stream or sys.stdout
    log_path = session_path(sid, f"/job/{urllib.parse.quote(str(job_id), safe='')}/log")
    offset, queued_since, warned_queued, net_errors, last_status = max(0, int(initial_offset)), None, False, 0, None
    chunk_limit, deadline, chunks = max(1, int(limit)), time.monotonic() + max_timeout, []
    log_fh, rel_log_path = open_job_log_archive(sid, job_id, append=(offset > 0))
    try:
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
                if log_fh is not None:
                    log_fh.write(content)
                    log_fh.flush()
                if full_log:
                    out.write(content)
                    out.flush()
                else:
                    chunks.append(content)
            offset, state, phase = int(data.get("nextOffset", offset)), str(data.get("state") or ""), str(data.get("phase") or "")

            if not full_log and (state, phase) != last_status and (state or phase):
                last_status = (state, phase)
                print(f"[job {str(job_id)[:8]}] state={state}{f' phase={phase}' if phase else ''}", file=sys.stderr)

            if state == "QUEUED":
                queued_since = queued_since or time.monotonic()
                if not warned_queued and time.monotonic() - queued_since > 30:
                    print(f"[WARNING] job {job_id} has been QUEUED for >30s (check online workers / runtime provisioning).", file=sys.stderr)
                    warned_queued = True
            else:
                queued_since = None

            if bool(data.get("eof")) or (state in TERMINAL_JOB_STATES and not content):
                if not full_log and chunks:
                    out.write(summarize_job_log("".join(chunks), rel_log_path))
                    out.flush()
                print(f"\n[job {job_id}] finished with state={state} | log: {rel_log_path}", file=sys.stderr)
                if raise_on_fail and state != "PASSED":
                    raise SystemExit(1)
                return state

            if time.monotonic() >= deadline:
                if not full_log and chunks:
                    out.write(summarize_job_log("".join(chunks), rel_log_path))
                    out.flush()
                print(
                    f"\n[TIMEOUT] Timed out after {max_timeout}s waiting for job {job_id} (last state={state}) | log: {rel_log_path}. "
                    f"Backend job remains queued/running; resume with: bash scripts/vl.sh log --session {sid} --job {job_id} --follow "
                    f"or cancel with: bash scripts/vl.sh cancel --session {sid} --job {job_id}",
                    file=sys.stderr,
                )
                raise SystemExit(124)

            time.sleep(min(0.2 if content else interval, max(0.2, deadline - time.monotonic())))
    finally:
        if log_fh is not None:
            log_fh.close()


def submit_and_wait(args, suffix, body, *, job_key="jobId", default_timeout=1200, max_timeout=3600, clear_on_pass=True):
    sid = resolve_session_id(args.session)
    resp = api_request("POST", session_path(sid, suffix), body=body)
    data = unwrap_data(resp)
    emit_json(data, pretty=args.json)
    job_id = data.get(job_key) if isinstance(data, dict) else None
    if args.wait and job_id:
        stream_job_log(sid, job_id, args.interval, bounded_timeout(args.timeout, default_timeout, max_timeout),
                       output_stream=sys.stderr, full_log=bool(getattr(args, "full_log", False)))
        if clear_on_pass:
            clear_session_if_matches(sid)
    return resp


def validate_zip_rel_path(raw_name: str) -> str:
    if not raw_name or "\x00" in raw_name or "\\" in raw_name or raw_name.startswith("/"):
        raise RuntimeError(f"Unsafe path in workspace ZIP: {raw_name!r}")
    parts = raw_name.split("/")
    if any(p in ("", ".", "..") or ":" in p for p in parts):
        raise RuntimeError(f"Unsafe path segment in workspace ZIP: {raw_name!r}")
    rel = "/".join(parts)
    ws_root = WORKSPACE_ROOT.resolve()
    cur = ws_root
    for part in parts[:-1]:
        cur = cur / part
        if cur.is_symlink():
            raise RuntimeError(f"Refusing to traverse symlink directory in workspace: {cur}")
    target = (ws_root / rel).resolve()
    try:
        target.relative_to(ws_root)
    except ValueError as exc:
        raise RuntimeError(f"Workspace ZIP entry escapes workspace root: {raw_name!r}") from exc
    return rel


def is_protected_workspace_path(rel: str) -> bool:
    if rel in PROTECTED_EXACT_PATHS:
        return True
    first = rel.split("/", 1)[0]
    return first in PROTECTED_ROOT_NAMES


def desired_posix_mode(rel: str) -> int:
    if rel in ("scripts/vl.sh", "scripts/voirilean.py") or (rel.startswith("scripts/") and rel.endswith(".sh")):
        return 0o755
    if rel.startswith(".voirilean/"):
        return 0o600
    return 0o644


def cmd_update(args):
    global _CACHED_CREDENTIALS
    server_url, user_uuid, old_version = load_credentials(require_version=False)
    timeout = bounded_timeout(args.timeout, 120, 600)
    url = server_url + "/work/workspace.zip"
    req = urllib.request.Request(
        url,
        headers={
            "X-User-UUID": user_uuid,
            "Accept": "application/zip, application/json",
        },
        method="GET",
    )

    CREDENTIALS_FILE.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_zip_name = tempfile.mkstemp(prefix=".workspace-update-", suffix=".zip", dir=str(CREDENTIALS_FILE.parent))
    tmp_zip = Path(tmp_zip_name)
    try:
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                expected_len_raw = resp.headers.get("Content-Length")
                expected_len = int(expected_len_raw.strip()) if expected_len_raw and expected_len_raw.strip().isdigit() else None
                downloaded = 0
                with os.fdopen(fd, "wb") as fh:
                    fd = -1
                    while chunk := resp.read(65536):
                        fh.write(chunk)
                        downloaded += len(chunk)
                    fh.flush()
                    os.fsync(fh.fileno())
                if expected_len is not None and downloaded != expected_len:
                    raise RuntimeError(
                        f"Downloaded workspace ZIP size mismatch: expected {expected_len} bytes, got {downloaded} bytes"
                    )
        except urllib.error.HTTPError as exc:
            print_http_error(exc)
            raise SystemExit(1)
        finally:
            if fd >= 0:
                try:
                    os.close(fd)
                except OSError:
                    pass

        entries = {}
        with zipfile.ZipFile(tmp_zip, "r") as zf:
            for info in zf.infolist():
                if stat.S_ISLNK(info.external_attr >> 16):
                    raise RuntimeError(f"Refusing symlink entry in workspace ZIP: {info.filename!r}")
                if info.is_dir():
                    continue
                rel = validate_zip_rel_path(info.filename)
                if rel in entries:
                    raise RuntimeError(f"Duplicate entry in workspace ZIP: {rel}")
                if is_protected_workspace_path(rel):
                    raise RuntimeError(f"Workspace ZIP attempted to overwrite protected path: {rel}")
                entries[rel] = zf.read(info.filename)

        for required in (".voirilean/credentials.json", "scripts/voirilean.py", "scripts/vl.sh", "scripts/vl.ps1"):
            if required not in entries or not entries[required]:
                raise RuntimeError(f"Incomplete workspace ZIP: missing required file {required}")

        try:
            new_creds_data = json.loads(entries[".voirilean/credentials.json"].decode("utf-8"))
        except Exception as exc:
            raise RuntimeError(f"Invalid .voirilean/credentials.json in workspace ZIP: {exc}") from exc
        if not isinstance(new_creds_data, dict):
            raise RuntimeError("Invalid .voirilean/credentials.json in workspace ZIP: expected JSON object")
        new_server_url = str(new_creds_data.get("serverUrl", "")).rstrip("/")
        new_user_uuid = str(new_creds_data.get("userUuid", "")).strip()
        raw_new_ver = new_creds_data.get("workspaceVersion")
        if not new_server_url or not new_user_uuid or raw_new_ver is None or isinstance(raw_new_ver, bool):
            raise RuntimeError("Invalid .voirilean/credentials.json in workspace ZIP: missing serverUrl, userUuid, or workspaceVersion")
        try:
            new_version = int(raw_new_ver)
        except (TypeError, ValueError) as exc:
            raise RuntimeError(f"Invalid workspaceVersion in workspace ZIP: {raw_new_ver!r}") from exc

        template_entries = {k: v for k, v in entries.items() if not k.startswith(".voirilean/")}
        updated_files = []
        unchanged_count = 0
        for rel in sorted(template_entries.keys()):
            payload = template_entries[rel]
            dest = WORKSPACE_ROOT / rel
            if dest.is_symlink():
                raise RuntimeError(f"Refusing to overwrite symlink file in workspace: {dest}")
            mode = desired_posix_mode(rel)
            if dest.is_file() and dest.read_bytes() == payload:
                if os.name != "nt":
                    try:
                        if stat.S_IMODE(dest.stat().st_mode) != mode:
                            os.chmod(dest, mode)
                    except OSError:
                        pass
                unchanged_count += 1
            else:
                atomic_write(dest, payload, mode="wb", posix_mode=mode, prefix=".upd.")
                updated_files.append(rel)

        atomic_write(CREDENTIALS_FILE, entries[".voirilean/credentials.json"], mode="wb", posix_mode=0o600, prefix=".creds.")
        _CACHED_CREDENTIALS = None

        changed = bool(updated_files or old_version != new_version)
        emit_json({
            "ok": True,
            "serverUrl": new_server_url,
            "oldWorkspaceVersion": old_version,
            "newWorkspaceVersion": new_version,
            "changed": changed,
            "updatedFiles": updated_files,
            "unchangedCount": unchanged_count,
            "preserved": ["sessions/", "downloads/", ".voirilean/session.json"],
        }, pretty=args.json)
        ver_label = f"v{old_version} -> v{new_version}" if old_version != new_version else f"v{new_version}"
        print(
            f"[INFO] Workspace {'updated' if changed else 'already up to date'} ({ver_label}): "
            f"{len(updated_files)} updated, {unchanged_count} unchanged; "
            f"local sessions/, downloads/, .voirilean/session.json preserved.",
            file=sys.stderr,
        )
    finally:
        try:
            tmp_zip.unlink(missing_ok=True)
        except OSError:
            pass


def cmd_doctor(args):
    server_url, user_uuid, workspace_version = load_credentials()
    me = api_request("GET", "/work/me", query={"allProjects": "true" if args.all else None, "includeSessions": "true" if args.sessions else None})
    account = unwrap_data(me)
    local_sess = load_session_data()
    emit_json({
        "ok": True, "workspaceRoot": str(WORKSPACE_ROOT), "sessionsDir": str(SESSIONS_DIR),
        "serverUrl": server_url, "workspaceVersion": workspace_version, "userUuidPrefix": user_uuid[:8] + "...",
        "localSession": {k: local_sess.get(k) for k in ("sessionId", "projectId", "cardCode", "sessionDir")} if local_sess else None,
        "account": compact(account) if isinstance(account, dict) else {},
    }, pretty=args.json)


def passthrough(method, path_fn, *, query_fn=None, body_fn=None, formatter=None):
    def _handler(args):
        resp = api_request(
            method,
            path_fn(args),
            query=query_fn(args) if query_fn else None,
            body=body_fn(args) if body_fn else None,
        )
        data = unwrap_data(resp)
        if formatter is not None and not args.json:
            formatter(data)
        else:
            emit_json(data, pretty=args.json)
    return _handler


def project_passthrough(method, suffix_fn, *, query_fn=None, body_fn=None, formatter=None):
    return passthrough(
        method,
        lambda a: project_path(resolve_project_id(a.project, required=True), suffix_fn(a) if callable(suffix_fn) else suffix_fn),
        query_fn=query_fn,
        body_fn=body_fn,
        formatter=formatter,
    )


def session_passthrough(method, suffix, *, body_fn, formatter=None):
    return passthrough(
        method,
        lambda a: session_path(resolve_session_id(a.session), suffix),
        body_fn=body_fn,
        formatter=formatter,
    )


def cmd_download(args):
    pid = resolve_project_id(args.project, required=True)
    remote_path = str(args.path).lstrip("/")
    if args.out:
        out_path = Path(args.out).resolve()
    else:
        rel_safe = Path(*[p for p in Path(remote_path).parts if p not in ("", ".", "..")])
        out_path = (WORKSPACE_ROOT / "downloads" / pid / rel_safe).resolve()

    with open_request("GET", project_path(pid, "/doc/download"),
                      query={"path": remote_path}, accept=None, timeout=120) as resp:
        def write_stream(fh):
            total = 0
            while chunk := resp.read(65536):
                fh.write(chunk)
                total += len(chunk)
            return total

        total_bytes = atomic_write(out_path, write_stream, mode="wb", prefix=".dl.")
    emit_json({"ok": True, "projectId": pid, "remotePath": remote_path,
               "localPath": str(out_path), "bytes": total_bytes}, pretty=args.json)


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
    print_data(api_request(
        "POST",
        project_path(pid, "/shared-docs/upload"),
        raw_body=payload,
        content_type=content_type,
        timeout=180,
    ), pretty=args.json)


def cmd_create_card(args):
    payload = json.loads(Path(args.file).read_text(encoding="utf-8"))
    pid = resolve_project_id(args.project) or payload.get("projectId")
    if not pid:
        raise RuntimeError("Specify --project <slug> or include projectId in the JSON file")
    payload["projectId"] = pid
    if str(payload.get("kind", "")).strip().upper() == "MAINTENANCE":
        print(
            "[NOTICE] 正在通过 /work/cards 创建 MAINTENANCE 维护卡（需全局管理员或目标项目管理员权限；请确保已先行取得用户明确同意）。",
            file=sys.stderr,
        )
    print_data(api_request("POST", "/work/cards", body=payload), pretty=args.json)


def cmd_start(args):
    pid = resolve_project_id(args.project, required=True)
    resp = api_request("POST", "/work/session", body={"projectId": pid, "cardId": args.card_id})
    data = unwrap_data(resp)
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
    emit_json(data, pretty=args.json)
    if rel_dir is not None:
        print(f"[INFO] Session dir: {rel_dir}/ (put all local temp files here; never use /tmp)", file=sys.stderr)


def cmd_status(args):
    sid = resolve_session_id(args.session)
    resp = api_request("GET", session_path(sid, "/status"), query={"limit": args.limit})
    data = unwrap_data(resp)
    if isinstance(data, dict) and data.get("state") in TERMINAL_SESSION_STATES:
        clear_session_if_matches(sid)
    emit_json(data, pretty=args.json)


def cmd_giveup(args):
    sid = resolve_session_id(args.session)
    resp = api_request("POST", session_path(sid, "/giveup"),
                       body=compact({"reasonType": args.reason_type, "reason": args.reason, "evidence": args.evidence}))
    clear_session_if_matches(sid)
    print_data(resp, pretty=args.json)


def load_stubs_file(stubs_file):
    if not stubs_file:
        return None
    raw = json.loads(Path(stubs_file).read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise RuntimeError("--stubs-file must contain a JSON object mapping 'src/<ModuleRoot>/Impl/*.lean' -> source text")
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


def cmd_refute(args):
    code = read_text_arg(args.file, args.code, err_msg="Provide --file <refute.lean> or --code <lean>")
    stubs = load_stubs_file(getattr(args, "stubs_file", None))
    submit_and_wait(args, "/refute", compact({"refutationCode": code, "summary": args.summary, "stubFiles": stubs}))


def cmd_log(args):
    sid = resolve_session_id(args.session)
    if args.follow:
        state = stream_job_log(sid, args.job, args.interval, bounded_timeout(args.timeout, 600, 3600),
                               initial_offset=args.offset, limit=args.limit, raise_on_fail=False, full_log=bool(args.full_log))
        if state in TERMINAL_JOB_STATES:
            try:
                if (api_request("GET", session_path(sid, "/status"), query={"limit": 1}).get("data") or {}).get("state") in TERMINAL_SESSION_STATES:
                    clear_session_if_matches(sid)
            except BaseException:
                pass
        if state != "PASSED":
            raise SystemExit(1)
        return
    data = unwrap_data(api_request("GET", session_path(sid, f"/job/{urllib.parse.quote(str(args.job), safe='')}/log"),
                                   query={"offset": args.offset, "limit": args.limit}))
    if args.json:
        emit_json(data, pretty=True)
        return
    phase = data.get("phase") or ""
    print(f"# job {data.get('jobId', args.job)} state={data.get('state', '')}{f' phase={phase}' if phase else ''} "
          f"offset={data.get('offset', 0)}..{data.get('nextOffset', 0)} eof={bool(data.get('eof'))}")
    content = data.get("content") or ""
    if content:
        sys.stdout.write(content if content.endswith("\n") else content + "\n")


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
    print_data(api_request("POST", session_path(sid, f"/job/{q_job}/cancel"),
                           body=compact({"reason": args.reason})), pretty=args.json)


def build_parser():
    parser = argparse.ArgumentParser(description="Voirilean workspace CLI")
    parser.add_argument("--session", help="Override active session UUID")
    parser.add_argument("--json", action="store_true", default=False, help="Output pretty unwrapped JSON")
    json_p = argparse.ArgumentParser(add_help=False)
    json_p.add_argument("--json", action="store_true", default=argparse.SUPPRESS, help="Output pretty unwrapped JSON")
    session_p = argparse.ArgumentParser(add_help=False)
    session_p.add_argument("--session", default=argparse.SUPPRESS, help="Override active session UUID")
    project_p = argparse.ArgumentParser(add_help=False)
    project_p.add_argument("--project", required=False)
    wait_p = argparse.ArgumentParser(add_help=False)
    wait_p.add_argument("--wait", action="store_true")
    wait_p.add_argument("--full-log", dest="full_log", action="store_true", help="Stream full job log instead of bounded summary")
    wait_p.add_argument("--timeout", type=int)
    wait_p.add_argument("--interval", type=float, default=2.0)

    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("doctor", parents=[json_p], help="Check connectivity, permissions, and active projects")
    p.add_argument("--all", action="store_true", help="Include COMPLETED and ARCHIVED projects")
    p.add_argument("--sessions", action="store_true", help="Expand activeSessions list for troubleshooting")
    p.set_defaults(func=cmd_doctor)

    p = sub.add_parser(
        "update",
        parents=[json_p],
        help="Self-update workspace scripts/skills/docs/credentials from central server (preserves sessions/, downloads/, and active session.json)",
    )
    p.add_argument("--timeout", type=int, help="Download timeout in seconds (default: 120, max: 600)")
    p.set_defaults(func=cmd_update)

    sub.add_parser("projects", parents=[json_p], help="List available formalization projects").set_defaults(
        func=passthrough("GET", lambda _: "/work/projects", formatter=format_projects)
    )

    p = sub.add_parser("docs", parents=[json_p, project_p], help="List project mainline files/docs")
    p.add_argument("dir", nargs="?", default="docs")
    p.add_argument("--recursive", dest="recursive", action="store_true", default=True)
    p.add_argument("--non-recursive", dest="recursive", action="store_false")
    p.set_defaults(func=project_passthrough(
        "GET", "/docs",
        query_fn=lambda a: {"dir": "" if a.dir in (".", "/", None) else a.dir, "recursive": "true" if a.recursive else "false"},
        formatter=lambda d: format_entries(d if isinstance(d, list) else []),
    ))

    p = sub.add_parser("doc", parents=[json_p, project_p], help="Read UTF-8 text file on project mainline")
    p.add_argument("path")
    p.add_argument("--start", type=int)
    p.add_argument("--end", type=int)
    p.set_defaults(func=project_passthrough(
        "GET", "/doc",
        query_fn=lambda a: {"path": a.path, "startLine": a.start, "endLine": a.end},
        formatter=format_file_read,
    ))

    p = sub.add_parser("download", parents=[json_p, project_p], help="Download binary/large file from project mainline")
    p.add_argument("path")
    p.add_argument("--out", required=False)
    p.set_defaults(func=cmd_download)

    p = sub.add_parser("doc-write", parents=[json_p, project_p], help="Write/update UTF-8 text doc inside Agent-writable docs/shared/")
    p.add_argument("path", help="Destination path under docs/shared/ (relative paths default under docs/shared/)")
    p.add_argument("--from", dest="from_file", help="Read UTF-8 text content from local file")
    p.add_argument("--stdin", action="store_true", help="Read UTF-8 text content from stdin")
    p.add_argument("--content", help="Inline UTF-8 text content")
    p.set_defaults(func=project_passthrough(
        "POST", "/shared-docs",
        body_fn=lambda a: {
            "path": a.path,
            "content": read_text_arg(a.from_file, a.content, use_stdin=a.stdin,
                                     err_msg="Provide --from <file>, --stdin, or --content <text>"),
        },
    ))

    p = sub.add_parser("doc-upload", parents=[json_p, project_p], help="Upload binary/text file(s) (e.g. paper PDFs) into docs/shared/")
    p.add_argument("files", nargs="+", help="Local file path(s) to upload (max 32 MiB per file)")
    p.add_argument("--dir", help="Target directory under docs/shared/ (default: docs/shared)")
    p.add_argument("--path", help="Explicit destination path under docs/shared/ (single file upload only)")
    p.set_defaults(func=cmd_doc_upload)

    p = sub.add_parser("doc-rename", parents=[json_p, project_p], help="Rename/move file or directory inside docs/shared/")
    p.add_argument("from_path")
    p.add_argument("to_path")
    p.set_defaults(func=project_passthrough(
        "POST", "/shared-docs/rename",
        body_fn=lambda a: {"fromPath": a.from_path, "toPath": a.to_path},
    ))

    p = sub.add_parser("doc-delete", parents=[json_p, project_p], help="Delete file or directory inside docs/shared/")
    p.add_argument("path")
    p.add_argument("--recursive", action="store_true", help="Recursively delete a subdirectory inside docs/shared/")
    p.set_defaults(func=project_passthrough(
        "DELETE", "/shared-docs",
        query_fn=lambda a: {"path": a.path, "recursive": "true" if a.recursive else "false"},
    ))

    p = sub.add_parser("deps", parents=[json_p, project_p], help="List project direct/transitive dependencies, dependents, and dependency requests")
    p.set_defaults(func=project_passthrough("GET", "/dependencies"))

    p = sub.add_parser("request-dep", parents=[json_p, project_p, session_p], help="Submit an inter-project dependency change request (ADD/UPGRADE/REMOVE) for admin approval")
    p.add_argument("--action", choices=["ADD", "UPGRADE", "REMOVE"], required=True)
    p.add_argument("--upstream", required=True, help="Upstream project slug (dependsOnProjectId)")
    p.add_argument("--rev", type=int, help="Optional pinned upstream Lean revision seq (defaults to latest)")
    p.add_argument("--reason", required=True, help="Justification (>=10 chars)")
    p.add_argument("--card", help="Optional related cardCode")
    p.set_defaults(func=project_passthrough(
        "POST", "/dependency-requests",
        body_fn=lambda a: compact({
            "action": str(a.action).upper(),
            "dependsOnProjectId": a.upstream,
            "targetLeanRevisionSeq": a.rev,
            "reason": a.reason,
            "sessionId": a.session or None,
            "cardCode": a.card,
        }),
    ))

    p = sub.add_parser("cancel-dep-request", parents=[json_p, project_p], help="Cancel a PENDING dependency request")
    p.add_argument("request_id", help="Dependency request UUID")
    p.set_defaults(func=project_passthrough(
        "DELETE",
        lambda a: f"/dependency-requests/{urllib.parse.quote(str(a.request_id), safe='')}",
    ))

    p = sub.add_parser("search", parents=[json_p, project_p], help="Search Lean declarations across this project and all pinned upstream dependencies")
    p.add_argument("query", help="Declaration name or signature substring")
    p.add_argument("--limit", type=int, default=60)
    p.set_defaults(func=project_passthrough("GET", "/search", query_fn=lambda a: {"q": a.query, "limit": a.limit}))

    p = sub.add_parser("cards", parents=[json_p, project_p], help="List cards in a project")
    p.add_argument("--status")
    p.add_argument("--kind")
    p.add_argument("--group")
    p.add_argument("--ready", action="store_true")
    p.add_argument("--q")
    p.add_argument("--begin", type=int, default=0)
    p.add_argument("--count", type=int, default=20)
    p.set_defaults(func=passthrough(
        "GET", lambda _: "/work/card/list",
        query_fn=lambda a: {
            "projectId": resolve_project_id(a.project), "status": a.status, "kind": a.kind,
            "group": a.group, "readyOnly": "true" if a.ready else None,
            "q": a.q, "begin": a.begin, "count": a.count,
        },
    ))

    p = sub.add_parser("card", parents=[json_p, project_p], help="Get card details")
    p.add_argument("card_id")
    p.set_defaults(func=passthrough(
        "GET", lambda a: f"/work/card/{urllib.parse.quote(a.card_id, safe='')}",
        query_fn=lambda a: {"projectId": resolve_project_id(a.project)},
    ))

    p = sub.add_parser(
        "create-card",
        parents=[json_p, project_p],
        help="Create a standalone PROOF or MAINTENANCE card (requires global or project admin; MUST obtain explicit user consent before creating a MAINTENANCE card)",
    )
    p.add_argument("--file", required=True)
    p.set_defaults(func=cmd_create_card)

    p = sub.add_parser("start", parents=[json_p, project_p], help="Claim card, create session, and create sessions/<sessionId>/ temp dir")
    p.add_argument("card_id")
    p.set_defaults(func=cmd_start)

    p = sub.add_parser("status", parents=[json_p, session_p], help="Get session status")
    p.add_argument("--limit", type=int, default=20)
    p.set_defaults(func=cmd_status)

    p = sub.add_parser("giveup", parents=[json_p, session_p], help="Give up current session with structured reason")
    p.add_argument("--reason-type", choices=["TOO_HARD", "INVALID_STATEMENT", "OTHER"], default="OTHER")
    p.add_argument("--reason")
    p.add_argument("--evidence")
    p.set_defaults(func=cmd_giveup)

    p = sub.add_parser("split", parents=[json_p, session_p, wait_p], help="Split current card into a single-sink child DAG")
    p.add_argument("--file", required=True)
    p.set_defaults(func=lambda a: submit_and_wait(a, "/split", json.loads(Path(a.file).read_text(encoding="utf-8")), job_key="typecheckJobId"))

    p = sub.add_parser("submit-terminal", parents=[json_p, session_p, wait_p], help="Complete GENESIS by submitting TERMINAL target")
    p.add_argument("--file", required=True)
    p.set_defaults(func=lambda a: submit_and_wait(a, "/submit_terminal", json.loads(Path(a.file).read_text(encoding="utf-8")), job_key="typecheckJobId"))

    p = sub.add_parser("check", parents=[json_p, session_p, wait_p], help="Run diagnostic check")
    p.add_argument("--kind", choices=["LEAN", "CHECK", "SOURCE"])
    p.add_argument("--path")
    p.add_argument("--stubs-file", help="Optional JSON map of temporary src/<ModuleRoot>/Impl/*.lean stubs (MAINTENANCE cards only)")
    p.set_defaults(func=cmd_check)

    p = sub.add_parser("finish", parents=[json_p, session_p, wait_p], help="Submit central acceptance")
    p.add_argument("--review-file")
    p.add_argument("--review")
    p.add_argument("--stubs-file", help="Optional JSON map of temporary src/<ModuleRoot>/Impl/*.lean stubs (MAINTENANCE cards only)")
    p.set_defaults(func=cmd_finish)

    p = sub.add_parser("refute", parents=[json_p, session_p, wait_p], help="Submit Lean 4 machine refutation (Target -> False) when experimentalFeatures is enabled")
    p.add_argument("--file", help="Path to Lean file proving ¬ Target (no sorry, no import Targets)")
    p.add_argument("--code", help="Inline Lean refutation source")
    p.add_argument("--summary", default="", help="Brief summary of the counterexample or missing hypothesis")
    p.add_argument("--stubs-file", help="Optional JSON map of temporary src/<ModuleRoot>/Impl/*.lean stubs to elaborate Targets.<Code>")
    p.set_defaults(func=cmd_refute)

    p = sub.add_parser("ls", parents=[json_p, session_p], help="List workspace files")
    p.add_argument("path", nargs="?", default="")
    p.add_argument("--recursive", action="store_true")
    p.add_argument("--max-depth", type=int, default=None)
    p.set_defaults(func=session_passthrough(
        "POST", "/list_files",
        body_fn=lambda a: compact({"path": a.path or "", "recursive": bool(a.recursive), "maxDepth": a.max_depth}),
        formatter=lambda d: format_entries(
            d.get("entries") or [],
            header=f"# {d.get('path') or '.'} ({len(d.get('entries') or [])} entries{', truncated' if d.get('truncated') else ''})",
        ),
    ))

    p = sub.add_parser("read", parents=[json_p, session_p], help="Read workspace file")
    p.add_argument("path")
    p.add_argument("--start", type=int)
    p.add_argument("--end", type=int)
    p.set_defaults(func=session_passthrough(
        "POST", "/read_file",
        body_fn=lambda a: compact({"path": a.path, "startLine": a.start, "endLine": a.end}),
        formatter=format_file_read,
    ))

    p = sub.add_parser("write", parents=[json_p, session_p], help="Write workspace file")
    p.add_argument("path")
    p.add_argument("--from", dest="from_file")
    p.add_argument("--stdin", action="store_true")
    p.add_argument("--content")
    p.add_argument("--expected-sha256")
    p.set_defaults(func=session_passthrough(
        "POST", "/write_file",
        body_fn=lambda a: compact({
            "path": a.path,
            "content": read_text_arg(a.from_file, a.content, use_stdin=a.stdin,
                                     err_msg="Provide --from <file>, --stdin, or --content <text>"),
            "expectedSha256": a.expected_sha256,
        }),
    ))

    p = sub.add_parser("delete", parents=[json_p, session_p], help="Delete workspace file")
    p.add_argument("path")
    p.add_argument("--expected-sha256")
    p.set_defaults(func=session_passthrough(
        "POST", "/delete_file",
        body_fn=lambda a: compact({"path": a.path, "expectedSha256": a.expected_sha256}),
    ))

    p = sub.add_parser("replace", parents=[json_p, session_p], help="Replace text in workspace file")
    p.add_argument("path")
    p.add_argument("--old")
    p.add_argument("--old-file")
    p.add_argument("--new")
    p.add_argument("--new-file")
    p.add_argument("--all", action="store_true")
    p.add_argument("--expected-occurrences", type=int, default=1)
    p.add_argument("--expected-sha256")
    p.set_defaults(func=session_passthrough(
        "POST", "/replace_file",
        body_fn=lambda a: compact({
            "path": a.path,
            "oldText": read_text_arg(a.old_file, a.old, err_msg="Provide --old/--old-file and --new/--new-file"),
            "newText": read_text_arg(a.new_file, a.new, err_msg="Provide --old/--old-file and --new/--new-file"),
            "replaceAll": a.all,
            "expectedOccurrences": a.expected_occurrences,
            "expectedSha256": a.expected_sha256,
        }),
    ))

    p = sub.add_parser("log", parents=[json_p, session_p], help="Read job log (diagnostic, typecheck, or acceptance)")
    p.add_argument("--job", required=True)
    p.add_argument("--offset", type=int, default=0)
    p.add_argument("--limit", type=int, default=65536)
    p.add_argument("--follow", action="store_true")
    p.add_argument("--full-log", dest="full_log", action="store_true", help="Stream full job log instead of bounded summary when --follow")
    p.add_argument("--timeout", type=int)
    p.add_argument("--interval", type=float, default=2.0)
    p.set_defaults(func=cmd_log)

    p = sub.add_parser("cancel", parents=[json_p, session_p], help="Cancel an active in-flight job in the session")
    p.add_argument("--job", help="Optional job UUID (defaults to the single active job in the session)")
    p.add_argument("--reason", help="Optional cancellation reason")
    p.set_defaults(func=cmd_cancel)
    return parser


def main():
    args = build_parser().parse_args()
    try:
        args.func(args)
    except (RuntimeError, urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError, zipfile.BadZipFile) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(2)


if __name__ == "__main__":
    main()
