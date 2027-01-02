#!/usr/bin/env python3
"""
Voirilean isolated end-to-end test suite (T1 ~ T19).
All state, databases, toolchains, workspaces, and logs stay strictly inside Voirilean/test/.
"""

from __future__ import annotations

import io
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

# Ensure local 127.0.0.1 traffic never routes through host desktop proxies
urllib.request.install_opener(urllib.request.build_opener(urllib.request.ProxyHandler({})))

SCRIPT_DIR = Path(__file__).resolve().parent
TEST_DIR = SCRIPT_DIR.parent
REPO_DIR = TEST_DIR.parent
JAR_PATH = REPO_DIR / "backend" / "build" / "libs" / "voirilean.jar"
FRONTEND_DIST = REPO_DIR / "frontend" / "dist"
SAMPLE_DIR = TEST_DIR / "sample-lean-project"
LOGS_DIR = TEST_DIR / "logs"

CENTRAL_PORT = 18080
BASE_URL = f"http://127.0.0.1:{CENTRAL_PORT}"
PG_URL = "jdbc:postgresql://127.0.0.1:15432/voirilean"
PG_USER = "voirilean"
PG_PASS = "voirilean_test_pw"
JWT_SECRET = "voirilean-isolated-test-jwt-secret-key-2026-0123456789"
TOOLCHAIN_NAME = "leanprover/lean4:v4.16.0"


def find_toolchain_bin() -> Path:
    os_name = platform.system()
    arch = platform.machine().lower()
    if os_name == "Darwin" and arch in ("arm64", "aarch64"):
        name = "lean-4.16.0-darwin_aarch64"
    elif os_name == "Darwin":
        name = "lean-4.16.0-darwin"
    elif os_name == "Linux" and arch in ("aarch64", "arm64"):
        name = "lean-4.16.0-linux_aarch64"
    else:
        name = "lean-4.16.0-linux"
    p = TEST_DIR / "toolchain" / name / "bin"
    if not (p / "lean").is_file() or not (p / "lake").is_file():
        raise RuntimeError(f"Isolated Lean toolchain not found at {p}. Run test/scripts/setup_env.sh first.")
    return p


TOOLCHAIN_BIN = find_toolchain_bin()
REPORT = {"startedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "groups": {}, "failures": []}
PROCS: list[tuple[str, subprocess.Popen, Path]] = []


def record(group: str, name: str, ok: bool, detail: str = ""):
    g = REPORT["groups"].setdefault(group, [])
    g.append({"name": name, "ok": ok, "detail": detail})
    tag = "PASS" if ok else "FAIL"
    print(f"[{tag}] {group} :: {name}" + (f" ({detail})" if detail else ""), flush=True)
    if not ok:
        REPORT["failures"].append(f"{group}::{name}: {detail}")
        raise AssertionError(f"{group}::{name} failed: {detail}")


def assert_eq(a, b, msg=""):
    if a != b:
        raise AssertionError(f"{msg} (expected={b!r}, actual={a!r})")


def assert_true(cond, msg=""):
    if not cond:
        raise AssertionError(msg or "Assertion failed")


_UNSET = object()


def http_req(
    method: str,
    path: str,
    *,
    token: str | None = None,
    user_uuid: str | None = None,
    workspace_version: int | None | object = _UNSET,
    body: dict | None = None,
    headers: dict[str, str] | None = None,
    expect_statuses: tuple[int, ...] = (200,),
    raw_bytes: bool = False,
):
    url = BASE_URL + path
    hdrs = dict(headers or {})
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    if user_uuid:
        hdrs["X-User-UUID"] = user_uuid
    if workspace_version is _UNSET:
        if user_uuid and path.startswith("/work/") and path != "/work/workspace.zip":
            hdrs["X-Voirilean-Workspace-Version"] = "1"
    elif workspace_version is not None:
        hdrs["X-Voirilean-Workspace-Version"] = str(workspace_version)
    raw = None
    if body is not None:
        hdrs["Content-Type"] = "application/json; charset=utf-8"
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=raw, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            status = resp.status
            resp_hdrs = {k.lower(): v for k, v in resp.headers.items()}
            data = resp.read()
    except urllib.error.HTTPError as exc:
        status = exc.code
        resp_hdrs = {k.lower(): v for k, v in exc.headers.items()}
        data = exc.read()
    if status not in expect_statuses:
        body_str = data.decode("utf-8", errors="replace")
        raise AssertionError(f"HTTP {method} {path} returned {status}, expected {expect_statuses}: {body_str}")
    if raw_bytes:
        return status, resp_hdrs, data
    text = data.decode("utf-8", errors="replace")
    parsed = json.loads(text) if text.strip() else None
    return status, resp_hdrs, parsed


def run_jar_sync(args: list[str], env_extra: dict[str, str] | None = None, expect_ok: bool = True) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env.pop("ELAN_HOME", None)
    env["NO_PROXY"] = "127.0.0.1,localhost"
    env["no_proxy"] = "127.0.0.1,localhost"
    if args and args[0].lower() == "worker":
        env["VOIRILEAN_WORKER_LAUNCHER"] = "1"
    if env_extra:
        for k, v in env_extra.items():
            if v == "":
                env.pop(k, None)
            else:
                env[k] = v
    proc = subprocess.run(
        [
            "java",
            "-Djava.net.useSystemProxies=false",
            "-DsocksNonProxyHosts=localhost|127.0.0.1",
            "-jar",
            str(JAR_PATH),
            *args,
        ],
        cwd=str(TEST_DIR),
        env=env,
        capture_output=True,
        text=True,
        timeout=90,
    )
    if expect_ok and proc.returncode != 0:
        raise AssertionError(f"java -jar {' '.join(args)} failed (rc={proc.returncode}):\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}")
    return proc


def start_daemon(name: str, args: list[str], wait_url: str | None = None) -> subprocess.Popen:
    LOGS_DIR.mkdir(parents=True, exist_ok=True)
    log_path = LOGS_DIR / f"{name}.log"
    pid_path = LOGS_DIR / f"{name}.pid"
    log_f = log_path.open("a", encoding="utf-8")
    env = os.environ.copy()
    env.pop("ELAN_HOME", None)
    env["NO_PROXY"] = "127.0.0.1,localhost"
    env["no_proxy"] = "127.0.0.1,localhost"
    env["TERM"] = "dumb"
    if args and args[0].lower() == "worker":
        env["VOIRILEAN_WORKER_LAUNCHER"] = "1"
    proc = subprocess.Popen(
        [
            "java",
            "-Djava.net.useSystemProxies=false",
            "-DsocksNonProxyHosts=localhost|127.0.0.1",
            "-jar",
            str(JAR_PATH),
            *args,
        ],
        cwd=str(TEST_DIR),
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=log_f,
        stderr=subprocess.STDOUT,
        text=True,
    )
    pid_path.write_text(str(proc.pid), encoding="utf-8")
    PROCS.append((name, proc, pid_path))

    if wait_url:
        deadline = time.time() + 45
        last_err = None
        while time.time() < deadline:
            if proc.poll() is not None:
                tail = log_path.read_text(encoding="utf-8", errors="replace")[-3000:]
                raise AssertionError(f"Daemon {name} exited prematurely with {proc.returncode}:\n{tail}")
            try:
                with urllib.request.urlopen(wait_url, timeout=2) as r:
                    if r.status < 500:
                        return proc
            except Exception as exc:
                last_err = exc
            time.sleep(0.5)
        tail = log_path.read_text(encoding="utf-8", errors="replace")[-3000:]
        raise AssertionError(f"Daemon {name} did not become ready ({last_err}):\n{tail}")
    return proc


def stop_daemon(name: str):
    remaining = []
    for pname, proc, pid_path in PROCS:
        if pname == name:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=5)
            if pid_path.exists():
                pid_path.unlink()
        else:
            remaining.append((pname, proc, pid_path))
    PROCS[:] = remaining


def stop_all_daemons():
    for name, _, _ in list(reversed(PROCS)):
        stop_daemon(name)


def clean_runtime_dirs():
    for d in ["central", "worker-diag", "worker-accept", "worker-unready", "downloaded-workspace", "logs"]:
        target = TEST_DIR / d
        if target.exists():
            shutil.rmtree(target)
    LOGS_DIR.mkdir(parents=True, exist_ok=True)


def reset_postgres_schema():
    res = subprocess.run(
        [
            "docker", "compose", "-f", str(TEST_DIR / "docker-compose.yml"),
            "exec", "-T", "postgres",
            "psql", "-U", PG_USER, "-d", "voirilean",
            "-c", "DROP SCHEMA public CASCADE; CREATE SCHEMA public;",
        ],
        capture_output=True,
        text=True,
        timeout=30,
    )
    if res.returncode != 0:
        raise AssertionError(f"Failed resetting test postgres schema: {res.stderr}")


def psql_query(sql: str) -> str:
    res = subprocess.run(
        [
            "docker", "compose", "-f", str(TEST_DIR / "docker-compose.yml"),
            "exec", "-T", "postgres", "psql", "-U", PG_USER, "-d", "voirilean", "-Atc",
            sql,
        ],
        capture_output=True, text=True, timeout=15,
    )
    if res.returncode != 0:
        raise AssertionError(f"psql query failed: {sql}\n{res.stderr}")
    return res.stdout.strip()


def replace_in_file(path: Path, replacements: list[tuple[str, str]]):
    text = path.read_text(encoding="utf-8")
    for old, new in replacements:
        assert_true(old in text, f"Expected snippet {old!r} not found in {path}")
        text = text.replace(old, new, 1)
    path.write_text(text, encoding="utf-8")


def replace_regex_in_file(path: Path, replacements: list[tuple[str, str]]):
    text = path.read_text(encoding="utf-8")
    for pattern, repl in replacements:
        new_text, count = re.subn(pattern, repl, text, count=1, flags=re.MULTILINE)
        assert_true(count == 1, f"Expected regex {pattern!r} not found in {path}")
        text = new_text
    path.write_text(text, encoding="utf-8")


def run_vl(ws_dir: Path, cmd_args: list[str], expect_ok: bool = True, timeout: int = 120) -> tuple[int, dict | str, str]:
    env = os.environ.copy()
    env.pop("ELAN_HOME", None)
    env["NO_PROXY"] = "127.0.0.1,localhost"
    env["no_proxy"] = "127.0.0.1,localhost"
    proc = subprocess.run(
        ["bash", str(ws_dir / "scripts" / "vl.sh"), *cmd_args],
        cwd=str(ws_dir),
        env=env,
        capture_output=True,
        text=True,
        timeout=timeout,
    )
    if expect_ok and proc.returncode != 0:
        raise AssertionError(f"vl.sh {' '.join(cmd_args)} failed (rc={proc.returncode}):\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}")
    parsed = proc.stdout
    try:
        parsed = json.loads(proc.stdout)
    except Exception:
        pass
    return proc.returncode, parsed, proc.stderr


def wait_for(desc: str, fn, timeout_sec: float = 60.0, interval: float = 0.5):
    deadline = time.time() + timeout_sec
    last_exc = None
    while time.time() < deadline:
        try:
            res = fn()
            if res:
                return res
        except Exception as exc:
            last_exc = exc
        time.sleep(interval)
    raise AssertionError(f"Timed out waiting for {desc} (last={last_exc})")


def wait_job(sid: str, uuid: str, job_id: str, timeout_sec: float = 90.0):
    def done():
        _, _, st = http_req("GET", f"/work/session/{sid}/status", user_uuid=uuid)
        for j in st["data"]["jobs"]:
            if j["id"] == job_id and j["state"] in ("PASSED", "FAILED", "RESOURCE_FAILED", "CANCELLED"):
                return st["data"], j
        return None
    return wait_for(f"job {job_id}", done, timeout_sec=timeout_sec, interval=0.5)


def setup_worker_dir(name: str, owner_token: str, offline_enabled: bool = True):
    wdir = TEST_DIR / name
    wdata = wdir / "data"
    wdir.mkdir(parents=True, exist_ok=True)
    cfg_path = wdir / "worker.yaml"
    _, _, zip_bytes = http_req(
        "GET",
        f"/api/user/worker-bundle.zip?platform=jar-only&nodeName={urllib.parse.quote(name)}",
        token=owner_token,
        raw_bytes=True,
    )
    with zipfile.ZipFile(io.BytesIO(zip_bytes), "r") as zf:
        cfg_path.write_bytes(zf.read("worker.yaml"))
    if offline_enabled:
        tc_dir = str(TOOLCHAIN_BIN.parent)
        offline_block = (
            "  offlineLocalToolchains:\n"
            f'    "{TOOLCHAIN_NAME}":\n'
            f'      toolchainDir: "{tc_dir}"\n'
            f'      lakePath: "{TOOLCHAIN_BIN / "lake"}"\n'
            f'      leanPath: "{TOOLCHAIN_BIN / "lean"}"'
        )
        replace_regex_in_file(cfg_path, [(r"^  offlineLocalToolchains:\s*\{\}", offline_block)])
    else:
        replace_regex_in_file(cfg_path, [(r"^(\s*autoProvision:\s*)true\b", r"\g<1>false")])
    return wdir, wdata


def configure_central_and_t1():
    central_dir = TEST_DIR / "central"
    central_data = central_dir / "data"

    # 0. Strict Java 17 gate
    with tempfile.TemporaryDirectory(dir=LOGS_DIR) as td:
        gate_java = Path(td) / "JavaVersionGateCheck.java"
        gate_java.write_text(
            'public class JavaVersionGateCheck {\n'
            '    public static void main(String[] args) {\n'
            '        System.setProperty("java.specification.version", "21");\n'
            '        dev.voirilyn.voirilean.VoirileanKt.main(args);\n'
            '    }\n'
            '}\n',
            encoding="utf-8",
        )
        bad_java = subprocess.run(
            ["java", "-cp", str(JAR_PATH), str(gate_java), "center", f"-workDir={central_dir}"],
            capture_output=True, text=True, timeout=15,
        )
    assert_eq(bad_java.returncode, 1)
    assert_true("requires Java 17" in (bad_java.stdout + bad_java.stderr))
    assert_true(not (central_dir / "central.yaml").exists())
    record("T1", "non_java17_rejected", True)

    # 0b. Missing or invalid mode
    for bad_args in ([], ["unknown", f"-workDir={central_dir}"]):
        bad_mode = subprocess.run(["java", "-jar", str(JAR_PATH), *bad_args], capture_output=True, text=True, timeout=15)
        assert_eq(bad_mode.returncode, 1)
        combined = bad_mode.stdout + bad_mode.stderr
        assert_true("Usage:" in combined and "center" in combined and "worker" in combined)
    record("T1", "missing_mode_rejected", True)

    # 0c. Worker mode without VOIRILEAN_WORKER_LAUNCHER=1 must be rejected
    bare_worker = run_jar_sync(
        ["worker", f"-workDir={TEST_DIR / 'worker-bare-rejected'}"],
        env_extra={"VOIRILEAN_WORKER_LAUNCHER": ""},
        expect_ok=False,
    )
    assert_eq(bare_worker.returncode, 1)
    assert_true("VOIRILEAN_WORKER_LAUNCHER" in (bare_worker.stdout + bare_worker.stderr))
    record("T1", "bare_worker_without_launcher_rejected", True)

    # 1. Central first-run single-file config init (central.yaml)
    run_jar_sync(["center", f"-workDir={central_dir}", f"-dataDir={central_data}"])
    central_yaml = central_dir / "central.yaml"
    assert_true(central_yaml.is_file(), "central.yaml must be generated")
    cy_txt = central_yaml.read_text(encoding="utf-8")
    for section in ["ktor:", "database:", "system:", "auth:", "sessions:", "jobs:", "files:", "localExecutor:", "runtime:", "logger:"]:
        assert_true(section in cy_txt, f"central.yaml missing section {section}")
    for k in ["enabled: true", "allowDiagnostic: true", "allowTypecheck: true", "allowAcceptance: true", "preferRemoteForDiagnostic: true"]:
        assert_true(k in cy_txt, f"central.yaml localExecutor must default {k}")
    record("T1", "first_run_central_config_generation", True)

    # Create tiny local synthetic OpenJDK 17 JRE fixtures inside test/logs/ so E2E is fast & offline-deterministic
    fake_jre_dir = LOGS_DIR / "fake-jres"
    fake_jre_dir.mkdir(parents=True, exist_ok=True)
    fake_linux_jre = fake_jre_dir / "openjdk17-linux-x64.tar.gz"
    with tarfile.open(fake_linux_jre, "w:gz") as tf:
        java_bytes = b"#!/bin/sh\necho openjdk17\n"
        ti = tarfile.TarInfo("jdk-17.0.15+6-jre/bin/java")
        ti.size = len(java_bytes)
        ti.mode = 0o755
        tf.addfile(ti, io.BytesIO(java_bytes))
        rel_bytes = b'IMPLEMENTOR="Eclipse Adoptium"\nJAVA_VERSION="17.0.15"\n'
        ti_rel = tarfile.TarInfo("jdk-17.0.15+6-jre/release")
        ti_rel.size = len(rel_bytes)
        ti_rel.mode = 0o644
        tf.addfile(ti_rel, io.BytesIO(rel_bytes))

    fake_win_jre = fake_jre_dir / "openjdk17-windows-x64.zip"
    with zipfile.ZipFile(fake_win_jre, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("jdk-17.0.15+6-jre/bin/java.exe", b"MZ-fake-java17-exe")
        zf.writestr("jdk-17.0.15+6-jre/release", b'IMPLEMENTOR="Eclipse Adoptium"\nJAVA_VERSION="17.0.15"\n')

    local_jre_block = (
        "    localJreOverrides:\n"
        f'      "linux-x64": "{fake_linux_jre}"\n'
        f'      "windows-x64": "{fake_win_jre}"'
    )

    tc_dir = str(TOOLCHAIN_BIN.parent)
    offline_block = (
        "  offlineLocalToolchains:\n"
        f'    "{TOOLCHAIN_NAME}":\n'
        f'      toolchainDir: "{tc_dir}"\n'
        f'      lakePath: "{TOOLCHAIN_BIN / "lake"}"\n'
        f'      leanPath: "{TOOLCHAIN_BIN / "lean"}"'
    )
    # 1b. Start lightweight local mock SMTP server for email verification codes in E2E
    mock_smtp_port, mock_smtp_codes = start_mock_smtp_server()
    globals()["MOCK_SMTP_CODES"] = mock_smtp_codes

    replace_regex_in_file(central_yaml, [
        (r"^(\s*port:\s*)8080\b", rf"\g<1>{CENTRAL_PORT}"),
        (r'^(\s*secret:\s*)["\']?["\']?\s*$', rf'\g<1>"{JWT_SECRET}"'),
        (r'^(\s*password:\s*)["\']?CHANGE_ME["\']?', rf'\g<1>"{PG_PASS}"'),
        (r'^(\s*url:\s*)["\']?jdbc:postgresql://127\.0\.0\.1:5432/voirilean["\']?', rf'\g<1>"{PG_URL}"'),
        (r'^(\s*frontendDir:\s*)["\']?\.\./frontend/dist["\']?', rf'\g<1>"{FRONTEND_DIST}"'),
        (r'^(\s*publicBaseUrl:\s*)["\']?http://127\.0\.0\.1:8080["\']?', rf'\g<1>"{BASE_URL}"'),
        (r"^(\s*autoDownloadJreOnStartup:\s*)true\b", r"\g<1>false"),
        (r"^    localJreOverrides:\s*\{\}", local_jre_block),
        (r'^(\s*inviteCode:\s*)["\']?CHANGE_ME_INVITE["\']?', r'\g<1>"TEST_INVITE_2026"'),
        (r'(?ms)(^mail:\n.*?^\s*host:\s*)""', r'\g<1>"127.0.0.1"'),
        (r'(?ms)(^mail:\n.*?^\s*port:\s*)465\b', rf'\g<1>{mock_smtp_port}'),
        (r'(?ms)(^mail:\n.*?^\s*security:\s*)["\']?SSL["\']?', r'\g<1>"NONE"'),
        (r'(?ms)(^mail:\n.*?^\s*fromAddress:\s*)""', r'\g<1>"noreply@test.local"'),
        (r"^(\s*inactivityTimeoutSeconds:\s*)7200\b", r"\g<1>12"),
        (r"^(\s*sweepIntervalSeconds:\s*)30\b", r"\g<1>2"),
        (r"^  offlineLocalToolchains:\s*\{\}", offline_block),
    ])

    # 2. Worker single-file config init (worker.yaml only, default isolationMode=AUTO)
    w_diag = TEST_DIR / "worker-diag"
    run_jar_sync(["worker", f"-workDir={w_diag}", f"-dataDir={w_diag / 'data'}"])
    assert_true((w_diag / "worker.yaml").is_file(), "worker.yaml must be generated")
    assert_true("isolationMode: \"AUTO\"" in (w_diag / "worker.yaml").read_text(encoding="utf-8") or "isolationMode: AUTO" in (w_diag / "worker.yaml").read_text(encoding="utf-8"), "Default worker.yaml isolationMode must be AUTO")
    record("T1", "first_run_worker_config_generation", True)

    # 3. DB schema check: exact 17 tables + partial indexes
    run_jar_sync(["center", f"-workDir={central_dir}", f"-dataDir={central_data}", "-migrate=true"])
    tables = set(psql_query("SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY tablename;").splitlines())
    expected_tables = {
        "users", "email_verification_codes", "projects", "project_admins",
        "project_revision_snapshots", "project_dependencies", "project_dependency_requests",
        "cards", "card_splits", "card_feedbacks",
        "worker_nodes", "sessions", "session_files", "jobs", "project_manifests",
        "user_llm_profiles", "agent_runs",
    }
    assert_eq(tables, expected_tables, f"Unexpected DB tables: {tables}")
    idx_check = psql_query("SELECT indexname FROM pg_indexes WHERE schemaname='public' AND indexname='ux_sessions_active_card';")
    assert_eq(idx_check, "ux_sessions_active_card")
    dep_idx_check = psql_query("SELECT indexname FROM pg_indexes WHERE schemaname='public' AND indexname='ux_dep_requests_pending';")
    assert_eq(dep_idx_check, "ux_dep_requests_pending")
    user_cols = set(psql_query("SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name='users';").splitlines())
    assert_true("can_create_project" in user_cols, f"users table must contain can_create_project: {user_cols}")
    record("T1", "migrate_creates_14_tables_and_partial_indexes", True)

    # 4. Bootstrap admin & start Central
    run_jar_sync(
        ["center", f"-workDir={central_dir}", f"-dataDir={central_data}", "-bootstrapAdmin=admin"],
        env_extra={"VOIRILEAN_ADMIN_PASSWORD": "AdminPassword123!"},
    )
    start_daemon(
        "central",
        ["center", f"-workDir={central_dir}", f"-dataDir={central_data}", "-debug=true"],
        wait_url=f"{BASE_URL}/api/auth/config",
    )
    record("T1", "central_startup_and_empty_projects", True)


def start_mock_smtp_server():
    import email as py_email, socket as py_socket, threading as py_threading
    codes: dict[str, str] = {}
    srv = py_socket.socket(py_socket.AF_INET, py_socket.SOCK_STREAM)
    srv.setsockopt(py_socket.SOL_SOCKET, py_socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(16)

    def handle(conn):
        with conn:
            f, rcpts, data, in_data = conn.makefile("rwb", buffering=0), [], [], False
            f.write(b"220 localhost MockSMTP\r\n")
            for raw in f:
                line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
                if in_data:
                    if line == ".":
                        in_data = False
                        parsed = py_email.message_from_string("\n".join(data))
                        plain = next((p.get_payload(decode=True).decode("utf-8", "replace") for p in parsed.walk() if p.get_content_type() == "text/plain" and p.get_payload(decode=True)), "\n".join(data))
                        m = re.search(r"\b(\d{6})\b", plain)
                        if m:
                            for r in rcpts: codes[r.lower()] = m.group(1)
                        data.clear(); f.write(b"250 OK\r\n")
                    else: data.append(line)
                    continue
                up = line.upper()
                if up.startswith(("EHLO", "HELO")): f.write(b"250-localhost\r\n250 SIZE 10485760\r\n")
                elif up.startswith("RCPT TO:"):
                    m_addr = re.search(r"<([^>]+)>", line)
                    rcpts.append((m_addr.group(1) if m_addr else line.split(":", 1)[1]).strip()); f.write(b"250 OK\r\n")
                elif up == "DATA": in_data = True; f.write(b"354 End data with <CR><LF>.<CR><LF>\r\n")
                elif up == "QUIT": f.write(b"221 Bye\r\n"); break
                else: f.write(b"250 OK\r\n")

    def loop():
        while True:
            try: py_threading.Thread(target=handle, args=(srv.accept()[0],), daemon=True).start()
            except OSError: break

    py_threading.Thread(target=loop, daemon=True).start()
    return srv.getsockname()[1], codes


def test_t2_auth_and_workspace_zip():
    _, _, cfg = http_req("GET", "/api/auth/config")
    assert_eq(cfg["data"]["inviteCodeRequired"], True)

    http_req("POST", "/api/auth/register", body={"username": "alice", "password": "Password123!", "email": "alice@test.local", "emailCode": "000000", "inviteCode": "WRONG"}, expect_statuses=(403,))

    http_req("POST", "/api/auth/email/send-code", body={"email": "alice@test.local", "purpose": "REGISTER", "inviteCode": "TEST_INVITE_2026"}, expect_statuses=(200,))
    alice_code = globals()["MOCK_SMTP_CODES"]["alice@test.local"]
    _, _, reg_alice = http_req("POST", "/api/auth/register", body={
        "username": "alice", "password": "Password123!", "displayName": "Alice", "email": "alice@test.local", "emailCode": alice_code, "inviteCode": "TEST_INVITE_2026"
    }, expect_statuses=(201,))
    alice_tok = reg_alice["data"]["token"]
    alice_uuid = reg_alice["data"]["user"]["workUuid"]
    assert_eq(reg_alice["data"]["user"]["canCreateProject"], False)

    http_req("POST", "/api/auth/email/send-code", body={"email": "bob@test.local", "purpose": "REGISTER", "inviteCode": "TEST_INVITE_2026"}, expect_statuses=(200,))
    bob_code = globals()["MOCK_SMTP_CODES"]["bob@test.local"]
    _, _, reg_bob = http_req("POST", "/api/auth/register", body={
        "username": "bob", "password": "Password123!", "displayName": "Bob", "email": "bob@test.local", "emailCode": bob_code, "inviteCode": "TEST_INVITE_2026"
    }, expect_statuses=(201,))
    bob_tok = reg_bob["data"]["token"]
    bob_uuid = reg_bob["data"]["user"]["workUuid"]

    # Email login works interchangeably with username login
    http_req("POST", "/api/auth/login", body={"username": "alice@test.local", "password": "Password123!"}, expect_statuses=(200,))

    _, _, adm = http_req("POST", "/api/auth/login", body={"username": "admin", "password": "AdminPassword123!"})
    admin_tok = adm["data"]["token"]
    admin_uuid = adm["data"]["user"]["workUuid"]
    admin_id = adm["data"]["user"]["id"]
    assert_eq(adm["data"]["user"]["canCreateProject"], True)
    record("T2", "auth_register_login_and_capabilities", True)

    # Workspace ZIP extraction (moved to /work/workspace.zip under auth-agent, exempt from CheckWorkspaceVersion)
    http_req("GET", "/api/user/workspace.zip", token=alice_tok, expect_statuses=(404,))
    http_req("GET", "/work/workspace.zip", token=alice_tok, expect_statuses=(401,))
    http_req("GET", "/work/workspace.zip", user_uuid="00000000-0000-0000-0000-000000000000", expect_statuses=(401,))
    http_req("GET", "/work/me", user_uuid=alice_uuid, workspace_version=None, expect_statuses=(426,))
    http_req("GET", "/work/workspace.zip", user_uuid=alice_uuid, workspace_version=999, raw_bytes=True, expect_statuses=(200,))
    _, _, zip_bytes = http_req("GET", "/work/workspace.zip", user_uuid=alice_uuid, raw_bytes=True)
    ws_dir = TEST_DIR / "downloaded-workspace"
    ws_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(suffix=".zip", delete=False) as tf:
        tf.write(zip_bytes)
        tmp_zip = Path(tf.name)
    try:
        with zipfile.ZipFile(tmp_zip, "r") as zf:
            names = set(zf.namelist())
            assert_true({
                "AGENTS.md",
                "CLAUDE.md",
                "GEMINI.md",
                "README.md",
                ".gitignore",
                "scripts/voirilean.py",
                "scripts/vl.sh",
                "scripts/vl.ps1",
                ".voirilean/credentials.json",
                "skills/voirilean-workflow/SKILL.md",
                "skills/genesis-formalization/SKILL.md",
                "skills/card-splitting-dag/SKILL.md",
                "skills/lean-proof-and-notes/SKILL.md",
                "templates/submit-terminal.example.json",
                "templates/split.example.json",
                "templates/create-card.example.json",
                "templates/create-maintenance-card.example.json",
            }.issubset(names), f"Missing expected workspace files in zip: {names}")
            zf.extractall(ws_dir)
    finally:
        tmp_zip.unlink(missing_ok=True)
    os.chmod(ws_dir / "scripts" / "vl.sh", 0o755)
    os.chmod(ws_dir / "scripts" / "voirilean.py", 0o755)
    gitignore_txt = (ws_dir / ".gitignore").read_text(encoding="utf-8")
    assert_true("sessions/" in gitignore_txt, f"Workspace .gitignore must ignore sessions/: {gitignore_txt}")
    _, doc_out, _ = run_vl(ws_dir, ["doctor"])
    assert_eq(doc_out["ok"], True)
    assert_eq(doc_out["account"]["username"], "alice")
    assert_true("activeSessionsCount" in doc_out["account"], f"doctor account missing activeSessionsCount: {doc_out['account']}")
    assert_true("activeSessions" not in doc_out["account"], f"default doctor must omit activeSessions list: {doc_out['account']}")
    assert_true(all("codeStats" not in p and "buildCache" not in p for p in doc_out["account"]["projects"]), f"doctor projects must be slim AgentProjectBrief: {doc_out['account']['projects']}")
    assert_eq(Path(doc_out["sessionsDir"]).resolve(), (ws_dir / "sessions").resolve())

    # Simulate stale workspaceVersion (426 on /work/**) and verify `vl.sh update` recovers via UUID while preserving local state
    creds_path = ws_dir / ".voirilean" / "credentials.json"
    creds_obj = json.loads(creds_path.read_text(encoding="utf-8"))
    creds_obj["workspaceVersion"] = 999
    creds_path.write_text(json.dumps(creds_obj, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    keep_session_file = ws_dir / "sessions" / "keep-me" / "draft.lean"
    keep_session_file.parent.mkdir(parents=True, exist_ok=True)
    keep_session_file.write_text("-- keep local draft\n", encoding="utf-8")
    keep_download_file = ws_dir / "downloads" / "demo" / "keep.pdf"
    keep_download_file.parent.mkdir(parents=True, exist_ok=True)
    keep_download_file.write_bytes(b"%PDF-1.4-KEEP")

    rc_426, _, err_426 = run_vl(ws_dir, ["doctor"], expect_ok=False)
    assert_true(rc_426 != 0 and ("426" in err_426 or "vl.sh update" in err_426), f"Expected 426 mismatch on doctor, got rc={rc_426} stderr={err_426}")
    _, upd_out, _ = run_vl(ws_dir, ["update"])
    assert_eq(upd_out["ok"], True)
    assert_eq(upd_out["oldWorkspaceVersion"], 999)
    assert_eq(upd_out["newWorkspaceVersion"], 1)
    assert_eq(upd_out["changed"], True)
    assert_eq(keep_session_file.read_text(encoding="utf-8"), "-- keep local draft\n")
    assert_eq(keep_download_file.read_bytes(), b"%PDF-1.4-KEEP")
    shutil.rmtree(ws_dir / "sessions" / "keep-me", ignore_errors=True)
    shutil.rmtree(ws_dir / "downloads" / "demo", ignore_errors=True)

    _, doc_out_after, _ = run_vl(ws_dir, ["doctor"])
    assert_eq(doc_out_after["ok"], True)
    assert_eq(doc_out_after["account"]["username"], "alice")
    record("T2", "workspace_zip_extracted_and_usable", True)

    # Worker bundle status & per-OS ZIP download verification
    def bundle_ready():
        _, _, st = http_req("GET", "/api/user/worker-bundle/status", token=alice_tok)
        d = st["data"]
        pmap = {p["id"]: p for p in d["platforms"]}
        if pmap.get("linux-x64", {}).get("status") == "READY" and pmap.get("windows-x64", {}).get("status") == "READY":
            return d
        return None

    bstat = wait_for("worker bundle local JRE overrides ready", bundle_ready, timeout_sec=15.0, interval=0.3)
    assert_eq(bstat["enabled"], True)
    assert_eq(bstat["jarAvailable"], True)
    assert_eq(bstat["serverUrl"], f"ws://127.0.0.1:{CENTRAL_PORT}/ws/worker")

    # 1) linux-x64 bundle: must have voirilean.jar, worker.yaml, start.sh (+x), jre/bin/java (+x), NO start.ps1/start.cmd
    _, lin_hdrs, lin_zip_bytes = http_req("GET", "/api/user/worker-bundle.zip?platform=linux-x64&nodeName=alice-lin", token=alice_tok, raw_bytes=True)
    assert_true(int(lin_hdrs.get("x-estimated-content-length", "0")) > 0, f"worker-bundle.zip missing X-Estimated-Content-Length header: {lin_hdrs}")
    with zipfile.ZipFile(io.BytesIO(lin_zip_bytes), "r") as zf:
        lnames = set(zf.namelist())
        assert_true({"voirilean.jar", "worker.yaml", "start.sh", "README.txt", "jre/bin/java"}.issubset(lnames), f"linux bundle missing files: {lnames}")
        assert_true("start.ps1" not in lnames and "start.cmd" not in lnames, f"linux bundle must not contain win scripts: {lnames}")
        sh_mode = (zf.getinfo("start.sh").external_attr >> 16) & 0o777
        java_mode = (zf.getinfo("jre/bin/java").external_attr >> 16) & 0o777
        assert_true((sh_mode & 0o111) != 0, f"start.sh not executable: {oct(sh_mode)}")
        assert_true((java_mode & 0o111) != 0, f"jre/bin/java not executable: {oct(java_mode)}")
        wy = zf.read("worker.yaml").decode("utf-8")
        assert_true(f"ws://127.0.0.1:{CENTRAL_PORT}/ws/worker" in wy, f"worker.yaml wrong serverUrl: {wy}")
        assert_true("token:" in wy and "vlw_" in wy, f"worker.yaml missing independent worker token: {wy}")
        assert_true(alice_uuid not in wy and "userUuid:" not in wy and "nodeName:" not in wy, f"worker.yaml must not contain userUuid/nodeName: {wy}")

    # Re-downloading bundle with same nodeName must reuse the exact same worker token
    _, _, lin_zip_bytes2 = http_req("GET", "/api/user/worker-bundle.zip?platform=jar-only&nodeName=alice-lin", token=alice_tok, raw_bytes=True)
    with zipfile.ZipFile(io.BytesIO(lin_zip_bytes2), "r") as zf:
        assert_eq(zf.read("worker.yaml").decode("utf-8"), wy, "re-downloading bundle for existing nodeName must reuse auth token")

    # 2) windows-x64 bundle: must have start.ps1 (UTF-8 BOM) + start.cmd + jre/bin/java.exe, NO start.sh
    _, _, win_zip_bytes = http_req("GET", "/api/user/worker-bundle.zip?platform=windows-x64&nodeName=alice-win", token=alice_tok, raw_bytes=True)
    with zipfile.ZipFile(io.BytesIO(win_zip_bytes), "r") as zf:
        wnames = set(zf.namelist())
        assert_true({"voirilean.jar", "worker.yaml", "start.ps1", "start.cmd", "README.txt", "jre/bin/java.exe"}.issubset(wnames), f"win bundle missing files: {wnames}")
        assert_true("start.sh" not in wnames, f"win bundle must not contain start.sh: {wnames}")
        assert_true(zf.read("start.ps1").startswith(b"\xef\xbb\xbf"), "start.ps1 must start with UTF-8 BOM")

    # 3) jar-only bundle: all 3 scripts, no jre/
    _, _, jar_zip_bytes = http_req("GET", "/api/user/worker-bundle.zip?platform=jar-only&nodeName=alice-jar", token=alice_tok, raw_bytes=True)
    with zipfile.ZipFile(io.BytesIO(jar_zip_bytes), "r") as zf:
        jnames = set(zf.namelist())
        assert_true({"voirilean.jar", "worker.yaml", "start.sh", "start.ps1", "start.cmd", "README.txt"}.issubset(jnames), f"jar-only bundle missing files: {jnames}")
        assert_true(not any(n.startswith("jre/") for n in jnames), f"jar-only bundle must not contain jre/: {jnames}")
    record("T2", "worker_bundle_per_os_zip_verified", True)

    return {
        "alice": {"id": reg_alice["data"]["user"]["id"], "token": alice_tok, "uuid": alice_uuid, "wsDir": ws_dir},
        "bob": {"id": reg_bob["data"]["user"]["id"], "token": bob_tok, "uuid": bob_uuid},
        "admin": {"id": admin_id, "token": admin_tok, "uuid": admin_uuid},
    }


def test_t3_projects_rbac_and_cards(users_ctx):
    alice_tok = users_ctx["alice"]["token"]
    alice_id = users_ctx["alice"]["id"]
    alice_uuid = users_ctx["alice"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    http_req("POST", "/api/admin/projects", token=alice_tok, body={"slug": "x", "title": "x", "goal": "x"}, expect_statuses=(403,))

    # 1. Create main project `demo` with Option B fixed layout & seed Basic.lean spec
    _, _, demo = http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "demo",
        "title": "Sample Formalization Demo",
        "goal": "Prove FeatureA, FeatureB, and IntegrationC under Option B layout",
        "leanToolchain": TOOLCHAIN_NAME,
        "seedFiles": {
            "src/Demo/Specs/Basic.lean": "namespace Demo.Specs.Basic\n\ntheorem add_zero_right (n : Nat) : n + 0 = n := by simp\n\nend Demo.Specs.Basic\n"
        },
        "docs": {
            "README.md": "# Reference\n$\\sum_{k=0}^n k = \\frac{n(n+1)}{2}$\n"
        },
        "config": {
            "maxChildrenPerSplit": 32,
            "maxSplitDepth": 10,
            "invalidStatementThreshold": 3,
            "deduplicateInvalidBySameUser": False,
            "requireTerminalApproval": True,
            "autoRollbackGenesis": False,
            "requireCardNotes": True
        }
    }, expect_statuses=(201,))
    assert_eq(demo["data"]["id"], "demo")
    assert_eq(demo["data"]["moduleRoot"], "Demo")
    assert_eq(demo["data"]["totalCards"], 1, "GENESIS card auto-created on project creation")

    # Verify Option B fixed project layout via PG-backed /api/projects/demo/files
    _, _, init_files = http_req("GET", "/api/projects/demo/files", token=admin_tok)
    init_paths = {e["path"] for e in init_files["data"]}
    for expected_file in ["OVERVIEW.md", "lean-toolchain", "lakefile.toml", "src/Demo.lean", "test/Test/AxiomAudit.lean"]:
        assert_true(expected_file in init_paths, f"Missing generated project file {expected_file}")

    # Verify docs/ cloud-drive multipart binary PDF upload does NOT bump head_lean_revision_seq
    seq_before = psql_query("SELECT head_revision_seq || ',' || head_lean_revision_seq FROM projects WHERE id='demo';").split(",")
    head_seq_before, lean_seq_before = int(seq_before[0]), int(seq_before[1])

    ws_dir = users_ctx["alice"]["wsDir"]
    pdf_bytes = b"%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%\xe2\xe3\xcf\xd3\x00binary\n"
    boundary = "----VoirileanTestBoundary7d9f2a"
    mp_body = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="dir"\r\n\r\ndocs/papers\r\n'
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="sample.pdf"\r\n'
        f"Content-Type: application/pdf\r\n\r\n"
    ).encode("utf-8") + pdf_bytes + f"\r\n--{boundary}--\r\n".encode("utf-8")
    mp_req = urllib.request.Request(
        f"http://127.0.0.1:{CENTRAL_PORT}/api/admin/projects/demo/docs/upload",
        data=mp_body,
        headers={
            "Authorization": f"Bearer {admin_tok}",
            "Content-Type": f"multipart/form-data; boundary={boundary}",
        },
        method="POST",
    )
    with urllib.request.urlopen(mp_req, timeout=20) as mp_resp:
        assert_eq(mp_resp.status, 201)

    seq_after = psql_query("SELECT head_revision_seq || ',' || head_lean_revision_seq FROM projects WHERE id='demo';").split(",")
    head_seq_after, lean_seq_after = int(seq_after[0]), int(seq_after[1])
    assert_true(head_seq_after > head_seq_before, "PDF upload must advance head_revision_seq")
    assert_eq(lean_seq_after, lean_seq_before, "PDF upload in docs/ must NOT advance head_lean_revision_seq")

    # Also upload a persistent PDF docs/keep.pdf so T6 can verify worker jobs.manifest_json excludes it
    mp_keep = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="dir"\r\n\r\ndocs\r\n'
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="keep.pdf"\r\n'
        f"Content-Type: application/pdf\r\n\r\n"
    ).encode("utf-8") + pdf_bytes + f"\r\n--{boundary}--\r\n".encode("utf-8")
    with urllib.request.urlopen(
        urllib.request.Request(
            f"http://127.0.0.1:{CENTRAL_PORT}/api/admin/projects/demo/docs/upload",
            data=mp_keep,
            headers={"Authorization": f"Bearer {admin_tok}", "Content-Type": f"multipart/form-data; boundary={boundary}"},
            method="POST",
        ),
        timeout=20,
    ) as mp_resp2:
        assert_eq(mp_resp2.status, 201)

    _, _, all_files = http_req("GET", "/api/projects/demo/files", token=admin_tok)
    by_path = {e["path"]: e for e in all_files["data"]}
    assert_true("docs/papers/sample.pdf" in by_path, "Uploaded PDF missing in project files listing")
    assert_true("src/Demo/Specs/Basic.lean" in by_path and by_path["src/Demo/Specs/Basic.lean"]["owned"] is False, "src/Demo/Specs/Basic.lean must be read-only in Project Files")
    assert_true("OVERVIEW.md" in by_path and by_path["OVERVIEW.md"]["owned"] is False, "OVERVIEW.md must be read-only in Project Files")
    assert_true("docs/papers/sample.pdf" in by_path and by_path["docs/papers/sample.pdf"]["owned"] is True, "docs/ file must be marked editable")

    rc_bin_txt, _, _ = run_vl(ws_dir, ["doc", "--project", "demo", "docs/papers/sample.pdf"], expect_ok=False)
    assert_true(rc_bin_txt != 0, "vl.sh doc must reject binary PDF with download guidance")

    _, dl_out, _ = run_vl(ws_dir, ["download", "--project", "demo", "docs/papers/sample.pdf"])
    assert_eq(dl_out["ok"], True)
    downloaded_file = Path(dl_out["localPath"])
    assert_eq(downloaded_file.read_bytes(), pdf_bytes)

    _, _, raw_bytes_resp = http_req("GET", "/api/project/doc/raw?projectId=demo&path=docs/papers/sample.pdf", token=admin_tok, raw_bytes=True)
    assert_eq(raw_bytes_resp, pdf_bytes)

    http_req("POST", "/api/admin/projects/demo/docs/rename", token=admin_tok, body={
        "fromPath": "docs/papers/sample.pdf",
        "toPath": "docs/papers/renamed.pdf",
    })
    _, _, docs_renamed = http_req("GET", "/api/projects/demo/files", token=admin_tok)
    assert_true(any(e["path"] == "docs/papers/renamed.pdf" for e in docs_renamed["data"]))
    assert_true(not any(e["path"] == "docs/papers/sample.pdf" for e in docs_renamed["data"]))

    http_req("DELETE", "/api/admin/projects/demo/docs?path=docs/papers&recursive=true", token=admin_tok)
    _, _, docs_after_del = http_req("GET", "/api/projects/demo/files", token=admin_tok)
    assert_true(not any(e["path"].startswith("docs/papers") for e in docs_after_del["data"]))

    # 2. Verify reserved/duplicate moduleRoot and structured externalDependencies validation on project creation
    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "reserved-mod-proj",
        "moduleRoot": "Targets",
        "title": "Reserved ModuleRoot",
        "goal": "Should fail",
        "leanToolchain": TOOLCHAIN_NAME,
    }, expect_statuses=(400,))
    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "dup-mod-proj",
        "moduleRoot": "Demo",
        "title": "Duplicate ModuleRoot",
        "goal": "Should fail",
        "leanToolchain": TOOLCHAIN_NAME,
    }, expect_statuses=(409,))
    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "bad-ext-git-proj",
        "title": "Bad External Git",
        "goal": "Should fail",
        "leanToolchain": TOOLCHAIN_NAME,
        "externalDependencies": [{"name": "evil", "git": "file:///etc/passwd", "rev": "main"}],
    }, expect_statuses=(400,))
    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "bad-ext-rev-proj",
        "title": "Bad External Rev",
        "goal": "Should fail",
        "leanToolchain": TOOLCHAIN_NAME,
        "externalDependencies": [{"name": "pkg", "git": "https://github.com/org/repo.git", "rev": "--upload-pack=evil"}],
    }, expect_statuses=(400,))

    # 3. Create secondary project `proj2` for multi-project isolation verification
    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "proj2",
        "title": "Second Isolated Project",
        "goal": "Verify zero cross-project file/card collisions",
        "leanToolchain": TOOLCHAIN_NAME,
    }, expect_statuses=(201,))

    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "proj2",
        "code": "P2_C01",
        "title": "Proj2 C01",
        "ownedPaths": ["src/Proj2/Impl/FeatureA.lean"],
        "targetCode": "import Proj2.Impl.FeatureA\nexample : True := trivial\n",
    }, expect_statuses=(201,))
    record("T3", "multiproject_creation_and_fixed_layout", True)

    # 3. Verify /work/cards requires Global ADMIN or Project Admin of the target project
    admin_uuid = users_ctx["admin"]["uuid"]
    http_req("POST", "/work/cards", user_uuid=alice_uuid, body={
        "projectId": "demo", "code": "U01", "title": "Unauthorized", "ownedPaths": ["src/Demo/Impl/U01.lean"], "targetCode": "example : True := trivial"
    }, expect_statuses=(403,))
    # Grant alice Project Admin on proj2 -> allowed on proj2, still 403 on demo
    http_req("POST", "/api/admin/projects/proj2/admins", token=admin_tok, body={"username": "alice"}, expect_statuses=(200,))
    http_req("POST", "/work/cards", user_uuid=alice_uuid, body={
        "projectId": "proj2", "code": "P2_C02", "title": "Proj2 ProjectAdmin Card", "ownedPaths": ["src/Proj2/Impl/Proj2PA.lean"], "targetCode": "example : True := trivial\n"
    }, expect_statuses=(201,))
    http_req("POST", "/work/cards", user_uuid=alice_uuid, body={
        "projectId": "demo", "code": "U02", "title": "Cross Project Denied", "ownedPaths": ["src/Demo/Impl/U02.lean"], "targetCode": "example : True := trivial"
    }, expect_statuses=(403,))
    http_req("DELETE", f"/api/admin/projects/proj2/admins/{alice_id}", token=admin_tok, expect_statuses=(200,))

    # Protected & non-Impl path rejected
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "demo", "code": "BAD1", "title": "Bad", "ownedPaths": ["src/Targets/BAD1.lean"], "targetCode": "example : True := trivial"
    }, expect_statuses=(400,))

    # Create C01 (via global admin /work/cards), C02, C03 (dependsOn C01), C_TMO
    _, _, c01_res = http_req("POST", "/work/cards", user_uuid=admin_uuid, body={
        "projectId": "demo",
        "code": "C01",
        "title": "Feature A Theorem",
        "kind": "PROOF",
        "priority": 100,
        "ownedPaths": ["src/Demo/Impl/FeatureA.lean"],
        "targetCode": "import Demo.Specs.Basic\nimport Demo.Impl.FeatureA\n\ntheorem verify_c01 (n : Nat) : n + 2 = 2 + n := Demo.Impl.FeatureA.feature_a n\n",
    }, expect_statuses=(201,))
    assert_eq(c01_res["data"]["status"], "READY")

    for card_body, exp_status in [
        ({
            "projectId": "demo", "code": "C02", "title": "Feature B Lemma", "kind": "PROOF",
            "priority": 80, "dependsOn": [], "ownedPaths": ["src/Demo/Impl/FeatureB.lean"],
            "targetCode": "import Demo.Specs.Basic\nimport Demo.Impl.FeatureB\n\ntheorem verify_c02 (n : Nat) : n * 1 = n := Demo.Impl.FeatureB.feature_b n\n",
        }, "READY"),
        ({
            "projectId": "demo", "code": "C03", "title": "Integration C Theorem", "kind": "PROOF",
            "priority": 90, "dependsOn": ["C01"], "ownedPaths": ["src/Demo/Impl/IntegrationC.lean"],
            "targetCode": "import Demo.Impl.FeatureA\nimport Demo.Impl.IntegrationC\n\ntheorem verify_c03 (n : Nat) : n + 2 = 2 + n := Demo.Impl.IntegrationC.integration_c n\n",
        }, "BLOCKED"),
        ({
            "projectId": "demo", "code": "C_TMO", "title": "Timeout Control Card", "kind": "PROOF",
            "priority": 10, "dependsOn": [], "ownedPaths": ["src/Demo/Impl/TimeoutScratch.lean"],
            "targetCode": "def verify_tmo : Unit := ()\n",
        }, "READY"),
    ]:
        _, _, res = http_req("POST", "/api/admin/cards", token=admin_tok, body=card_body, expect_statuses=(201,))
        assert_eq(res["data"]["status"], exp_status)

    http_req("PATCH", f"/api/admin/users/{users_ctx['admin']['id']}", token=admin_tok, body={"permission": "USER"}, expect_statuses=(409,))
    record("T3", "agent_create_card_rbac_and_locked_targets", True)


def test_t4_work_apis_cli_and_timeout(users_ctx):
    ws_dir: Path = users_ctx["alice"]["wsDir"]
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_uuid = users_ctx["bob"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    _, projs_out, _ = run_vl(ws_dir, ["projects"])
    assert_true(isinstance(projs_out, str) and "demo [ACTIVE]" in projs_out, f"vl.sh projects text output mismatch: {projs_out}")

    _, docs_out, _ = run_vl(ws_dir, ["docs", "--project", "demo", ""])
    assert_true(isinstance(docs_out, str) and "OVERVIEW.md" in docs_out, f"vl.sh docs output mismatch: {docs_out}")
    _, ov_doc, _ = run_vl(ws_dir, ["doc", "--project", "demo", "OVERVIEW.md"])
    assert_true(isinstance(ov_doc, str) and "Sample Formalization Demo" in ov_doc, f"vl.sh doc OVERVIEW.md mismatch: {ov_doc}")
    _, c01_target_doc, _ = run_vl(ws_dir, ["doc", "--project", "demo", "src/Targets/C01.lean"])
    assert_true(isinstance(c01_target_doc, str) and "verify_c01" in c01_target_doc, "vl.sh doc must resolve authoritative src/Targets/<Code>.lean on uncompleted card")

    _, cards_out, _ = run_vl(ws_dir, ["cards", "--project", "demo", "--ready"])
    ready_codes = {c["code"] for c in cards_out["list"]}
    assert_true("C01" in ready_codes and "C02" in ready_codes and "C03" not in ready_codes)

    # Claim C01
    _, claim_res, claim_err = run_vl(ws_dir, ["start", "--project", "demo", "C01"])
    sid = claim_res["sessionId"]
    assert_eq(claim_res["targetPath"], "src/Targets/C01.lean")
    expected_sess_dir = (ws_dir / "sessions" / sid).resolve()
    assert_true(expected_sess_dir.is_dir(), f"vl.sh start must auto-create session temp dir: {expected_sess_dir}")
    assert_eq(Path(claim_res["localSessionDir"]).resolve(), expected_sess_dir)
    assert_eq(claim_res["localSessionRelDir"], f"sessions/{sid}")
    assert_true("localSessionHint" not in claim_res, f"start JSON must omit redundant localSessionHint: {claim_res}")
    assert_true(f"sessions/{sid}/" in claim_err, f"vl.sh start must prompt session temp dir on stderr: {claim_err}")
    assert_true(not (ws_dir / ".voirilean" / "session.json").exists(), "vl.sh start must not create .voirilean/session.json")
    _, doc_after_start, _ = run_vl(ws_dir, ["doctor"])
    assert_true("localSession" not in doc_after_start, f"doctor must not return localSession: {doc_after_start}")
    assert_true("activeSessions" not in doc_after_start["account"] and doc_after_start["account"]["activeSessionsCount"] >= 1)
    _, doc_with_sess, _ = run_vl(ws_dir, ["doctor", "--sessions"])
    assert_true(any(s["sessionId"] == sid for s in (doc_with_sess["account"].get("activeSessions") or [])))

    # Cannot claim C01 again (409) or overlapping C_TMO across different project: WAIT proj2 P2_C01 uses same src/Impl/FeatureA.lean and SUCCEEDS!
    http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "demo", "cardId": "C01"}, expect_statuses=(409,))
    _, _, s_proj2 = http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "proj2", "cardId": "P2_C01"}, expect_statuses=(201,))
    http_req("POST", f"/work/session/{s_proj2['data']['sessionId']}/giveup", user_uuid=bob_uuid, body={"reasonType": "OTHER", "reason": "isolation ok"})
    record("T4", "multiproject_path_isolation_on_claim", True)

    # Write permission check: Target file CANNOT be modified! Unowned Impl file rejected! Owned Impl + note writable!
    http_req("POST", f"/work/session/{sid}/write_file", user_uuid=alice_uuid, body={"path": "src/Targets/C01.lean", "content": "sorry"}, expect_statuses=(403,))
    http_req("POST", f"/work/session/{sid}/write_file", user_uuid=alice_uuid, body={"path": "src/Demo/Impl/FeatureB.lean", "content": "-- nope"}, expect_statuses=(403,))
    http_req("POST", f"/work/session/{sid}/write_file", user_uuid=alice_uuid, body={"path": "../evil", "content": "x"}, expect_statuses=(400,))

    run_vl(
        ws_dir,
        [
            "write",
            "--session",
            sid,
            "src/Demo/Impl/FeatureA.lean",
            "--content",
            (
                "import Demo.Specs.Basic\n\n"
                "namespace Demo.Impl.FeatureA\n"
                "def helperMap (xs : List Nat) : List Nat := xs.map (fun x => x * 2 + 1)\n"
                "private theorem helper_ok : helperMap [1] = [3] := rfl\n"
                "theorem feature_a (n : Nat) : n + 2 = 2 + n := by omega\n"
                "end Demo.Impl.FeatureA\n"
            ),
        ],
    )
    run_vl(ws_dir, ["write", "--session", sid, "scratch/notes.md", "--content", "private draft"])

    # Timeout sweeper test on C_TMO (virtual overlay in PG session_files, zero disk workspaces!)
    _, _, s_tmo = http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "demo", "cardId": "C_TMO"}, expect_statuses=(201,))
    tmo_sid = s_tmo["data"]["sessionId"]
    http_req("POST", f"/work/session/{tmo_sid}/write_file", user_uuid=bob_uuid, body={"path": "scratch/tmp_tmo.txt", "content": "ephemeral"})
    sf_before = int(psql_query(f"SELECT count(*) FROM session_files WHERE session_id = '{tmo_sid}'::uuid;"))
    assert_true(sf_before >= 1, "Expected virtual overlay rows in session_files before timeout")

    def timed_out():
        http_req("GET", f"/work/session/{sid}/status", user_uuid=alice_uuid)
        _, _, c_detail = http_req("GET", "/work/card/C_TMO?projectId=demo", user_uuid=bob_uuid)
        return c_detail["data"]["status"] == "READY"

    wait_for("session auto-timeout", timed_out, timeout_sec=28.0, interval=3.0)
    _, _, st_tmo = http_req("GET", f"/work/session/{tmo_sid}/status", user_uuid=bob_uuid)
    assert_eq(st_tmo["data"]["state"], "TIMED_OUT")
    sf_after = int(psql_query(f"SELECT count(*) FROM session_files WHERE session_id = '{tmo_sid}'::uuid;"))
    assert_eq(sf_after, 0, "session_files overlay must be cleared on session timeout")

    # Admin force_close test
    _, _, s_fc = http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "demo", "cardId": "C_TMO"}, expect_statuses=(201,))
    fc_sid = s_fc["data"]["sessionId"]
    _, _, fc_res = http_req("POST", f"/api/admin/sessions/{fc_sid}/force_close", token=admin_tok, body={"reason": "admin cleanup"})
    assert_eq(fc_res["data"]["state"], "GIVEN_UP")
    record("T4", "locked_target_write_guard_timeout_and_force_close", True)
    return sid


def test_t5_workers_and_auto_provision(users_ctx):
    alice_tok = users_ctx["alice"]["token"]
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_tok = users_ctx["bob"]["token"]
    bob_uuid = users_ctx["bob"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    # Restart central with comfortable session timeout
    stop_daemon("central")
    replace_regex_in_file(TEST_DIR / "central" / "central.yaml", [
        (r"^(\s*inactivityTimeoutSeconds:\s*)12\b", r"\g<1>300"),
        (r"^(\s*sweepIntervalSeconds:\s*)2\b", r"\g<1>10"),
    ])
    start_daemon(
        "central",
        ["center", f"-workDir={TEST_DIR / 'central'}", f"-dataDir={TEST_DIR / 'central' / 'data'}", "-debug=true"],
        wait_url=f"{BASE_URL}/api/auth/config",
    )

    setup_worker_dir("worker-diag", alice_tok, offline_enabled=True)
    setup_worker_dir("worker-accept", bob_tok, offline_enabled=True)
    setup_worker_dir("worker-unready", bob_tok, offline_enabled=False)

    for wname in ["worker-diag", "worker-accept", "worker-unready"]:
        wdir = TEST_DIR / wname
        start_daemon(wname, ["worker", f"-workDir={wdir}", f"-dataDir={wdir / 'data'}"])

    # New remote workers must default to Lean disabled & sandbox disabled (no auto-download on first connect).
    expected_online = ("central", "worker-diag", "worker-accept", "worker-unready")

    def workers_online():
        _, _, res = http_req("GET", "/api/monitor?range=1h&projectId=demo", token=admin_tok)
        nodes = {n["nodeName"]: n for n in res["data"]["nodes"]}
        if all(k in nodes and nodes[k]["online"] for k in expected_online):
            if nodes["central"]["runtimeMatched"]:
                return nodes
        return None

    nodes = wait_for("workers online & built-in central auto-provisioned", workers_online, timeout_sec=45.0)
    for wname in ["worker-diag", "worker-accept", "worker-unready"]:
        assert_eq(nodes[wname]["enabled"], False, f"{wname} must default to Lean disabled")
        assert_eq(nodes[wname]["allowAgentSandbox"], False, f"{wname} must default to sandbox disabled")
        assert_eq(nodes[wname]["readyEnvs"], [], f"{wname} must not auto-provision while disabled")
        assert_eq(nodes[wname]["failedEnvs"], {}, f"{wname} must not attempt provisioning while disabled")
        http_req("PATCH", f"/api/workers/{nodes[wname]['id']}", token=admin_tok, body={"enabled": True})

    # Wait for Central -> Worker auto-provision triggered upon admin enabling Lean scheduling
    def workers_ready():
        _, _, res = http_req("GET", "/api/monitor?range=1h&projectId=demo", token=admin_tok)
        nodes = {n["nodeName"]: n for n in res["data"]["nodes"]}
        if all(k in nodes and nodes[k]["online"] for k in expected_online):
            if nodes["central"]["runtimeMatched"] and nodes["worker-diag"]["runtimeMatched"] and nodes["worker-accept"]["runtimeMatched"] and len(nodes["worker-unready"]["failedEnvs"]) > 0:
                return nodes
        return None

    nodes = wait_for("enabled workers offlineLocalToolchains auto-provisioned", workers_ready, timeout_sec=45.0)
    assert_eq(nodes["worker-unready"]["runtimeMatched"], False)
    assert_true(len(nodes["worker-diag"]["readyEnvs"]) >= 1)
    central_node = nodes["central"]
    assert_eq(central_node["isBuiltinCentral"], True)
    assert_eq(central_node["trusted"], True)
    assert_eq(central_node["allowDiagnostic"], True)
    assert_eq(central_node["allowTypecheck"], True)
    assert_eq(central_node["allowAcceptance"], True)
    assert_eq(central_node["preferRemoteForDiagnostic"], True)
    record("T5", "worker_auto_provision_ready_and_failed_envs", True)

    central_id = central_node["id"]
    accept_id = nodes["worker-accept"]["id"]
    diag_id = nodes["worker-diag"]["id"]
    http_req("PATCH", f"/api/workers/{accept_id}", token=bob_tok, body={"trusted": True, "allowAcceptance": True}, expect_statuses=(403,))
    http_req("PATCH", f"/api/workers/{accept_id}", token=admin_tok, body={"allowAcceptance": True}, expect_statuses=(400,))
    http_req("PATCH", f"/api/workers/{central_id}", token=alice_tok, body={"enabled": False}, expect_statuses=(403,))
    http_req("DELETE", f"/api/workers/{central_id}", token=admin_tok, expect_statuses=(400,))
    http_req("PATCH", f"/api/workers/{accept_id}", token=admin_tok, body={"trusted": True, "allowTypecheck": True, "allowAcceptance": True, "allowDiagnostic": True, "enabled": True})
    http_req("PATCH", f"/api/workers/{diag_id}", token=alice_tok, body={"configuredSlots": 2, "capacity": {"remoteCacheSyncMinGapModules": 3}})
    # Verify online nodeName rename (DB-only, decoupled from auth_token) & restore
    http_req("PATCH", f"/api/workers/{diag_id}", token=alice_tok, body={"nodeName": "worker-diag-renamed"})
    _, _, renamed_mon = http_req("GET", "/api/monitor?range=1h", token=admin_tok)
    assert_true(any(n["id"] == diag_id and n["nodeName"] == "worker-diag-renamed" and n["online"] for n in renamed_mon["data"]["nodes"]), "online worker rename failed")
    http_req("PATCH", f"/api/workers/{diag_id}", token=alice_tok, body={"nodeName": "worker-diag"})
    http_req("PATCH", f"/api/workers/{accept_id}", token=admin_tok, body={"configuredSlots": 2})
    # Temporarily disable built-in central executor so T6~T12 isolate remote-worker & 0-worker behavior; T14 re-enables and tests it.
    http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={"enabled": False})
    record("T5", "worker_roles_and_slots_rbac", True)
    return nodes


def test_t6_real_lean_diagnostics(users_ctx, c01_sid: str):
    ws_dir: Path = users_ctx["alice"]["wsDir"]
    alice_uuid = users_ctx["alice"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    # Synchronous SOURCE check: HTTP 200, jobId == None, state == PASSED
    _, _, src_http = http_req("POST", f"/work/session/{c01_sid}/check", user_uuid=alice_uuid, body={"kind": "SOURCE"}, expect_statuses=(200,))
    assert_eq(src_http["data"]["state"], "PASSED")
    assert_eq(src_http["data"].get("jobId"), None, "Synchronous SOURCE check must not create a DB jobId")

    _, src_res, _ = run_vl(ws_dir, ["check", "--session", c01_sid, "--kind", "SOURCE"])
    assert_eq(src_res["state"], "PASSED")

    run_vl(ws_dir, ["write", "--session", c01_sid, "src/Demo/Impl/FeatureA.lean", "--content", "import Demo.Specs.Basic\n\ntheorem broken : 1 = 2 := by decide\n"])
    rc_fail, _, _ = run_vl(ws_dir, ["check", "--session", c01_sid, "--kind", "LEAN", "--path", "src/Demo/Impl/FeatureA.lean", "--wait"], expect_ok=False)
    assert_true(rc_fail != 0)
    run_vl(
        ws_dir,
        [
            "write",
            "--session",
            c01_sid,
            "src/Demo/Impl/FeatureA.lean",
            "--content",
            (
                "import Demo.Specs.Basic\n\n"
                "namespace Demo.Impl.FeatureA\n"
                "def helperMap (xs : List Nat) : List Nat := xs.map (fun x => x * 2 + 1)\n"
                "private theorem helper_ok : helperMap [1] = [3] := rfl\n"
                "theorem feature_a (n : Nat) : n + 2 = 2 + n := by omega\n"
                "end Demo.Impl.FeatureA\n"
            ),
        ],
    )
    run_vl(ws_dir, ["write", "--session", c01_sid, "scratch/del_tmp.txt", "--content", "temp"])
    run_vl(ws_dir, ["delete", "--session", c01_sid, "scratch/del_tmp.txt"])

    run_vl(ws_dir, ["check", "--session", c01_sid, "--kind", "LEAN", "--path", "src/Demo/Impl/FeatureA.lean", "--wait"])

    # LEAN single-file diagnostic must also support scratch/*.lean without exempting sorry
    run_vl(ws_dir, ["write", "--session", c01_sid, "scratch/TestSplit.lean", "--content", "import Demo.Specs.Basic\n\ntheorem scratch_ok (n : Nat) : n + 0 = n := Nat.add_zero n\n"])
    run_vl(ws_dir, ["check", "--session", c01_sid, "--kind", "LEAN", "--path", "scratch/TestSplit.lean", "--wait"])
    run_vl(ws_dir, ["write", "--session", c01_sid, "scratch/TestSplit.lean", "--content", "import Demo.Specs.Basic\n\ntheorem scratch_sorry (n : Nat) : n = n := by sorry\n"])
    rc_scratch_sorry, _, _ = run_vl(ws_dir, ["check", "--session", c01_sid, "--kind", "LEAN", "--path", "scratch/TestSplit.lean", "--wait"], expect_ok=False)
    assert_true(rc_scratch_sorry != 0, "scratch/*.lean with sorry must still fail SourceChecks during LEAN diagnostic")
    run_vl(ws_dir, ["delete", "--session", c01_sid, "scratch/TestSplit.lean"])
    record("T6", "diagnostic_source_and_lean_file", True)

    # Warm BuildSeedCache test on worker-diag + verify Lean-only worker manifest excludes docs/keep.pdf
    _, _, wlist = http_req("GET", "/api/monitor?range=1h", token=admin_tok)
    accept_id = next(n["id"] for n in wlist["data"]["nodes"] if n["nodeName"] == "worker-accept")
    http_req("PATCH", f"/api/workers/{accept_id}", token=admin_tok, body={"allowDiagnostic": False})
    try:
        _, _, c1 = http_req("POST", f"/work/session/{c01_sid}/check", user_uuid=alice_uuid, body={"kind": "CHECK"}, expect_statuses=(202,))
        job1_id = c1["data"]["jobId"]
        _, d1 = wait_job(c01_sid, alice_uuid, job1_id)
        assert_eq(d1["state"], "PASSED")

        # Batch 2 optimization: terminal jobs clear manifest_json to {} to avoid DB bloat
        manifest_after = json.loads(psql_query(f"SELECT manifest_json::text FROM jobs WHERE id = '{job1_id}'::uuid;"))
        assert_eq(manifest_after, {}, f"Terminal job manifest_json must be cleared to {{}}, got {manifest_after}")

        # Verify unified /work/session/{id}/job/{jobId}/log endpoint
        _, _, log_res = http_req("GET", f"/work/session/{c01_sid}/job/{job1_id}/log?offset=0&limit=65536", user_uuid=alice_uuid)
        assert_eq(log_res["data"]["jobId"], job1_id)
        assert_eq(log_res["data"]["eof"], True)
        assert_true(len(log_res["data"]["content"]) > 0)

        _, _, c2 = http_req("POST", f"/work/session/{c01_sid}/check", user_uuid=alice_uuid, body={"kind": "CHECK"}, expect_statuses=(202,))
        _, d2 = wait_job(c01_sid, alice_uuid, c2["data"]["jobId"])
        assert_eq(d2["state"], "PASSED")
        assert_eq(d2["buildSeedUsed"], True)
    finally:
        http_req("PATCH", f"/api/workers/{accept_id}", token=admin_tok, body={"allowDiagnostic": True})

    unready_jobs = TEST_DIR / "worker-unready" / "data" / "jobs"
    assert_true(not unready_jobs.exists() or len(list(unready_jobs.iterdir())) == 0)
    record("T6", "diagnostic_check_cold_and_warm_seed", True)


def test_t7_acceptance_audit_notes_and_merge(users_ctx, c01_sid: str):
    ws_dir: Path = users_ctx["alice"]["wsDir"]
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_uuid = users_ctx["bob"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    # T7a: Missing notes/C01.tex rejected when requireCardNotes=true!
    http_req("POST", f"/work/session/{c01_sid}/finish", user_uuid=alice_uuid, body={"review": "Missing notes check"}, expect_statuses=(400,))

    # Write valid notes/C01.tex, then test sorry precheck & sorryAx AxiomAudit catch
    run_vl(ws_dir, ["write", "--session", c01_sid, "notes/C01.tex", "--content", "\\section*{C01} Proved $n+2=2+n$ via Presburger arithmetic (\\texttt{omega}).\n"])
    run_vl(ws_dir, ["write", "--session", c01_sid, "src/Demo/Impl/FeatureA.lean", "--content", "import Demo.Specs.Basic\n\nnamespace Demo.Impl.FeatureA\ntheorem feature_a (n : Nat) : n + 2 = 2 + n := by sorry\nend Demo.Impl.FeatureA\n"])
    http_req("POST", f"/work/session/{c01_sid}/finish", user_uuid=alice_uuid, body={"review": "sorry rejected"}, expect_statuses=(400,))

    # Direct sorryAx is now blocked synchronously at lexical SourceChecks (400)
    run_vl(ws_dir, ["write", "--session", c01_sid, "src/Demo/Impl/FeatureA.lean", "--content", "import Demo.Specs.Basic\n\nnamespace Demo.Impl.FeatureA\ntheorem feature_a (n : Nat) : n + 2 = 2 + n := sorryAx _ false\nend Demo.Impl.FeatureA\n"])
    http_req("POST", f"/work/session/{c01_sid}/finish", user_uuid=alice_uuid, body={"review": "sorryAx lexical rejected"}, expect_statuses=(400,))

    # Metaprogrammed sorryAx bypasses lexical SourceChecks and MUST be caught by isolated AxiomAudit.lean on both CHECK and ACCEPTANCE
    sneaky_src = (
        "import Demo.Specs.Basic\n"
        "import Lean\n\n"
        "namespace Demo.Impl.FeatureA\n"
        "elab \"vl_sneaky_hole\" : term => do\n"
        "  let t ← Lean.Meta.mkFreshTypeMVar\n"
        "  return Lean.mkApp2 (Lean.mkConst (Lean.Name.mkSimple (\"sor\" ++ \"ryAx\")) [Lean.Level.zero]) t (Lean.mkConst ``Bool.false)\n"
        "theorem feature_a (n : Nat) : n + 2 = 2 + n := vl_sneaky_hole\n"
        "end Demo.Impl.FeatureA\n"
    )
    run_vl(ws_dir, ["write", "--session", c01_sid, "src/Demo/Impl/FeatureA.lean", "--content", sneaky_src])
    # CHECK diagnostic must also fail AxiomAudit on sorryAx
    _, _, chk_bad = http_req("POST", f"/work/session/{c01_sid}/check", user_uuid=alice_uuid, body={"kind": "CHECK"}, expect_statuses=(202,))
    _, chk_bad_job = wait_job(c01_sid, alice_uuid, chk_bad["data"]["jobId"])
    assert_eq(chk_bad_job["state"], "FAILED", "CHECK job with metaprogrammed sorryAx must FAIL AxiomAudit")
    _, _, chk_bad_log = http_req("GET", f"/work/session/{c01_sid}/job/{chk_bad['data']['jobId']}/log?offset=0&limit=65536", user_uuid=alice_uuid)
    audit_diag = (chk_bad_log["data"].get("content") or "") + " " + (chk_bad_job.get("failureReason") or "")
    assert_true("sorryAx" in audit_diag or "Unapproved axioms" in audit_diag, f"CHECK job must report sorryAx / Unapproved axioms: {audit_diag}")

    _, _, fin_bad = http_req("POST", f"/work/session/{c01_sid}/finish", user_uuid=alice_uuid, body={"review": "sorryAx bypass test"}, expect_statuses=(202,))
    st_bad, acc_bad = wait_job(c01_sid, alice_uuid, fin_bad["data"]["jobId"])
    assert_eq(acc_bad["state"], "FAILED")
    assert_eq(acc_bad["workerNodeName"], "worker-accept")
    assert_eq(st_bad["state"], "ACTIVE")
    assert_true(bool(st_bad.get("failureReason")), "Failed acceptance must record failureReason on reverted ACTIVE session")
    record("T7", "T7a_notes_and_T7b_axiom_audit_enforced", True)

    # T7c: Virtual overlay prevents any modification/deletion of locked src/Targets/C01.lean
    http_req("POST", f"/work/session/{c01_sid}/write_file", user_uuid=alice_uuid, body={"path": "src/Targets/C01.lean", "content": "-- tampered\n"}, expect_statuses=(403,))
    http_req("POST", f"/work/session/{c01_sid}/replace_file", user_uuid=alice_uuid, body={"path": "src/Targets/C01.lean", "oldText": "verify_c01", "newText": "hacked"}, expect_statuses=(403,))
    http_req("POST", f"/work/session/{c01_sid}/delete_file", user_uuid=alice_uuid, body={"path": "src/Targets/C01.lean"}, expect_statuses=(403,))
    run_vl(
        ws_dir,
        [
            "write",
            "--session",
            c01_sid,
            "src/Demo/Impl/FeatureA.lean",
            "--content",
            (
                "import Demo.Specs.Basic\n\n"
                "namespace Demo.Impl.FeatureA\n"
                "def helperMap (xs : List Nat) : List Nat := xs.map (fun x => x * 2 + 1)\n"
                "private theorem helper_ok : helperMap [1] = [3] := rfl\n"
                "theorem feature_a (n : Nat) : n + 2 = 2 + n := by omega\n"
                "end Demo.Impl.FeatureA\n"
            ),
        ],
    )

    # T7d: Finish validly -> integrated Revision -> C03 READY
    review_file = ws_dir / "sessions" / c01_sid / "c01_review.md"
    assert_true(review_file.parent.is_dir(), f"Expected session temp dir created by start: {review_file.parent}")
    review_file.write_text("Verified feature_a with omega; standard axioms only.", encoding="utf-8")
    run_vl(ws_dir, ["finish", "--session", c01_sid, "--review-file", str(review_file), "--wait"])
    assert_true(review_file.is_file(), "Local session temp dir and files must be preserved after finish")

    _, _, demo_files = http_req("GET", "/api/projects/demo/files", token=admin_tok)
    demo_paths = {e["path"] for e in demo_files["data"]}
    assert_true("src/Demo/Impl/FeatureA.lean" in demo_paths)
    assert_true("notes/C01.tex" in demo_paths)
    assert_true("scratch/notes.md" not in demo_paths)
    _, _, main_raw = http_req("GET", "/api/project/doc/raw?projectId=demo&path=src/Demo.lean", token=admin_tok, raw_bytes=True)
    assert_true(b"import Demo.Impl.FeatureA" in main_raw)
    _, _, c03_after = http_req("GET", "/work/card/C03?projectId=demo", user_uuid=alice_uuid)
    assert_eq(c03_after["data"]["status"], "READY")

    # T7e: Concurrent non-overlapping C02 & C03 -> virtual overlay merge + refresh
    _, _, s_c02 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "demo", "cardId": "C02"}, expect_statuses=(201,))
    _, _, s_c03 = http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "demo", "cardId": "C03"}, expect_statuses=(201,))
    sid_c02 = s_c02["data"]["sessionId"]
    sid_c03 = s_c03["data"]["sessionId"]
    http_req("POST", f"/work/session/{sid_c02}/write_file", user_uuid=alice_uuid, body={"path": "src/Demo/Impl/FeatureB.lean", "content": "import Demo.Specs.Basic\n\nnamespace Demo.Impl.FeatureB\ntheorem feature_b (n : Nat) : n * 1 = n := by simp\nend Demo.Impl.FeatureB\n"})
    http_req("POST", f"/work/session/{sid_c02}/write_file", user_uuid=alice_uuid, body={"path": "notes/C02.tex", "content": "Note B ok."})
    http_req("POST", f"/work/session/{sid_c03}/write_file", user_uuid=bob_uuid, body={"path": "src/Demo/Impl/IntegrationC.lean", "content": "import Demo.Impl.FeatureA\n\nnamespace Demo.Impl.IntegrationC\ntheorem integration_c (n : Nat) : n + 2 = 2 + n := Demo.Impl.FeatureA.feature_a n\nend Demo.Impl.IntegrationC\n"})
    http_req("POST", f"/work/session/{sid_c03}/write_file", user_uuid=bob_uuid, body={"path": "notes/C03.tex", "content": "Note C ok."})

    _, _, f_c02 = http_req("POST", f"/work/session/{sid_c02}/finish", user_uuid=alice_uuid, body={"review": "Feature B complete"}, expect_statuses=(202,))
    _, acc_c02 = wait_job(sid_c02, alice_uuid, f_c02["data"]["jobId"])
    assert_eq(acc_c02["state"], "PASSED")

    # Live mainline overlay: sid_c03 sees Alice's newly integrated FeatureB.lean automatically without any /refresh call!
    _, _, live_b = http_req("POST", f"/work/session/{sid_c03}/read_file", user_uuid=bob_uuid, body={"path": "src/Demo/Impl/FeatureB.lean"})
    assert_true("feature_b" in live_b["data"]["content"], "Live mainline overlay must reflect newly integrated files automatically")
    _, _, f_c03 = http_req("POST", f"/work/session/{sid_c03}/finish", user_uuid=bob_uuid, body={"review": "Integration C ok"}, expect_statuses=(202,))
    _, acc_c03 = wait_job(sid_c03, bob_uuid, f_c03["data"]["jobId"])
    assert_eq(acc_c03["state"], "PASSED")
    record("T7", "T7c_tamper_rejected_T7d_T7e_merge_passed", True)


def test_t8_panel_sse_monitor_and_static():
    _, _, projs = http_req("GET", "/api/projects")
    assert_true(len(projs["data"]["projects"]) >= 2)
    _, _, lightweight_cards = http_req("GET", "/api/projects/demo/cards")
    assert_true(any(c["code"] == "C01" and c["status"] == "completed" for c in lightweight_cards["data"]), f"C01 completed missing in /api/projects/demo/cards: {lightweight_cards['data']}")

    _, _, completed_only_cards = http_req("GET", "/api/projects/demo/cards?status=COMPLETED")
    assert_true(len(completed_only_cards["data"]) >= 1 and all(c["status"] == "completed" for c in completed_only_cards["data"]), f"status=COMPLETED filter failed: {completed_only_cards['data']}")

    # Public read-only project config endpoints: /api/projects/{id}/files (owned=False for non-admins) & /api/projects/{id}/admins (no emails)
    _, _, pub_files = http_req("GET", "/api/projects/demo/files")
    assert_true(any(f["path"].startswith("docs/") and f.get("owned") is False for f in pub_files["data"]), f"Unauthenticated /api/projects/demo/files must mark docs owned=False: {pub_files['data']}")
    _, _, pub_admins = http_req("GET", "/api/projects/demo/admins")
    assert_true(any(g["username"] == "admin" for g in pub_admins["data"]["globalAdmins"]), f"Expected admin in public /api/projects/demo/admins: {pub_admins['data']}")
    http_req("GET", "/api/admin/projects/demo/admin-candidates", expect_statuses=(401,))

    forbidden_node_fields = (
        "description", "review", "feedbacks", "notes", "modules", "dependsOn",
        "sessionIds", "targetPath", "createdBySplitId", "invalidStatementStreak",
        "completedByUsername", "completionDurationMs",
    )
    _, graph_hdrs, graph_snap = http_req("GET", "/api/snapshot?projectId=demo&omitModules=1")
    assert_true("etag" in graph_hdrs)
    assert_eq(graph_snap["data"]["project"]["moduleRoot"], "Demo")
    assert_true("sessions" not in graph_snap["data"], "/api/snapshot must omit sessions")
    assert_eq(graph_snap["data"]["modules"], [], "omitModules=1 must return empty modules list")
    assert_true(len(graph_snap["data"]["nodes"]) >= 1 and len(graph_snap["data"]["edges"]) >= 1, "Graph snapshot must carry nodes and edges")
    assert_true(all(n.get("cardKind") in ("GENESIS", "TERMINAL", "SPEC", "PROOF") for n in graph_snap["data"]["nodes"]))
    for n in graph_snap["data"]["nodes"]:
        for fk in forbidden_node_fields:
            assert_true(fk not in n, f"Slim ProgressNode must not carry {fk}: {n}")
    http_req("GET", "/api/snapshot?projectId=demo&omitModules=1", headers={"If-None-Match": graph_hdrs["etag"]}, expect_statuses=(304,))

    _, hdrs, snap = http_req("GET", "/api/snapshot?projectId=demo")
    assert_true("etag" in hdrs and hdrs["etag"] != graph_hdrs["etag"], "Full snapshot ETag must differ from omitModules=1 ETag")
    assert_true("sessions" not in snap["data"], "/api/snapshot must omit sessions")
    assert_true(len(snap["data"]["modules"]) >= 1, "Full snapshot must include Lean modules")
    assert_true(any(m.get("notePaths") for m in snap["data"]["modules"]), f"Expected notePaths on LeanModule in full snapshot: {snap['data']['modules']}")
    assert_true(all(n.get("cardKind") in ("GENESIS", "TERMINAL", "SPEC", "PROOF") for n in snap["data"]["nodes"]))
    for n in snap["data"]["nodes"]:
        for fk in forbidden_node_fields:
            assert_true(fk not in n, f"Full snapshot ProgressNode must stay slim (no {fk}): {n}")
    http_req("GET", "/api/snapshot?projectId=demo", headers={"If-None-Match": hdrs["etag"]}, expect_statuses=(304,))
    _, _, mod_fa = http_req("GET", "/api/module?projectId=demo&id=src.Demo.Impl.FeatureA")
    assert_true(len(mod_fa["data"]["declarations"]) >= 1)
    _, _, mod_search = http_req("GET", "/api/module-search?projectId=demo&q=feature_a")
    assert_true("src.Demo.Impl.FeatureA" in mod_search["data"]["ids"])
    _, _, ov_doc_api = http_req("GET", "/api/document?projectId=demo&path=OVERVIEW.md")
    assert_true("Sample Formalization Demo" in ov_doc_api["data"]["content"])

    _, _, ops_res = http_req("GET", "/api/operations")
    ops_data = ops_res["data"]
    assert_true(
        "claims" in ops_data and "activeJobs" in ops_data and "recentJobs" not in ops_data
        and isinstance(ops_data.get("finishedJobsCount"), int),
        f"Expected live activeJobs & finishedJobsCount in /api/operations: {ops_data}",
    )
    assert_true(ops_data.get("observedAt", 0) > 0, f"Expected observedAt > 0 in /api/operations: {ops_data}")
    assert_true(all("ownerEmail" not in c for c in ops_data["claims"]), "ActiveClaimRow must not expose ownerEmail")
    _, _, ops_page_res = http_req("GET", "/api/operations/history?begin=0&count=1&lane=acceptance&state=succeeded&domino=false")
    ops_slice = ops_page_res["data"]
    assert_true(
        isinstance(ops_slice, dict) and {"totalSize", "begin", "count", "list"}.issubset(ops_slice.keys()),
        f"Expected Slice in /api/operations/history: {ops_slice}",
    )
    assert_eq(ops_slice.get("begin"), 0)
    assert_true(len(ops_slice.get("list", [])) <= 1 and ops_slice.get("count") == len(ops_slice.get("list", [])))
    assert_true(ops_slice.get("totalSize", 0) >= len(ops_slice.get("list", [])))
    assert_true(all(r["kind"] in ("ACCEPTANCE", "REBUILD") and r["state"] == "passed" for r in ops_slice.get("list", [])))

    _, _, qm = http_req("GET", "/api/queue-metrics")
    w24 = qm["data"]["windows"]["24"]
    assert_true(w24["formal"]["success"] >= 3, "T7 finished acceptances must appear in /api/queue-metrics")
    assert_true(w24["formal"]["total"] >= 3)
    assert_true(isinstance(w24["nodeStats"], list) and len(w24["nodeStats"]) >= 1)

    _, _, lb = http_req("GET", "/api/leaderboard?projectId=demo")
    lb_data = lb["data"]
    assert_eq(lb_data["scope"], "project")
    assert_eq(lb_data["projectId"], "demo")
    assert_true(lb_data["totalCompleted"] >= 3)
    entries = lb_data["entries"]
    assert_true(len(entries) >= 2)
    alice_entry = next(e for e in entries if e["username"] == "alice")
    bob_entry = next(e for e in entries if e["username"] == "bob")
    assert_eq(alice_entry["completedCount"], 2)
    assert_eq(alice_entry["rank"], 1)
    assert_eq(bob_entry["completedCount"], 1)
    assert_eq(bob_entry["rank"], 2)
    assert_true("tasks" not in alice_entry)
    assert_true(all(e.get("email") is None for e in entries), "Unauthenticated /api/leaderboard must mask user emails")

    _, _, lb_all = http_req("GET", "/api/leaderboard?scope=all")
    assert_eq(lb_all["data"]["scope"], "all")
    assert_true(lb_all["data"]["totalCompleted"] >= lb_data["totalCompleted"])

    alice_uid = alice_entry["userId"]
    _, _, p1 = http_req("GET", f"/api/leaderboard/{alice_uid}/tasks?projectId=demo&begin=0&count=1")
    assert_eq(p1["data"]["begin"], 0)
    assert_eq(p1["data"]["count"], 1)
    assert_eq(p1["data"]["totalSize"], 2)
    assert_eq(len(p1["data"]["list"]), 1)

    _, _, p2 = http_req("GET", f"/api/leaderboard/{alice_uid}/tasks?projectId=demo&begin=1&count=1")
    assert_eq(p2["data"]["begin"], 1)
    assert_eq(p2["data"]["count"], 1)
    assert_eq(p2["data"]["totalSize"], 2)
    assert_eq(len(p2["data"]["list"]), 1)
    codes = {p1["data"]["list"][0]["cardCode"], p2["data"]["list"][0]["cardCode"]}
    assert_eq(codes, {"C01", "C02"})

    http_req("GET", "/api/leaderboard/999999/tasks", expect_statuses=(404,))
    _, _, mon = http_req("GET", "/api/monitor?range=1h")
    mon_data = mon["data"]
    assert_true(mon_data["bucket"] >= 15 and len(mon_data["nodes"]) >= 1)
    assert_true("operations" not in mon_data, "/api/monitor must be decoupled from operations")
    cur0 = mon_data["nodes"][0]["current"]
    assert_true(
        (cur0.get("rx") is None or cur0["rx"] >= 0) and (cur0.get("tx") is None or cur0["tx"] >= 0),
        f"Invalid network telemetry in /api/monitor: {cur0}"
    )
    assert_true(
        "unassignedJobs" not in mon_data and "idleClaims" not in mon_data,
        f"Slimmed /api/monitor must omit unassignedJobs/idleClaims: {list(mon_data.keys())}",
    )
    assert_true(
        all(n.get("ip") is None and "hostname" not in n and "recentJobs" not in n for n in mon_data["nodes"]),
        f"Unauthenticated /api/monitor must mask ip and omit hostname/recentJobs: {mon_data['nodes']}",
    )

    with urllib.request.urlopen(urllib.request.Request(BASE_URL + "/api/events?projectId=demo"), timeout=5) as sse_resp:
        sse_lines = []
        for _ in range(6):
            raw_line = sse_resp.readline().decode("utf-8", errors="replace").strip()
            sse_lines.append(raw_line)
            if raw_line.startswith("data:"):
                break
        sse_text = "\n".join(sse_lines)
        assert_true("event: connected" in sse_text or "data:" in sse_text, f"Unexpected SSE payload: {sse_text}")

    _, _, idx_html = http_req("GET", "/", raw_bytes=True)
    assert_true(b"<title>Voirilean" in idx_html or b"root" in idx_html)
    dev_chunks = list((FRONTEND_DIST / "chunks").glob("*development*"))
    assert_eq(dev_chunks, [], f"Production frontend/dist/chunks must not contain development chunks: {dev_chunks}")
    record("T8", "panel_multiproject_monitor_and_static_ok", True)


def test_t9_genesis_terminal_approval_lifecycle(users_ctx):
    alice_uuid = users_ctx["alice"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    _, _, p = http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "e2e-flow",
        "title": "Genesis to Terminal E2E",
        "goal": "Formalize and prove 2 + 2 = 4",
        "leanToolchain": TOOLCHAIN_NAME,
    }, expect_statuses=(201,))

    def e2e_ready():
        _, _, w = http_req("GET", "/api/monitor?range=1h&projectId=e2e-flow", token=admin_tok)
        nodes = {n["nodeName"]: n for n in w["data"]["nodes"]}
        return nodes.get("worker-diag", {}).get("runtimeMatched") and nodes.get("worker-accept", {}).get("runtimeMatched")

    wait_for("workers ready for e2e-flow", e2e_ready, timeout_sec=30.0)

    _, _, gs = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "e2e-flow", "cardId": "GENESIS"}, expect_statuses=(201,))
    g_sid = gs["data"]["sessionId"]
    # GENESIS cannot call /finish
    http_req("POST", f"/work/session/{g_sid}/finish", user_uuid=alice_uuid, body={"review": "nope"}, expect_statuses=(400,))

    # submit_terminal -> TERMINAL_TYPECHECK -> TERMINAL created as PENDING_APPROVAL
    _, _, st_res = http_req("POST", f"/work/session/{g_sid}/submit_terminal", user_uuid=alice_uuid, body={
        "title": "Ultimate Target",
        "description": "Prove E2eFlow.Specs.Goal.target_stmt",
        "ownedPaths": ["src/E2eFlow/Impl/MainTheorem.lean"],
        "specFiles": {"src/E2eFlow/Specs/Goal.lean": "namespace E2eFlow.Specs.Goal\ndef target_stmt : Prop := 2 + 2 = 4\nend E2eFlow.Specs.Goal\n"},
        "stubFiles": {"src/E2eFlow/Impl/MainTheorem.lean": "import E2eFlow.Specs.Goal\nnamespace E2eFlow.Impl.MainTheorem\ntheorem main_proof : E2eFlow.Specs.Goal.target_stmt := sorry\nend E2eFlow.Impl.MainTheorem\n"},
        "targetCode": "import E2eFlow.Specs.Goal\nimport E2eFlow.Impl.MainTheorem\n\ntheorem verify_terminal : E2eFlow.Specs.Goal.target_stmt := E2eFlow.Impl.MainTheorem.main_proof\n",
        "review": "Formalized goal into E2eFlow.Specs.Goal.target_stmt",
    }, expect_statuses=(202,))
    _, diag = wait_job(g_sid, alice_uuid, st_res["data"]["typecheckJobId"])
    assert_eq(diag["state"], "PASSED")
    assert_eq(diag["kind"], "TERMINAL_TYPECHECK")

    _, _, term_before = http_req("GET", "/work/card/TERMINAL?projectId=e2e-flow", user_uuid=alice_uuid)
    assert_eq(term_before["data"]["status"], "PENDING_APPROVAL")
    http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "e2e-flow", "cardId": "TERMINAL"}, expect_statuses=(409,))

    # Admin approves TERMINAL
    http_req("POST", "/api/cards/TERMINAL/approve?projectId=e2e-flow", token=admin_tok, body={"approved": True})
    _, _, term_after = http_req("GET", "/work/card/TERMINAL?projectId=e2e-flow", user_uuid=alice_uuid)
    assert_eq(term_after["data"]["status"], "READY")

    # Claim & solve TERMINAL -> Project becomes COMPLETED
    _, _, ts = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "e2e-flow", "cardId": "TERMINAL"}, expect_statuses=(201,))
    t_sid = ts["data"]["sessionId"]
    http_req("POST", f"/work/session/{t_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/E2eFlow/Impl/MainTheorem.lean",
        "content": "import E2eFlow.Specs.Goal\n\nnamespace E2eFlow.Impl.MainTheorem\ntheorem main_proof : E2eFlow.Specs.Goal.target_stmt := rfl\nend E2eFlow.Impl.MainTheorem\n",
    })
    http_req("POST", f"/work/session/{t_sid}/write_file", user_uuid=alice_uuid, body={"path": "notes/TERMINAL.tex", "content": "Proof by rfl."})
    _, _, fin_t = http_req("POST", f"/work/session/{t_sid}/finish", user_uuid=alice_uuid, body={"review": "Ultimate target proved cleanly"}, expect_statuses=(202,))
    _, acc_t = wait_job(t_sid, alice_uuid, fin_t["data"]["jobId"])
    assert_eq(acc_t["state"], "PASSED")

    _, _, projs_after = http_req("GET", "/api/projects")
    proj_after = next(p for p in projs_after["data"]["projects"] if p["id"] == "e2e-flow")
    assert_eq(proj_after["status"], "COMPLETED")
    record("T9", "genesis_to_terminal_approval_and_project_completed", True)


def test_t10_split_single_sink_dag_and_stubs(users_ctx):
    alice_uuid = users_ctx["alice"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "split-proj", "title": "Split DAG Test", "goal": "Test single-sink DAG splitting", "leanToolchain": TOOLCHAIN_NAME
    }, expect_statuses=(201,))
    wait_for(
        "workers ready for split-proj",
        lambda: all(n["runtimeMatched"] for n in http_req("GET", "/api/monitor?range=1h&projectId=split-proj", token=admin_tok)[2]["data"]["nodes"] if n["nodeName"] in ("worker-diag", "worker-accept")),
        timeout_sec=30.0,
    )
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "split-proj", "code": "ROOT_P", "title": "Root Problem",
        "ownedPaths": ["src/SplitProj/Impl/Root.lean"], "targetCode": "import SplitProj.Impl.Root\ntheorem verify_root : 1 = 1 ∧ 2 = 2 := SplitProj.Impl.Root.ans\n",
    }, expect_statuses=(201,))

    _, _, rs = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "split-proj", "cardId": "ROOT_P"}, expect_statuses=(201,))
    r_sid = rs["data"]["sessionId"]

    # Invalid DAG (dangling second sink S2 / missing from rewireParentDependsOn) rejected with 400
    http_req("POST", f"/work/session/{r_sid}/split", user_uuid=alice_uuid, body={
        "children": [
            {"code": "S1", "title": "Sub 1", "ownedPaths": ["src/SplitProj/Impl/S1.lean"], "targetCode": "example : True := trivial"},
            {"code": "S2", "title": "Sub 2", "ownedPaths": ["src/SplitProj/Impl/S2.lean"], "targetCode": "example : True := trivial"},
        ],
        "rewireParentDependsOn": ["S1"],
    }, expect_statuses=(400,))

    # Valid flat proof-carrying split with Specs + temporary stubFiles + reductionFiles
    _, _, sp_res = http_req("POST", f"/work/session/{r_sid}/split", user_uuid=alice_uuid, body={
        "children": [
            {
                "code": "S1", "title": "Lemma 1", "dependsOn": [],
                "ownedPaths": ["src/SplitProj/Impl/S1.lean"],
                "targetCode": "import SplitProj.Specs.SplitSpec\nimport SplitProj.Impl.S1\ntheorem v_s1 : SplitProj.Specs.SplitSpec.P1 := SplitProj.Impl.S1.p1\n",
            },
            {
                "code": "S2", "title": "Lemma 2", "dependsOn": [],
                "ownedPaths": ["src/SplitProj/Impl/S2.lean"],
                "targetCode": "import SplitProj.Specs.SplitSpec\nimport SplitProj.Impl.S2\ntheorem v_s2 : SplitProj.Specs.SplitSpec.P2 := SplitProj.Impl.S2.p2\n",
            },
        ],
        "rewireParentDependsOn": ["S1", "S2"],
        "specFiles": {"src/SplitProj/Specs/SplitSpec.lean": "namespace SplitProj.Specs.SplitSpec\ndef P1 : Prop := 1 = 1\ndef P2 : Prop := 2 = 2\nend SplitProj.Specs.SplitSpec\n"},
        "stubFiles": {
            "src/SplitProj/Impl/S1.lean": "import SplitProj.Specs.SplitSpec\nnamespace SplitProj.Impl.S1\ntheorem p1 : SplitProj.Specs.SplitSpec.P1 := sorry\nend SplitProj.Impl.S1\n",
            "src/SplitProj/Impl/S2.lean": "import SplitProj.Specs.SplitSpec\nnamespace SplitProj.Impl.S2\ntheorem p2 : SplitProj.Specs.SplitSpec.P2 := sorry\nend SplitProj.Impl.S2\n",
        },
        "reductionFiles": {
            "src/SplitProj/Impl/Root.lean": "import SplitProj.Impl.S1\nimport SplitProj.Impl.S2\nnamespace SplitProj.Impl.Root\ntheorem ans : 1 = 1 ∧ 2 = 2 := And.intro SplitProj.Impl.S1.p1 SplitProj.Impl.S2.p2\nend SplitProj.Impl.Root\n",
            "notes/ROOT_P.tex": "Reduction of ROOT_P from S1 and S2.",
        },
    }, expect_statuses=(202,))
    _, diag = wait_job(r_sid, alice_uuid, sp_res["data"]["typecheckJobId"])
    assert_eq(diag["state"], "PASSED")

    # Verify Specs committed to mainline, stubFiles NOT in mainline, S1/S2 READY, ROOT_P BLOCKED
    _, _, sp_files = http_req("GET", "/api/projects/split-proj/files", token=admin_tok)
    sp_paths = {e["path"] for e in sp_files["data"]}
    assert_true("src/SplitProj/Specs/SplitSpec.lean" in sp_paths)
    assert_true("src/SplitProj/Impl/S1.lean" not in sp_paths, "Temporary stubFiles must NEVER persist to mainline")
    assert_eq(http_req("GET", "/work/card/S1?projectId=split-proj", user_uuid=alice_uuid)[2]["data"]["status"], "READY")
    assert_eq(http_req("GET", "/work/card/S2?projectId=split-proj", user_uuid=alice_uuid)[2]["data"]["status"], "READY")
    assert_eq(http_req("GET", "/work/card/ROOT_P?projectId=split-proj", user_uuid=alice_uuid)[2]["data"]["status"], "BLOCKED")
    record("T10", "split_single_sink_dag_typecheck_and_non_persisted_stubs", True)


def test_t11_invalid_statement_rollback_preserves_completed(users_ctx):
    alice_uuid = users_ctx["alice"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "rb-proj", "title": "Rollback Test", "goal": "Test threshold rollback preserving COMPLETED sibling", "leanToolchain": TOOLCHAIN_NAME
    }, expect_statuses=(201,))
    wait_for(
        "workers ready for rb-proj",
        lambda: all(n["runtimeMatched"] for n in http_req("GET", "/api/monitor?range=1h&projectId=rb-proj", token=admin_tok)[2]["data"]["nodes"] if n["nodeName"] in ("worker-diag", "worker-accept")),
        timeout_sec=30.0,
    )
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "rb-proj", "code": "P0", "title": "Parent P0",
        "ownedPaths": ["src/RbProj/Impl/P0.lean"], "targetCode": "import RbProj.Impl.P0\ntheorem verify_p0 : 1 = 1 ∧ 2 = 2 := RbProj.Impl.P0.ok\n",
    }, expect_statuses=(201,))

    _, _, ps = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "rb-proj", "cardId": "P0"}, expect_statuses=(201,))
    p_sid = ps["data"]["sessionId"]
    _, _, sp = http_req("POST", f"/work/session/{p_sid}/split", user_uuid=alice_uuid, body={
        "children": [
            {"code": "DONE_A", "title": "Valid Child A", "ownedPaths": ["src/RbProj/Impl/DoneA.lean"], "targetCode": "import RbProj.Impl.DoneA\ntheorem va : 1 = 1 := RbProj.Impl.DoneA.a\n"},
            {"code": "BAD_B", "title": "Broken Child B", "ownedPaths": ["src/RbProj/Impl/BadB.lean"], "targetCode": "import RbProj.Impl.BadB\ntheorem vb : 1 = 2 := RbProj.Impl.BadB.b\n"},
            {"code": "SIB_C", "title": "Sibling Child C", "ownedPaths": ["src/RbProj/Impl/SibC.lean"], "targetCode": "import RbProj.Impl.SibC\ntheorem vc : 2 = 2 := RbProj.Impl.SibC.c\n"},
        ],
        "rewireParentDependsOn": ["DONE_A", "BAD_B", "SIB_C"],
        "stubFiles": {
            "src/RbProj/Impl/DoneA.lean": "namespace RbProj.Impl.DoneA\ntheorem a : 1 = 1 := sorry\nend RbProj.Impl.DoneA\n",
            "src/RbProj/Impl/BadB.lean": "namespace RbProj.Impl.BadB\ntheorem b : 1 = 2 := sorry\nend RbProj.Impl.BadB\n",
            "src/RbProj/Impl/SibC.lean": "namespace RbProj.Impl.SibC\ntheorem c : 2 = 2 := sorry\nend RbProj.Impl.SibC\n",
        },
        "reductionFiles": {
            "src/RbProj/Impl/P0.lean": "import RbProj.Impl.DoneA\nimport RbProj.Impl.SibC\nnamespace RbProj.Impl.P0\ntheorem ok : 1 = 1 ∧ 2 = 2 := And.intro RbProj.Impl.DoneA.a RbProj.Impl.SibC.c\nend RbProj.Impl.P0\n",
            "notes/P0.tex": "Reduction of P0 from DONE_A and SIB_C.",
        },
    }, expect_statuses=(202,))
    assert_eq(wait_job(p_sid, alice_uuid, sp["data"]["typecheckJobId"])[1]["state"], "PASSED")

    # Complete DONE_A first so it lands in mainline
    _, _, sa = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "rb-proj", "cardId": "DONE_A"}, expect_statuses=(201,))
    a_sid = sa["data"]["sessionId"]
    http_req("POST", f"/work/session/{a_sid}/write_file", user_uuid=alice_uuid, body={"path": "src/RbProj/Impl/DoneA.lean", "content": "namespace RbProj.Impl.DoneA\ntheorem a : 1 = 1 := rfl\nend RbProj.Impl.DoneA\n"})
    http_req("POST", f"/work/session/{a_sid}/write_file", user_uuid=alice_uuid, body={"path": "notes/DONE_A.tex", "content": "Proved a : 1 = 1."})
    _, _, fin_a = http_req("POST", f"/work/session/{a_sid}/finish", user_uuid=alice_uuid, body={"review": "DONE_A completed"}, expect_statuses=(202,))
    assert_eq(wait_job(a_sid, alice_uuid, fin_a["data"]["jobId"])[1]["state"], "PASSED")

    # On BAD_B: short INVALID_STATEMENT rejected (400), then 3 valid >=20 char reports trigger targeted ERROR (preserving flat sibling SIB_C!)
    for attempt in range(3):
        _, _, sb = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "rb-proj", "cardId": "BAD_B"}, expect_statuses=(201,))
        b_sid = sb["data"]["sessionId"]
        if attempt == 0:
            http_req("POST", f"/work/session/{b_sid}/giveup", user_uuid=alice_uuid, body={"reasonType": "INVALID_STATEMENT", "reason": "short"}, expect_statuses=(400,))
        _, _, gu = http_req("POST", f"/work/session/{b_sid}/giveup", user_uuid=alice_uuid, body={
            "reasonType": "INVALID_STATEMENT",
            "reason": f"Attempt {attempt + 1}: goal 1 = 2 is contradictory",
            "evidence": "In Peano arithmetic 1 != 2 holds by Nat.noConfusion; theorem target is false.",
        })
        if attempt < 2:
            assert_eq(gu["data"]["rollbackTriggered"], False)
        else:
            assert_eq(gu["data"]["rollbackTriggered"], True)
            assert_true("BAD_B" in gu["data"]["revertedCardIds"])
            assert_true("SIB_C" not in gu["data"]["revertedCardIds"], "Flat sibling SIB_C must not be cascaded on BAD_B error")
            assert_true("DONE_A" not in gu["data"]["revertedCardIds"])

    # Verify targeted rollback: DONE_A stays COMPLETED, BAD_B is ERROR, independent flat sibling SIB_C stays READY
    assert_eq(http_req("GET", "/work/card/DONE_A?projectId=rb-proj", user_uuid=alice_uuid)[2]["data"]["status"], "COMPLETED")
    bad_b_detail = http_req("GET", "/work/card/BAD_B?projectId=rb-proj", user_uuid=alice_uuid)[2]["data"]
    assert_eq(bad_b_detail["status"], "ERROR")
    assert_eq(bad_b_detail["invalidStatementStreak"], 3)
    assert_true("1 = 2" in bad_b_detail["targetCode"], "Agent must still be able to read ERROR child's targetCode")
    bad_b_invalids = [fb for fb in bad_b_detail["feedbacks"] if fb["kind"] == "INVALID_STATEMENT"]
    assert_eq(len(bad_b_invalids), 3)
    assert_true(all(not fb["resolvedByRollback"] for fb in bad_b_invalids), "ERROR card INVALID_STATEMENT feedbacks must stay unresolved")
    _, _, bad_b_panel = http_req("GET", "/api/cards/BAD_B/detail?projectId=rb-proj", token=admin_tok)
    assert_eq(bad_b_panel["data"]["giveUpStats"]["invalidStatementUnresolved"], 3)
    _, _, bad_b_doc = http_req("GET", "/work/project/rb-proj/doc?path=src/Targets/BAD_B.lean", user_uuid=alice_uuid)
    assert_true("1 = 2" in bad_b_doc["data"]["content"], "Agent must be able to read ERROR target via /doc")
    assert_eq(http_req("GET", "/work/card/SIB_C?projectId=rb-proj", user_uuid=alice_uuid)[2]["data"]["status"], "READY")

    # Explicit admin rollback_split cancels remaining sibling SIB_C and unlocks P0 to READY while keeping DONE_A COMPLETED
    http_req("POST", "/api/admin/cards/BAD_B/rollback?projectId=rb-proj", token=admin_tok, body={"action": "rollback_split", "reason": "Rollback entire split"}, expect_statuses=(200,))
    assert_eq(http_req("GET", "/work/card/SIB_C?projectId=rb-proj", user_uuid=alice_uuid)[2]["data"]["status"], "CANCELED")
    p0 = http_req("GET", "/work/card/P0?projectId=rb-proj", user_uuid=alice_uuid)[2]["data"]
    assert_eq(p0["status"], "READY")
    p0_dep_map = {d["code"]: d["status"] for d in p0["dependsOn"]}
    assert_eq(p0_dep_map, {"DONE_A": "COMPLETED", "BAD_B": "ERROR", "SIB_C": "CANCELED"}, f"P0.dependsOn must retain failed split visibility: {p0_dep_map}")
    assert_true(any(fb["kind"] == "ROLLBACK_NOTICE" and "BAD_B" in fb["message"] and "DONE_A" in fb["message"] and "Nat.noConfusion" in fb["message"] for fb in p0["feedbacks"]))
    _, _, rb_files = http_req("GET", "/api/projects/rb-proj/files", token=admin_tok)
    assert_true(any(e["path"] == "src/RbProj/Impl/DoneA.lean" for e in rb_files["data"]))

    # Verify P0 can now be claimed and finished directly even though dependsOn contains ERROR & CANCELED cards!
    _, _, ps2 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "rb-proj", "cardId": "P0"}, expect_statuses=(201,))
    p0_sid2 = ps2["data"]["sessionId"]
    http_req("POST", f"/work/session/{p0_sid2}/write_file", user_uuid=alice_uuid, body={"path": "src/RbProj/Impl/P0.lean", "content": "namespace RbProj.Impl.P0\ntheorem ok : 1 = 1 ∧ 2 = 2 := And.intro rfl rfl\nend RbProj.Impl.P0\n"})
    http_req("POST", f"/work/session/{p0_sid2}/write_file", user_uuid=alice_uuid, body={"path": "notes/P0.tex", "content": "Proved P0 directly after BAD_B ERROR and SIB_C CANCELED."})
    _, _, fin_p0 = http_req("POST", f"/work/session/{p0_sid2}/finish", user_uuid=alice_uuid, body={"review": "Completed P0 directly."}, expect_statuses=(202,))
    assert_eq(wait_job(p0_sid2, alice_uuid, fin_p0["data"]["jobId"])[1]["state"], "PASSED")
    assert_eq(http_req("GET", "/work/card/P0?projectId=rb-proj", user_uuid=alice_uuid)[2]["data"]["status"], "COMPLETED")
    record("T11", "invalid_statement_rollback_preserves_completed_siblings", True)


def test_t13_genesis_spec_split_and_approval_context(users_ctx):
    alice_uuid = users_ctx["alice"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "spec-split", "title": "Genesis SPEC Split Test", "goal": "Formalize layered Specs then submit TERMINAL", "leanToolchain": TOOLCHAIN_NAME
    }, expect_statuses=(201,))
    wait_for(
        "workers ready for spec-split",
        lambda: all(n["runtimeMatched"] for n in http_req("GET", "/api/monitor?range=1h&projectId=spec-split", token=admin_tok)[2]["data"]["nodes"] if n["nodeName"] in ("worker-diag", "worker-accept")),
        timeout_sec=30.0,
    )

    _, _, gs = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "spec-split", "cardId": "GENESIS"}, expect_statuses=(201,))
    g_sid = gs["data"]["sessionId"]

    # GENESIS -> PROOF must be rejected (400)
    http_req("POST", f"/work/session/{g_sid}/split", user_uuid=alice_uuid, body={
        "children": [
            {"code": "BAD_P", "title": "Bad Proof", "kind": "PROOF", "ownedPaths": ["src/SpecSplit/Impl/BadP.lean"], "targetCode": "example : True := trivial"}
        ],
        "rewireParentDependsOn": ["BAD_P"],
    }, expect_statuses=(400,))

    # GENESIS -> SPEC (D01) with temporary src/SpecSplit/Specs/Defs.lean stub containing sorry
    _, _, sp = http_req("POST", f"/work/session/{g_sid}/split", user_uuid=alice_uuid, body={
        "children": [
            {
                "code": "D01",
                "title": "Define TargetObject in Specs",
                "kind": "SPEC",
                "priority": 1500,
                "ownedPaths": ["src/SpecSplit/Specs/Defs.lean"],
                "targetCode": "import SpecSplit.Specs.Defs\n\ntheorem verify_d01 : SpecSplit.Specs.Defs.TargetObj 0 := SpecSplit.Specs.Defs.zero_ok\n",
            }
        ],
        "rewireParentDependsOn": ["D01"],
        "stubFiles": {
            "src/SpecSplit/Specs/Defs.lean": "namespace SpecSplit.Specs.Defs\ndef TargetObj (n : Nat) : Prop := n = 0\ntheorem zero_ok : TargetObj 0 := sorry\nend SpecSplit.Specs.Defs\n"
        },
    }, expect_statuses=(202,))
    _, diag = wait_job(g_sid, alice_uuid, sp["data"]["typecheckJobId"])
    assert_eq(diag["state"], "PASSED")

    # D01 is READY, GENESIS is BLOCKED, stub src/SpecSplit/Specs/Defs.lean did NOT persist to mainline
    _, _, pre_files = http_req("GET", "/api/projects/spec-split/files", token=admin_tok)
    assert_true(not any(e["path"] == "src/SpecSplit/Specs/Defs.lean" for e in pre_files["data"]), "Temporary SPEC stub must NOT persist to mainline")
    assert_eq(http_req("GET", "/work/card/D01?projectId=spec-split", user_uuid=alice_uuid)[2]["data"]["status"], "READY")
    assert_eq(http_req("GET", "/work/card/GENESIS?projectId=spec-split", user_uuid=alice_uuid)[2]["data"]["status"], "BLOCKED")

    # Claim D01 (SPEC): writing unowned Spec rejected (403); writing real sorry-free SpecSplit.Specs.Defs.lean + notes/D01.tex succeeds
    _, _, ds = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "spec-split", "cardId": "D01"}, expect_statuses=(201,))
    d_sid = ds["data"]["sessionId"]
    http_req("POST", f"/work/session/{d_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/SpecSplit/Specs/Other.lean", "content": "-- unauthorized\n"
    }, expect_statuses=(403,))
    http_req("POST", f"/work/session/{d_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/SpecSplit/Specs/Defs.lean",
        "content": "namespace SpecSplit.Specs.Defs\ndef TargetObj (n : Nat) : Prop := n = 0\ntheorem zero_ok : TargetObj 0 := rfl\nend SpecSplit.Specs.Defs\n",
    })
    http_req("POST", f"/work/session/{d_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "notes/D01.tex",
        "content": "Defined SpecSplit.Specs.Defs.TargetObj and proved zero_ok.",
    })
    _, _, fin_d = http_req("POST", f"/work/session/{d_sid}/finish", user_uuid=alice_uuid, body={"review": "Completed SPEC card D01 cleanly"}, expect_statuses=(202,))
    _, acc_d = wait_job(d_sid, alice_uuid, fin_d["data"]["jobId"])
    assert_eq(acc_d["state"], "PASSED")

    # D01 is COMPLETED -> GENESIS automatically unblocked back to READY
    assert_eq(http_req("GET", "/work/card/D01?projectId=spec-split", user_uuid=alice_uuid)[2]["data"]["status"], "COMPLETED")
    assert_eq(http_req("GET", "/work/card/GENESIS?projectId=spec-split", user_uuid=alice_uuid)[2]["data"]["status"], "READY")

    # Re-claim GENESIS and submit_terminal importing SpecSplit.Specs.Defs
    _, _, gs2 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "spec-split", "cardId": "GENESIS"}, expect_statuses=(201,))
    g2_sid = gs2["data"]["sessionId"]
    _, _, st2 = http_req("POST", f"/work/session/{g2_sid}/submit_terminal", user_uuid=alice_uuid, body={
        "title": "Ultimate Target Using SpecSplit.Specs.Defs",
        "description": "Prove main goal using D01's SpecSplit.Specs.Defs",
        "ownedPaths": ["src/SpecSplit/Impl/MainGoal.lean"],
        "stubFiles": {
            "src/SpecSplit/Impl/MainGoal.lean": "import SpecSplit.Specs.Defs\nnamespace SpecSplit.Impl.MainGoal\ntheorem goal_ok : SpecSplit.Specs.Defs.TargetObj 0 := sorry\nend SpecSplit.Impl.MainGoal\n"
        },
        "targetCode": "import SpecSplit.Specs.Defs\nimport SpecSplit.Impl.MainGoal\n\ntheorem verify_terminal : SpecSplit.Specs.Defs.TargetObj 0 := SpecSplit.Impl.MainGoal.goal_ok\n",
        "review": "Composed TERMINAL using prerequisite SPEC card D01",
    }, expect_statuses=(202,))
    _, diag2 = wait_job(g2_sid, alice_uuid, st2["data"]["typecheckJobId"])
    assert_eq(diag2["state"], "PASSED")

    # Verify approval-context API returns targetFile + specFiles + specCards, and /files includes virtual src/Targets/TERMINAL.lean
    _, _, app_ctx = http_req("GET", "/api/cards/TERMINAL/approval-context?projectId=spec-split", token=admin_tok)
    assert_eq(app_ctx["data"]["targetFile"]["path"], "src/Targets/TERMINAL.lean")
    assert_true("SpecSplit.Impl.MainGoal.goal_ok" in app_ctx["data"]["targetFile"]["content"])
    assert_true(any(sf["path"] == "src/SpecSplit/Specs/Defs.lean" for sf in app_ctx["data"]["specFiles"]))
    assert_true(any(sc["code"] == "D01" and sc["status"] == "COMPLETED" for sc in app_ctx["data"]["specCards"]))

    _, _, all_files = http_req("GET", "/api/projects/spec-split/files", token=admin_tok)
    paths_map = {e["path"]: e for e in all_files["data"]}
    assert_true("src/Targets/TERMINAL.lean" in paths_map and paths_map["src/Targets/TERMINAL.lean"]["owned"] is False)
    assert_true("src/SpecSplit/Specs/Defs.lean" in paths_map and paths_map["src/SpecSplit/Specs/Defs.lean"]["owned"] is False)
    _, _, raw_term = http_req("GET", "/api/project/doc/raw?projectId=spec-split&path=src/Targets/TERMINAL.lean", token=admin_tok, raw_bytes=True)
    assert_true(b"verify_terminal" in raw_term)

    # Approve and finish TERMINAL -> project COMPLETED
    http_req("POST", "/api/cards/TERMINAL/approve?projectId=spec-split", token=admin_tok, body={"approved": True, "reason": "Reviewed SpecSplit.Specs.Defs and TERMINAL"})
    _, _, ts = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "spec-split", "cardId": "TERMINAL"}, expect_statuses=(201,))
    t_sid = ts["data"]["sessionId"]
    http_req("POST", f"/work/session/{t_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/SpecSplit/Impl/MainGoal.lean",
        "content": "import SpecSplit.Specs.Defs\nnamespace SpecSplit.Impl.MainGoal\ntheorem goal_ok : SpecSplit.Specs.Defs.TargetObj 0 := SpecSplit.Specs.Defs.zero_ok\nend SpecSplit.Impl.MainGoal\n",
    })
    http_req("POST", f"/work/session/{t_sid}/write_file", user_uuid=alice_uuid, body={"path": "notes/TERMINAL.tex", "content": "Proved using Specs.Defs.zero_ok."})
    _, _, fin_t = http_req("POST", f"/work/session/{t_sid}/finish", user_uuid=alice_uuid, body={"review": "Completed TERMINAL using D01 definitions"}, expect_statuses=(202,))
    _, acc_t = wait_job(t_sid, alice_uuid, fin_t["data"]["jobId"])
    assert_eq(acc_t["state"], "PASSED")
    _, _, spec_projs = http_req("GET", "/api/projects")
    spec_proj = next(p for p in spec_projs["data"]["projects"] if p["id"] == "spec-split")
    assert_eq(spec_proj["status"], "COMPLETED")
    record("T13", "genesis_spec_split_and_approval_context", True)


def test_t12_zero_worker_resilience_and_bounded_cli(users_ctx):
    ws_dir: Path = users_ctx["alice"]["wsDir"]
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_uuid = users_ctx["bob"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    # Stop all workers -> 0 workers online!
    for wname in ["worker-diag", "worker-accept", "worker-unready"]:
        stop_daemon(wname)

    run_vl(ws_dir, ["start", "--project", "demo", "C_TMO"])
    _, _, st_before = http_req("GET", "/work/card/C_TMO?projectId=demo", user_uuid=alice_uuid)
    sid = st_before["data"]["activeSession"]["sessionId"]

    _, _, chk = http_req("POST", f"/work/session/{sid}/check", user_uuid=alice_uuid, body={"kind": "CHECK"}, expect_statuses=(202,))
    assert_eq(chk["data"]["state"], "QUEUED")
    assert_true(bool(chk["data"].get("warning")), "Expected zero-worker warning on check response")
    job_id = chk["data"]["jobId"]

    # While job is QUEUED (deterministic with 0 workers), verify Lean-only worker manifest excludes docs/keep.pdf & OVERVIEW.md
    queued_manifest = json.loads(psql_query(f"SELECT manifest_json::text FROM jobs WHERE id = '{job_id}'::uuid;"))
    assert_true("lean-toolchain" in queued_manifest and "src/Demo/Impl/FeatureA.lean" in queued_manifest, f"Queued worker manifest missing Lean files: {queued_manifest}")
    assert_true("docs/keep.pdf" not in queued_manifest, "Worker manifest must NOT include docs/keep.pdf")
    assert_true("OVERVIEW.md" not in queued_manifest, "Worker manifest must NOT include OVERVIEW.md")

    _, _, ops = http_req("GET", "/api/operations")
    assert_true(len(ops["data"]["warnings"]) >= 1, "Expected warnings on /api/operations when 0 workers online")

    # Verify CLI --wait --timeout 2 exits cleanly with 124 and leaves backend job QUEUED
    rc, _, err_txt = run_vl(ws_dir, ["log", "--session", sid, "--job", job_id, "--follow", "--timeout", "2"], expect_ok=False)
    assert_eq(rc, 124, f"CLI --timeout must return exit code 124 (got {rc}): {err_txt}")
    assert_true("Timed out after 2s" in err_txt)

    _, _, sess_after = http_req("GET", f"/work/session/{sid}/status", user_uuid=alice_uuid)
    assert_eq(sess_after["data"]["state"], "ACTIVE")
    assert_eq(sess_after["data"]["jobs"][0]["state"], "QUEUED", "CLI timeout must not cancel backend queued job")

    # Verify admin force_close on a session cancels its queued job and leaves duration_ms NULL
    _, _, s_cancel = http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "proj2", "cardId": "P2_C01"}, expect_statuses=(201,))
    c_sid = s_cancel["data"]["sessionId"]
    _, _, c_chk = http_req("POST", f"/work/session/{c_sid}/check", user_uuid=bob_uuid, body={"kind": "CHECK"}, expect_statuses=(202,))
    c_job_id = c_chk["data"]["jobId"]
    _, _, fc_res = http_req("POST", f"/api/admin/sessions/{c_sid}/force_close", token=admin_tok, body={"reason": "admin force close cancel test"})
    assert_eq(fc_res["data"]["cancelledJobs"], 1)
    cancelled_dur = psql_query(f"SELECT COALESCE(duration_ms::text, 'NULL') FROM jobs WHERE id = '{c_job_id}'::uuid;")
    assert_eq(cancelled_dur, "NULL", f"Cancelled QUEUED job must have NULL duration_ms, got {cancelled_dur}")

    record("T12", "zero_worker_queue_warning_and_cli_exit_124", True)
    return sid, job_id


def test_t14_builtin_central_executor_and_force_giveup(users_ctx, t12_sid: str, t12_job_id: str):
    alice_uuid = users_ctx["alice"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    _, _, wres = http_req("GET", "/api/monitor?range=1h&projectId=demo", token=admin_tok)
    central_node = next(n for n in wres["data"]["nodes"] if n.get("isBuiltinCentral") is True)
    central_id = central_node["id"]

    # Re-enable built-in central with 0 remote workers online -> must pick up and pass T12's queued CHECK!
    http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={
        "enabled": True,
        "trusted": True,
        "allowDiagnostic": True,
        "allowTypecheck": True,
        "allowAcceptance": True,
        "preferRemoteForDiagnostic": True,
    })
    _, diag = wait_job(t12_sid, alice_uuid, t12_job_id, timeout_sec=90.0)
    assert_eq(diag["state"], "PASSED")
    assert_eq(diag["workerNodeName"], "central")

    # Verify /api/monitor has exactly ONE isBuiltinCentral node using its real WorkerNodeId UUID with real hardware memory & disk
    _, _, mon = http_req("GET", "/api/monitor?range=1h", token=admin_tok)
    central_cards = [n for n in mon["data"]["nodes"] if n.get("isBuiltinCentral") is True]
    assert_eq(len(central_cards), 1, f"Expected single central card in /api/monitor, got {len(central_cards)}")
    assert_eq(central_cards[0]["id"], central_id, "Monitor central node id must match real WorkerNodeId UUID")
    assert_true(central_cards[0]["capacity"]["memoryTotal"] > 0)
    assert_true(central_cards[0]["capacity"]["diskTotal"] > 0)

    # Verify /api/queue-metrics nodeStats has single "central" entry
    _, _, qm = http_req("GET", "/api/queue-metrics", token=admin_tok)
    node_stats = qm["data"]["windows"]["24"]["nodeStats"]
    assert_eq(sum(1 for n in node_stats if n["nodeName"] == "central"), 1)

    # Verify Admin force-Giveup on active session releases C_TMO back to READY
    _, _, fc = http_req("POST", f"/api/admin/sessions/{t12_sid}/force_close", token=admin_tok, body={"reason": "Force giveup from operations panel"})
    assert_eq(fc["data"]["state"], "GIVEN_UP")
    assert_eq(http_req("GET", "/work/card/C_TMO?projectId=demo", user_uuid=alice_uuid)[2]["data"]["status"], "READY")
    record("T14", "builtin_central_executor_and_force_giveup", True)


def test_t15_maintenance_card_target_repair_and_recovery(users_ctx):
    alice_id = users_ctx["alice"]["id"]
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_uuid = users_ctx["bob"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]
    admin_uuid = users_ctx["admin"]["uuid"]

    # 1. Non-admin cannot create MAINTENANCE card via /work/cards (must strictly return 403)
    http_req("POST", "/work/cards", user_uuid=alice_uuid, body={
        "projectId": "demo",
        "code": "BAD_MAINT",
        "title": "Unauthorized Maintenance",
        "kind": "MAINTENANCE",
        "ownedPaths": ["src/Targets/C01.lean"],
    }, expect_statuses=(403,))

    # 1b. Project admin of proj2 can create MAINTENANCE on proj2 via /work/cards, but gets 403 on demo
    http_req("POST", "/api/admin/projects/proj2/admins", token=admin_tok, body={"userId": alice_id}, expect_statuses=(200,))
    http_req("POST", "/work/cards", user_uuid=alice_uuid, body={
        "projectId": "demo",
        "code": "CROSS_MAINT",
        "title": "Cross Project Maintenance Denied",
        "kind": "MAINTENANCE",
        "ownedPaths": ["OVERVIEW.md"],
        "targetCode": None,
    }, expect_statuses=(403,))
    _, _, p2_maint = http_req("POST", "/work/cards", user_uuid=alice_uuid, body={
        "projectId": "proj2",
        "code": "P2_MAINT_WORK",
        "title": "Proj2 Admin Maintenance via /work/cards",
        "kind": "MAINTENANCE",
        "priority": 150,
        "ownedPaths": ["OVERVIEW.md"],
        "targetCode": None,
        "description": "Update proj2 overview via /work/cards as project admin.",
    }, expect_statuses=(201,))
    assert_eq(p2_maint["data"]["kind"], "MAINTENANCE")
    assert_eq(p2_maint["data"]["targetPath"], None)
    http_req("DELETE", f"/api/admin/projects/proj2/admins/{alice_id}", token=admin_tok, expect_statuses=(200,))

    # 2. Admin creates an unfinished PROOF card BUGGY_T with a deliberately broken target statement
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "demo",
        "code": "BUGGY_T",
        "title": "Buggy Target Statement",
        "kind": "PROOF",
        "priority": 50,
        "ownedPaths": ["src/Demo/Impl/BuggyImpl.lean"],
        "targetCode": "import Demo.Impl.BuggyImpl\n\ntheorem verify_buggy : (1 : Nat) = 2 := Demo.Impl.BuggyImpl.impossible\n",
    }, expect_statuses=(201,))

    # 2b. /work/cards rejects MAINTENANCE targeting nonexistent target card
    http_req("POST", "/work/cards", user_uuid=admin_uuid, body={
        "projectId": "demo",
        "code": "BAD_TARGET_MAINT",
        "title": "Nonexistent Target",
        "kind": "MAINTENANCE",
        "ownedPaths": ["src/Targets/NO_SUCH_CARD.lean"],
        "targetCode": None,
    }, expect_statuses=(400,))

    # 3. Global admin creates a MAINTENANCE card FIX_BUGGY via /work/cards targeting src/Targets/BUGGY_T.lean (no own targetCode!)
    _, _, fix_card = http_req("POST", "/work/cards", user_uuid=admin_uuid, body={
        "projectId": "demo",
        "code": "FIX_BUGGY",
        "title": "Repair BUGGY_T target statement",
        "kind": "MAINTENANCE",
        "priority": 200,
        "ownedPaths": ["src/Targets/BUGGY_T.lean"],
        "targetCode": None,
        "description": "Fix the false statement in src/Targets/BUGGY_T.lean to a provable Nat identity.",
    }, expect_statuses=(201,))
    assert_eq(fix_card["data"]["kind"], "MAINTENANCE")
    assert_eq(fix_card["data"]["targetPath"], None)

    # 4. Symmetric concurrent lock: while BUGGY_T is ACTIVE, FIX_BUGGY cannot be claimed
    _, _, bs1 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "demo", "cardId": "BUGGY_T"}, expect_statuses=(201,))
    http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "demo", "cardId": "FIX_BUGGY"}, expect_statuses=(409,))

    # Trigger 3x INVALID_STATEMENT giveups on BUGGY_T so it enters NEEDS_HUMAN_REVIEW
    http_req("POST", f"/work/session/{bs1['data']['sessionId']}/giveup", user_uuid=alice_uuid, body={
        "reasonType": "INVALID_STATEMENT", "reason": "1 = 2 is false",
        "evidence": "Counterexample: 1 != 2 in Nat; theorem verify_buggy is unprovable as stated."
    })
    for idx in range(2):
        _, _, bsn = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "demo", "cardId": "BUGGY_T"}, expect_statuses=(201,))
        http_req("POST", f"/work/session/{bsn['data']['sessionId']}/giveup", user_uuid=alice_uuid, body={
            "reasonType": "INVALID_STATEMENT", "reason": f"1 = 2 is false #{idx + 2}",
            "evidence": "Counterexample: 1 != 2 in Nat; theorem verify_buggy is unprovable as stated."
        })
    assert_eq(http_req("GET", "/work/card/BUGGY_T?projectId=demo", user_uuid=alice_uuid)[2]["data"]["status"], "NEEDS_HUMAN_REVIEW")

    # 5. Claim FIX_BUGGY, verify src/Targets/BUGGY_T.lean is virtually readable & writable from DB
    _, _, fs = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "demo", "cardId": "FIX_BUGGY"}, expect_statuses=(201,))
    f_sid = fs["data"]["sessionId"]
    _, _, read_t = http_req("POST", f"/work/session/{f_sid}/read_file", user_uuid=alice_uuid, body={"path": "src/Targets/BUGGY_T.lean"})
    assert_true("verify_buggy" in read_t["data"]["content"] and read_t["data"]["owned"] is True)

    # Deleting a card's target file must be rejected
    http_req("POST", f"/work/session/{f_sid}/delete_file", user_uuid=alice_uuid, body={"path": "src/Targets/BUGGY_T.lean"}, expect_statuses=(400,))

    # Writing sorry into target must be rejected at finish (zero exemption for targets!)
    http_req("POST", f"/work/session/{f_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/Targets/BUGGY_T.lean",
        "content": "theorem verify_buggy : True := by sorry\n",
    })
    http_req("POST", f"/work/session/{f_sid}/finish", user_uuid=alice_uuid, body={"review": "bad sorry"}, expect_statuses=(400,))

    # 6. Write repaired target referencing not-yet-implemented Demo.Impl.BuggyImpl.fixed_thm and finish with temporary stubFiles!
    repaired_target = (
        "import Demo.Impl.BuggyImpl\n\n"
        "theorem verify_buggy (n : Nat) : n + 0 = n :=\n"
        "  Demo.Impl.BuggyImpl.fixed_thm n\n"
    )
    stub_impl = (
        "namespace Demo.Impl.BuggyImpl\n"
        "theorem fixed_thm (n : Nat) : n + 0 = n := by\n"
        "  sorry\n"
        "end Demo.Impl.BuggyImpl\n"
    )
    http_req("POST", f"/work/session/{f_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/Targets/BUGGY_T.lean",
        "content": repaired_target,
    })
    _, _, diag_res = http_req("POST", f"/work/session/{f_sid}/check", user_uuid=alice_uuid, body={
        "kind": "LEAN",
        "path": "src/Targets/BUGGY_T.lean",
        "stubFiles": {"src/Demo/Impl/BuggyImpl.lean": stub_impl},
    }, expect_statuses=(202,))
    _, diag_job = wait_job(f_sid, alice_uuid, diag_res["data"]["jobId"], timeout_sec=120.0)
    assert_eq(diag_job["state"], "PASSED", f"FIX_BUGGY diagnostic LEAN check with stubs failed: {diag_job}")

    _, _, f_res = http_req("POST", f"/work/session/{f_sid}/finish", user_uuid=alice_uuid, body={
        "review": "Fixed BUGGY_T target from impossible 1=2 to provable n+0=n.",
        "stubFiles": {"src/Demo/Impl/BuggyImpl.lean": stub_impl},
    }, expect_statuses=(202,))
    _, f_job = wait_job(f_sid, alice_uuid, f_res["data"]["jobId"], timeout_sec=120.0)
    assert_eq(f_job["state"], "PASSED", f"FIX_BUGGY acceptance failed: {f_job}")

    # Verify: FIX_BUGGY is COMPLETED; temporary stub & unfinished target did NOT leak into mainline project_manifests;
    # BUGGY_T target_code was updated in DB AND auto-recovered from NEEDS_HUMAN_REVIEW -> READY!
    assert_eq(http_req("GET", "/work/card/FIX_BUGGY?projectId=demo", user_uuid=alice_uuid)[2]["data"]["status"], "COMPLETED")
    manifest_keys = set(json.loads(psql_query("SELECT manifest_json FROM project_manifests WHERE project_id='demo';")).keys())
    assert_true("src/Demo/Impl/BuggyImpl.lean" not in manifest_keys, "Temporary stub must NOT enter mainline project_manifests")
    assert_true("src/Targets/BUGGY_T.lean" not in manifest_keys, "Unfinished card target must NOT prematurely enter mainline project_manifests")
    _, _, buggy_detail = http_req("GET", "/work/card/BUGGY_T?projectId=demo", user_uuid=alice_uuid)
    assert_eq(buggy_detail["data"]["status"], "READY", "BUGGY_T must auto-recover from NEEDS_HUMAN_REVIEW to READY")
    assert_true("Demo.Impl.BuggyImpl.fixed_thm" in buggy_detail["data"]["targetCode"], "BUGGY_T targetCode must be updated in DB")

    # 7. Now prove BUGGY_T cleanly against its repaired target!
    _, _, ps = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "demo", "cardId": "BUGGY_T"}, expect_statuses=(201,))
    p_sid = ps["data"]["sessionId"]
    http_req("POST", f"/work/session/{p_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/Demo/Impl/BuggyImpl.lean",
        "content": "namespace Demo.Impl.BuggyImpl\ntheorem fixed_thm (n : Nat) : n + 0 = n := Nat.add_zero n\nend Demo.Impl.BuggyImpl\n",
    })
    http_req("POST", f"/work/session/{p_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "notes/BUGGY_T.tex",
        "content": "\\section{BUGGY\\_T} Proved \\texttt{Demo.Impl.BuggyImpl.fixed\\_thm}.\n",
    })
    _, _, pf_res = http_req("POST", f"/work/session/{p_sid}/finish", user_uuid=alice_uuid, body={"review": "Proved repaired BUGGY_T cleanly."}, expect_statuses=(202,))
    _, pf_job = wait_job(p_sid, alice_uuid, pf_res["data"]["jobId"], timeout_sec=120.0)
    assert_eq(pf_job["state"], "PASSED", f"Proving repaired BUGGY_T failed: {pf_job}")
    assert_eq(http_req("GET", "/work/card/BUGGY_T?projectId=demo", user_uuid=alice_uuid)[2]["data"]["status"], "COMPLETED")

    # 8. Repair an already-COMPLETED card's target (no stubs needed): updates BOTH mainline and DB target_code!
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "demo",
        "code": "FIX_BUGGY_2",
        "title": "Add doc comment to completed BUGGY_T target",
        "kind": "MAINTENANCE",
        "priority": 200,
        "ownedPaths": ["src/Targets/BUGGY_T.lean"],
        "targetCode": None,
    }, expect_statuses=(201,))
    _, _, fs2 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "demo", "cardId": "FIX_BUGGY_2"}, expect_statuses=(201,))
    f2_sid = fs2["data"]["sessionId"]
    updated_completed_target = (
        "import Demo.Impl.BuggyImpl\n\n"
        "/-- Verified additive right identity target. -/\n"
        "theorem verify_buggy (n : Nat) : n + 0 = n :=\n"
        "  Demo.Impl.BuggyImpl.fixed_thm n\n"
    )
    http_req("POST", f"/work/session/{f2_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/Targets/BUGGY_T.lean",
        "content": updated_completed_target,
    })
    _, _, f2_res = http_req("POST", f"/work/session/{f2_sid}/finish", user_uuid=alice_uuid, body={"review": "Updated completed BUGGY_T target doc comment."}, expect_statuses=(202,))
    _, f2_job = wait_job(f2_sid, alice_uuid, f2_res["data"]["jobId"], timeout_sec=120.0)
    assert_eq(f2_job["state"], "PASSED", f"FIX_BUGGY_2 acceptance failed: {f2_job}")
    _, _, buggy_after = http_req("GET", "/work/card/BUGGY_T?projectId=demo", user_uuid=alice_uuid)
    assert_true("Verified additive right identity target" in buggy_after["data"]["targetCode"])
    manifest_keys_after = set(json.loads(psql_query("SELECT manifest_json FROM project_manifests WHERE project_id='demo';")).keys())
    assert_true("src/Targets/BUGGY_T.lean" in manifest_keys_after, "Completed card target must exist in mainline project_manifests")
    _, _, doc_after = http_req("GET", "/api/document?projectId=demo&path=src/Targets/BUGGY_T.lean", token=admin_tok)
    assert_true("Verified additive right identity target" in doc_after["data"]["content"], "Mainline document must reflect updated completed target")

    # Final verification: zero leaked idle-in-transaction DB connections across entire E2E run!
    leaked_tx = int(psql_query("SELECT count(*) FROM pg_stat_activity WHERE datname='voirilean' AND state='idle in transaction';"))
    assert_eq(leaked_tx, 0, f"Detected {leaked_tx} leaked 'idle in transaction' PostgreSQL connections")
    record("T15", "maintenance_card_target_repair_and_recovery", True)


def test_t16_cancel_inflight_job_via_cli_and_web_api(users_ctx):
    admin_tok = users_ctx["admin"]["token"]
    alice_tok = users_ctx["alice"]["token"]
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_tok = users_ctx["bob"]["token"]
    ws_dir: Path = users_ctx["alice"]["wsDir"]

    # Locate built-in central worker id
    _, _, workers_resp = http_req("GET", "/api/monitor?range=1h", token=admin_tok)
    central_worker = next((w for w in workers_resp["data"]["nodes"] if w.get("isBuiltinCentral")), None)
    assert_true(central_worker is not None, "Built-in central worker must exist")
    central_id = central_worker["id"]

    # 1. Create a standalone PROOF card CANCEL_T and claim it as alice
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "demo",
        "code": "CANCEL_T",
        "title": "In-flight job cancellation test card",
        "kind": "PROOF",
        "priority": 60,
        "ownedPaths": ["src/Demo/Impl/CancelT.lean"],
        "targetCode": "import Demo.Impl.CancelT\n\ntheorem verify_cancel_t : 2 + 2 = 4 := Demo.Impl.CancelT.two_plus_two\n",
    }, expect_statuses=(201,))
    _, _, cs = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "demo", "cardId": "CANCEL_T"}, expect_statuses=(201,))
    sid = cs["data"]["sessionId"]
    http_req("POST", f"/work/session/{sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/Demo/Impl/CancelT.lean",
        "content": "namespace Demo.Impl.CancelT\ntheorem two_plus_two : 2 + 2 = 4 := rfl\nend Demo.Impl.CancelT\n",
    })
    http_req("POST", f"/work/session/{sid}/write_file", user_uuid=alice_uuid, body={
        "path": "notes/CANCEL_T.tex",
        "content": "\\section{CANCEL\\_T} Trivial arithmetic identity.\n",
    })

    # 2. Temporarily disable built-in central worker to test deterministic QUEUED cancellations
    http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={"enabled": False})
    try:
        # 2a. QUEUED diagnostic LEAN job: RBAC 403 for bob, CLI auto-detect cancel (no --job), 409 on repeat cancel
        _, _, q_diag = http_req("POST", f"/work/session/{sid}/check", user_uuid=alice_uuid, body={
            "kind": "LEAN",
            "path": "src/Demo/Impl/CancelT.lean",
        }, expect_statuses=(202,))
        q_diag_id = q_diag["data"]["jobId"]
        http_req("POST", f"/api/jobs/{q_diag_id}/cancel", token=bob_tok, body={"reason": "unauthorized"}, expect_statuses=(403,))

        cli_cancel = subprocess.run(
            ["python3", str(ws_dir / "scripts" / "voirilean.py"), "cancel", "--session", sid, "--reason", "CLI auto-cancel queued"],
            cwd=str(ws_dir),
            capture_output=True,
            text=True,
            timeout=30,
        )
        assert_eq(cli_cancel.returncode, 0, f"CLI cancel failed: {cli_cancel.stderr}\n{cli_cancel.stdout}")
        cli_data = json.loads(cli_cancel.stdout)
        assert_eq(cli_data["jobId"], q_diag_id)
        assert_eq(cli_data["state"], "CANCELLED")
        assert_eq(cli_data["sessionState"], "ACTIVE")
        assert_eq(cli_data["workerNotified"], False)

        # Re-cancelling an already terminal job must return 409
        http_req("POST", f"/api/jobs/{q_diag_id}/cancel", token=alice_tok, body={"reason": "duplicate"}, expect_statuses=(409,))

        # 2b. QUEUED ACCEPTANCE job: session moves REVIEW -> ACTIVE with edits intact when cancelled via Web JWT API
        _, _, q_acc = http_req("POST", f"/work/session/{sid}/finish", user_uuid=alice_uuid, body={
            "review": "Submitting acceptance to test cancellation rollback to ACTIVE.",
        }, expect_statuses=(202,))
        q_acc_id = q_acc["data"]["jobId"]
        _, _, st_review = http_req("GET", f"/work/session/{sid}/status", user_uuid=alice_uuid)
        assert_eq(st_review["data"]["state"], "REVIEW")

        _, _, cancel_acc = http_req("POST", f"/api/jobs/{q_acc_id}/cancel", token=alice_tok, body={
            "reason": "Web UI cancel queued acceptance",
        }, expect_statuses=(200,))
        assert_eq(cancel_acc["data"]["state"], "CANCELLED")
        assert_eq(cancel_acc["data"]["sessionState"], "ACTIVE")

        _, _, st_back = http_req("GET", f"/work/session/{sid}/status", user_uuid=alice_uuid)
        assert_eq(st_back["data"]["state"], "ACTIVE", "Cancelling ACCEPTANCE must revert session to ACTIVE")
        assert_true("src/Demo/Impl/CancelT.lean" in st_back["data"]["changedFiles"], "Session edits must remain intact after cancel")
    finally:
        http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={"enabled": True})

    # 3. Real RUNNING slow Lean job: cancel kills process tree & frees central slot cleanly!
    slow_lean = "#eval IO.sleep 30000\n"
    http_req("POST", f"/work/session/{sid}/write_file", user_uuid=alice_uuid, body={
        "path": "scratch/SlowCancel.lean",
        "content": slow_lean,
    })
    _, _, run_res = http_req("POST", f"/work/session/{sid}/check", user_uuid=alice_uuid, body={
        "kind": "LEAN",
        "path": "scratch/SlowCancel.lean",
    }, expect_statuses=(202,))
    run_job_id = run_res["data"]["jobId"]

    reached_running = False
    deadline = time.time() + 30.0
    while time.time() < deadline:
        _, _, st = http_req("GET", f"/work/session/{sid}/status?limit=5", user_uuid=alice_uuid)
        j = next((x for x in st["data"]["jobs"] if x["id"] == run_job_id), None)
        if j and j["state"] == "RUNNING":
            reached_running = True
            break
        if j and j["state"] in ("PASSED", "FAILED", "CANCELLED", "RESOURCE_FAILED"):
            raise AssertionError(f"Runaway Lean job terminated unexpectedly before RUNNING cancel: {j}")
        time.sleep(0.25)
    assert_true(reached_running, f"Job {run_job_id} did not reach RUNNING within 30s")

    _, _, cancel_run = http_req("POST", f"/api/jobs/{run_job_id}/cancel", token=admin_tok, body={
        "reason": "E2E kill runaway lean",
    }, expect_statuses=(200,))
    assert_eq(cancel_run["data"]["state"], "CANCELLED")
    assert_eq(cancel_run["data"]["workerNotified"], True)

    # Verify WorkerCancelAck freed central's busySlots back to 0 within 15s
    slot_freed = False
    slot_deadline = time.time() + 15.0
    while time.time() < slot_deadline:
        _, _, mon = http_req("GET", "/api/monitor?range=1h", token=admin_tok)
        cnode = next((n for n in mon["data"]["nodes"] if n["id"] == central_id), None)
        if cnode and cnode.get("busySlots") == 0 and len(cnode.get("activeJobs") or []) == 0:
            slot_freed = True
            break
        time.sleep(0.3)
    assert_true(slot_freed, "Central worker slot was not freed within 15s after cancelling RUNNING Lean job")

    # Verify session & worker recover cleanly on a normal Lean check
    http_req("POST", f"/work/session/{sid}/delete_file", user_uuid=alice_uuid, body={"path": "scratch/SlowCancel.lean"})
    _, _, ok_chk = http_req("POST", f"/work/session/{sid}/check", user_uuid=alice_uuid, body={
        "kind": "LEAN",
        "path": "src/Demo/Impl/CancelT.lean",
    }, expect_statuses=(202,))
    _, ok_job = wait_job(sid, alice_uuid, ok_chk["data"]["jobId"], timeout_sec=120.0)
    assert_eq(ok_job["state"], "PASSED", f"Recovery LEAN check after cancel failed: {ok_job}")

    http_req("POST", f"/work/session/{sid}/giveup", user_uuid=alice_uuid, body={"reasonType": "OTHER", "reason": "T16 cleanup"})
    leaked_tx = int(psql_query("SELECT count(*) FROM pg_stat_activity WHERE datname='voirilean' AND state='idle in transaction';"))
    assert_eq(leaked_tx, 0, f"Detected {leaked_tx} leaked 'idle in transaction' PostgreSQL connections")
    record("T16", "cancel_inflight_job_via_cli_and_web_api", True)


def test_t17_panel_card_detail_and_admin_mark_status(users_ctx):
    alice_uuid = users_ctx["alice"]["uuid"]
    alice_tok = users_ctx["alice"]["token"]
    admin_tok = users_ctx["admin"]["token"]

    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "panel-detail-proj",
        "title": "Panel Detail & Admin Mark Status",
        "goal": "Verify /api/cards/{id}/detail and admin ERROR/CANCELED marking",
        "leanToolchain": TOOLCHAIN_NAME,
        "config": {"requireCardNotes": False},
    }, expect_statuses=(201,))
    wait_for(
        "central ready for panel-detail-proj",
        lambda: any(
            n.get("isBuiltinCentral") and n.get("runtimeMatched")
            for n in http_req("GET", "/api/monitor?range=1h&projectId=panel-detail-proj", token=admin_tok)[2]["data"]["nodes"]
        ),
        timeout_sec=30.0,
    )

    # Create standalone S0, split parents P0 (for single-card CANCELED test) and P1 (for ERROR / rollback_split test)
    for code, title, target in [
        ("S0", "Standalone S0", "example : True := trivial\n"),
        ("P0", "Cancel Split Parent", "import PanelDetailProj.Impl.P0\ntheorem verify_p0 : 1 = 1 ∧ 2 = 2 := PanelDetailProj.Impl.P0.ok\n"),
        ("P1", "Error Split Parent", "import PanelDetailProj.Impl.P1\ntheorem verify_p1 : 1 + 1 = 2 := PanelDetailProj.Impl.P1.ok\n"),
    ]:
        http_req("POST", "/api/admin/cards", token=admin_tok, body={
            "projectId": "panel-detail-proj",
            "code": code,
            "title": title,
            "ownedPaths": [f"src/PanelDetailProj/Impl/{code}.lean"],
            "targetCode": target,
        }, expect_statuses=(201,))

    # 1. Exercise multiple give-up reasons + one active session on S0
    _, _, s1 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "S0"}, expect_statuses=(201,))
    http_req("POST", f"/work/session/{s1['data']['sessionId']}/giveup", user_uuid=alice_uuid, body={"reasonType": "TOO_HARD", "reason": "Requires deeper lemma"})
    _, _, s2 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "S0"}, expect_statuses=(201,))
    http_req("POST", f"/work/session/{s2['data']['sessionId']}/giveup", user_uuid=alice_uuid, body={"reasonType": "OTHER", "reason": "Switching priority"})
    _, _, s3 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "S0"}, expect_statuses=(201,))
    http_req("POST", f"/work/session/{s3['data']['sessionId']}/giveup", user_uuid=alice_uuid, body={
        "reasonType": "INVALID_STATEMENT",
        "reason": "Missing hypothesis",
        "evidence": "Counterexample exists when n = 0; statement lacks positivity precondition.",
    })
    _, _, s4 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "S0"}, expect_statuses=(201,))
    s0_active_sid = s4["data"]["sessionId"]

    # Unauthenticated /api/cards/S0/detail must succeed with full stats & redacted emails
    _, _, pub_det = http_req("GET", "/api/cards/S0/detail?projectId=panel-detail-proj")
    pd = pub_det["data"]
    assert_eq(pd["code"], "S0")
    assert_eq(pd["giveUpStats"]["totalSessions"], 4)
    assert_eq(pd["giveUpStats"]["activeSessions"], 1)
    assert_eq(pd["giveUpStats"]["givenUpSessions"], 3)
    assert_eq(pd["giveUpStats"]["invalidStatementUnresolved"], 1)
    assert_eq(len(pd["sessions"]), 4)
    s3_item = next(sess for sess in pd["sessions"] if sess["id"] == s3["data"]["sessionId"])
    assert_true(bool(s3_item.get("feedbackId")), f"Missing direct feedbackId on given-up session: {s3_item}")
    assert_eq(s3_item["feedbackKind"], "INVALID_STATEMENT")
    assert_eq(s3_item["feedbackReason"], "INVALID_STATEMENT")
    assert_true(all("email" not in sess for sess in pd["sessions"]), f"Card detail must not expose email: {pd['sessions']}")

    # 2. RBAC & guard validations on POST /api/admin/cards/{id}/status
    http_req("POST", "/api/admin/cards/S0/status?projectId=panel-detail-proj", token=alice_tok, body={"status": "CANCELED"}, expect_statuses=(403,))
    http_req("POST", "/api/admin/cards/S0/status?projectId=panel-detail-proj", token=admin_tok, body={"status": "READY"}, expect_statuses=(400,))
    http_req("POST", "/api/admin/cards/GENESIS/status?projectId=panel-detail-proj", token=admin_tok, body={"status": "CANCELED"}, expect_statuses=(400,))
    http_req("POST", "/api/admin/cards/C01/status?projectId=demo", token=admin_tok, body={"status": "CANCELED"}, expect_statuses=(409,))
    http_req("POST", "/api/admin/cards/C01/status?projectId=demo", token=admin_tok, body={"status": "ERROR"}, expect_statuses=(409,))

    # 3. Admin mark CANCELED on one split child: ONLY that child becomes CANCELED, sibling stays READY
    _, _, p0s = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "P0"}, expect_statuses=(201,))
    p0_sid = p0s["data"]["sessionId"]
    _, _, sp0 = http_req("POST", f"/work/session/{p0_sid}/split", user_uuid=alice_uuid, body={
        "children": [
            {"code": "C_A", "title": "Cancel Child A", "ownedPaths": ["src/PanelDetailProj/Impl/CA.lean"], "targetCode": "import PanelDetailProj.Impl.CA\ntheorem ca : 1 = 1 := PanelDetailProj.Impl.CA.a\n"},
            {"code": "C_B", "title": "Keep Child B", "ownedPaths": ["src/PanelDetailProj/Impl/CB.lean"], "targetCode": "import PanelDetailProj.Impl.CB\ntheorem cb : 2 = 2 := PanelDetailProj.Impl.CB.b\n"},
        ],
        "rewireParentDependsOn": ["C_A", "C_B"],
        "stubFiles": {
            "src/PanelDetailProj/Impl/CA.lean": "namespace PanelDetailProj.Impl.CA\ntheorem a : 1 = 1 := sorry\nend PanelDetailProj.Impl.CA\n",
            "src/PanelDetailProj/Impl/CB.lean": "namespace PanelDetailProj.Impl.CB\ntheorem b : 2 = 2 := sorry\nend PanelDetailProj.Impl.CB\n",
        },
        "reductionFiles": {
            "src/PanelDetailProj/Impl/P0.lean": "import PanelDetailProj.Impl.CA\nimport PanelDetailProj.Impl.CB\nnamespace PanelDetailProj.Impl.P0\ntheorem ok : 1 = 1 ∧ 2 = 2 := And.intro PanelDetailProj.Impl.CA.a PanelDetailProj.Impl.CB.b\nend PanelDetailProj.Impl.P0\n",
        },
    }, expect_statuses=(202,))
    assert_eq(wait_job(p0_sid, alice_uuid, sp0["data"]["typecheckJobId"])[1]["state"], "PASSED")

    _, _, mark_ca = http_req("POST", "/api/admin/cards/C_A/status?projectId=panel-detail-proj", token=admin_tok, body={
        "status": "CANCELED", "reason": "Only cancel C_A",
    })
    assert_eq(mark_ca["data"]["status"], "CANCELED")
    assert_eq(mark_ca["data"]["affectedCardCodes"], ["C_A"])
    assert_eq(http_req("GET", "/work/card/C_A?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "CANCELED")
    assert_eq(http_req("GET", "/work/card/C_B?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "READY")
    assert_eq(http_req("GET", "/work/card/P0?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "BLOCKED")

    # Canceling the remaining sibling C_B unlocks P0 via Rule 2
    http_req("POST", "/api/admin/cards/C_B/status?projectId=panel-detail-proj", token=admin_tok, body={"status": "CANCELED", "reason": "Now cancel C_B"})
    assert_eq(http_req("GET", "/work/card/P0?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "READY")

    # 4. Admin mark ERROR on one flat split child: targeted rollback marks only E_BAD ERROR (flat sibling E_SIB survives), then explicit rollback_split cancels E_SIB and unlocks P1
    _, _, p1s = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "P1"}, expect_statuses=(201,))
    p1_sid = p1s["data"]["sessionId"]
    _, _, sp1 = http_req("POST", f"/work/session/{p1_sid}/split", user_uuid=alice_uuid, body={
        "children": [
            {"code": "E_BAD", "title": "Error Child", "ownedPaths": ["src/PanelDetailProj/Impl/EBad.lean"], "targetCode": "import PanelDetailProj.Impl.EBad\ntheorem eb : 1 = 2 := PanelDetailProj.Impl.EBad.x\n"},
            {"code": "E_SIB", "title": "Error Sibling", "ownedPaths": ["src/PanelDetailProj/Impl/ESib.lean"], "targetCode": "import PanelDetailProj.Impl.ESib\ntheorem es : 3 = 3 := PanelDetailProj.Impl.ESib.y\n"},
        ],
        "rewireParentDependsOn": ["E_BAD", "E_SIB"],
        "stubFiles": {
            "src/PanelDetailProj/Impl/EBad.lean": "namespace PanelDetailProj.Impl.EBad\ntheorem x : 1 = 2 := sorry\nend PanelDetailProj.Impl.EBad\n",
            "src/PanelDetailProj/Impl/ESib.lean": "namespace PanelDetailProj.Impl.ESib\ntheorem y : 3 = 3 := sorry\nend PanelDetailProj.Impl.ESib\n",
        },
        "reductionFiles": {
            "src/PanelDetailProj/Impl/P1.lean": "namespace PanelDetailProj.Impl.P1\ntheorem ok : 1 + 1 = 2 := rfl\nend PanelDetailProj.Impl.P1\n",
        },
    }, expect_statuses=(202,))
    assert_eq(wait_job(p1_sid, alice_uuid, sp1["data"]["typecheckJobId"])[1]["state"], "PASSED")

    # Open an active session on sibling E_SIB so we verify targeted ERROR preserves it and rollback_split closes it cleanly
    _, _, esib_s = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "E_SIB"}, expect_statuses=(201,))
    esib_sid = esib_s["data"]["sessionId"]

    _, _, mark_err = http_req("POST", "/api/admin/cards/E_BAD/status?projectId=panel-detail-proj", token=admin_tok, body={
        "status": "ERROR", "reason": "Admin confirmed 1 = 2 is impossible",
    })
    assert_eq(mark_err["data"]["status"], "ERROR")
    assert_eq(mark_err["data"]["affectedCardCodes"], ["E_BAD"], f"Flat sibling E_SIB must survive targeted ERROR: {mark_err}")
    assert_eq(http_req("GET", "/work/card/E_BAD?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "ERROR")
    assert_eq(http_req("GET", "/work/card/E_SIB?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "ACTIVE")

    # Explicit rollback_split cancels surviving sibling E_SIB, aborts its session, and unlocks P1 to READY
    http_req("POST", "/api/admin/cards/E_BAD/rollback?projectId=panel-detail-proj", token=admin_tok, body={"action": "rollback_split", "reason": "Rollback entire split"}, expect_statuses=(200,))
    assert_eq(http_req("GET", "/work/card/E_SIB?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "CANCELED")
    assert_eq(http_req("GET", f"/work/session/{esib_sid}/status", user_uuid=alice_uuid)[2]["data"]["state"], "ABORTED")
    assert_eq(http_req("GET", "/work/card/P1?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "READY")

    # Verify detail provenance (parentCard, siblings, ADMIN_MARK_ERROR feedback)
    _, _, ebad_det = http_req("GET", "/api/cards/E_BAD/detail?projectId=panel-detail-proj", token=admin_tok)
    assert_eq(ebad_det["data"]["parentCard"]["code"], "P1")
    assert_true(any(s["code"] == "E_SIB" and s["status"] == "canceled" for s in ebad_det["data"]["siblings"]))
    assert_true(any(fb["reason"] == "ADMIN_MARK_ERROR" for fb in ebad_det["data"]["feedbacks"]))

    # Re-marking already-voided E_BAD returns 409
    http_req("POST", "/api/admin/cards/E_BAD/status?projectId=panel-detail-proj", token=admin_tok, body={"status": "CANCELED"}, expect_statuses=(409,))

    # 5. Admin mark ACTIVE standalone S0 as CANCELED closes its active session cleanly
    http_req("POST", "/api/admin/cards/S0/status?projectId=panel-detail-proj", token=admin_tok, body={"status": "CANCELED", "reason": "Close active S0"})
    assert_eq(http_req("GET", "/work/card/S0?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "CANCELED")
    assert_eq(http_req("GET", f"/work/session/{s0_active_sid}/status", user_uuid=alice_uuid)[2]["data"]["state"], "ABORTED")

    # 6. Issue 1 regression: re-splitting P1 (which has historical dependsOn [E_BAD(ERROR), E_SIB(CANCELED)])
    # must RETAIN E_BAD & E_SIB edges on P1 instead of disconnecting them into orphan cards!
    _, _, p1s2 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "P1"}, expect_statuses=(201,))
    p1_sid2 = p1s2["data"]["sessionId"]
    _, _, sp1_retry = http_req("POST", f"/work/session/{p1_sid2}/split", user_uuid=alice_uuid, body={
        "children": [
            {"code": "E_RETRY1", "title": "Retry Child 1", "ownedPaths": ["src/PanelDetailProj/Impl/ERetry1.lean"], "targetCode": "import PanelDetailProj.Impl.ERetry1\ntheorem er1 : 4 = 4 := PanelDetailProj.Impl.ERetry1.a\n"},
            {"code": "E_RETRY2", "title": "Retry Child 2", "ownedPaths": ["src/PanelDetailProj/Impl/ERetry2.lean"], "targetCode": "import PanelDetailProj.Impl.ERetry2\ntheorem er2 : 5 = 5 := PanelDetailProj.Impl.ERetry2.b\n"},
        ],
        "rewireParentDependsOn": ["E_RETRY1", "E_RETRY2"],
        "stubFiles": {
            "src/PanelDetailProj/Impl/ERetry1.lean": "namespace PanelDetailProj.Impl.ERetry1\ntheorem a : 4 = 4 := sorry\nend PanelDetailProj.Impl.ERetry1\n",
            "src/PanelDetailProj/Impl/ERetry2.lean": "namespace PanelDetailProj.Impl.ERetry2\ntheorem b : 5 = 5 := sorry\nend PanelDetailProj.Impl.ERetry2\n",
        },
        "reductionFiles": {
            "src/PanelDetailProj/Impl/P1.lean": "namespace PanelDetailProj.Impl.P1\ntheorem ok : 1 + 1 = 2 := rfl\nend PanelDetailProj.Impl.P1\n",
        },
    }, expect_statuses=(202,))
    assert_eq(wait_job(p1_sid2, alice_uuid, sp1_retry["data"]["typecheckJobId"])[1]["state"], "PASSED")
    p1_after_resplit = http_req("GET", "/work/card/P1?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]
    assert_eq(p1_after_resplit["status"], "BLOCKED")
    p1_dep_codes = {d["code"] for d in p1_after_resplit["dependsOn"]}
    assert_eq(p1_dep_codes, {"E_BAD", "E_SIB", "E_RETRY1", "E_RETRY2"}, f"Re-split disconnected historical deps: {p1_dep_codes}")
    _, _, ebad_det2 = http_req("GET", "/api/cards/E_BAD/detail?projectId=panel-detail-proj", token=admin_tok)
    assert_true(any(d["code"] == "P1" for d in ebad_det2["data"]["dependents"]), "E_BAD must still connect to P1 after re-split")

    # 7. Issue 2 regression: if all outgoing edges of an uncompleted card are ERROR/CANCELED, mark it CANCELED transitively!
    for code, title, deps in [
        ("U2", "Upstream Leaf U2", []),
        ("U1", "Upstream Mid U1", ["U2"]),
        ("U_SHARED", "Shared Upstream", []),
        ("T_TARGET", "Target Consumer", ["U1", "U_SHARED"]),
        ("T_ALIVE", "Alive Consumer", ["U_SHARED"]),
    ]:
        http_req("POST", "/api/admin/cards", token=admin_tok, body={
            "projectId": "panel-detail-proj",
            "code": code,
            "title": title,
            "dependsOn": deps,
            "ownedPaths": [f"src/PanelDetailProj/Impl/{code}.lean"],
            "targetCode": "example : True := trivial\n",
        }, expect_statuses=(201,))

    # Open an active session on U2 to verify transitive propagation also closes active upstream sessions
    _, _, u2s = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "panel-detail-proj", "cardId": "U2"}, expect_statuses=(201,))
    u2_sid = u2s["data"]["sessionId"]

    _, _, cancel_t = http_req("POST", "/api/admin/cards/T_TARGET/status?projectId=panel-detail-proj", token=admin_tok, body={
        "status": "CANCELED", "reason": "Cancel T_TARGET to test outgoing dead-edge cascade",
    })
    affected_t = set(cancel_t["data"]["affectedCardCodes"])
    assert_eq(affected_t, {"T_TARGET", "U1", "U2"}, f"Expected T_TARGET->U1->U2 cascade without U_SHARED, got {affected_t}")
    assert_eq(http_req("GET", "/work/card/T_TARGET?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "CANCELED")
    assert_eq(http_req("GET", "/work/card/U1?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "CANCELED")
    assert_eq(http_req("GET", "/work/card/U2?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "CANCELED")
    assert_eq(http_req("GET", f"/work/session/{u2_sid}/status", user_uuid=alice_uuid)[2]["data"]["state"], "ROLLED_BACK")
    assert_eq(http_req("GET", "/work/card/U_SHARED?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "READY")
    _, _, u1_det = http_req("GET", "/api/cards/U1/detail?projectId=panel-detail-proj", token=admin_tok)
    assert_true(any(fb["reason"] == "OUTGOING_ALL_VOIDED" for fb in u1_det["data"]["feedbacks"]), "U1 must record OUTGOING_ALL_VOIDED notice")

    # Once T_ALIVE is also canceled, U_SHARED now has ALL outgoing edges voided -> U_SHARED becomes CANCELED too!
    _, _, cancel_alive = http_req("POST", "/api/admin/cards/T_ALIVE/status?projectId=panel-detail-proj", token=admin_tok, body={
        "status": "CANCELED", "reason": "Cancel T_ALIVE so U_SHARED has no live outgoing edges",
    })
    assert_eq(set(cancel_alive["data"]["affectedCardCodes"]), {"T_ALIVE", "U_SHARED"})
    assert_eq(http_req("GET", "/work/card/U_SHARED?projectId=panel-detail-proj", user_uuid=alice_uuid)[2]["data"]["status"], "CANCELED")

    leaked_tx = int(psql_query("SELECT count(*) FROM pg_stat_activity WHERE datname='voirilean' AND state='idle in transaction';"))
    assert_eq(leaked_tx, 0, f"Detected {leaked_tx} leaked 'idle in transaction' PostgreSQL connections")
    record("T17", "panel_card_detail_and_admin_mark_status", True)


def test_t18_serial_per_project_acceptance_and_cross_project_parallel(users_ctx):
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_uuid = users_ctx["bob"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    for slug, title in [
        ("serial-accept-proj", "Serial Acceptance Project"),
        ("cross-accept-proj", "Cross-Project Parallel Acceptance"),
    ]:
        http_req("POST", "/api/admin/projects", token=admin_tok, body={
            "slug": slug,
            "title": title,
            "goal": "Verify per-project serial acceptance, pre-dispatch refresh, and cross-project parallelism",
            "leanToolchain": TOOLCHAIN_NAME,
            "config": {"requireCardNotes": False},
        }, expect_statuses=(201,))

    def central_ready_both():
        _, _, w1 = http_req("GET", "/api/monitor?range=1h&projectId=serial-accept-proj", token=admin_tok)
        _, _, w2 = http_req("GET", "/api/monitor?range=1h&projectId=cross-accept-proj", token=admin_tok)
        c1 = next((n for n in w1["data"]["nodes"] if n.get("isBuiltinCentral")), None)
        c2 = next((n for n in w2["data"]["nodes"] if n.get("isBuiltinCentral")), None)
        if c1 and c2 and c1.get("runtimeMatched") and c2.get("runtimeMatched"):
            return c1
        return None

    central_node = wait_for("central ready for T18 projects", central_ready_both, timeout_sec=30.0)
    central_id = central_node["id"]
    http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={"configuredSlots": 2})

    for slug, mod_root, code, title, target_code in [
        ("serial-accept-proj", "SerialAcceptProj", "S1", "Serial Card 1", "import SerialAcceptProj.Impl.S1\ntheorem verify_s1 : 1 + 1 = 2 := SerialAcceptProj.Impl.S1.s1\n"),
        ("serial-accept-proj", "SerialAcceptProj", "S2", "Serial Card 2", "import SerialAcceptProj.Impl.S2\ntheorem verify_s2 : 3 + 3 = 6 := SerialAcceptProj.Impl.S2.s2\n"),
        ("cross-accept-proj", "CrossAcceptProj", "X1", "Cross Project Card 1", "import CrossAcceptProj.Impl.X1\ntheorem verify_x1 : 2 + 2 = 4 := CrossAcceptProj.Impl.X1.x1\n"),
    ]:
        http_req("POST", "/api/admin/cards", token=admin_tok, body={
            "projectId": slug,
            "code": code,
            "title": title,
            "ownedPaths": [f"src/{mod_root}/Impl/{code}.lean"],
            "targetCode": target_code,
        }, expect_statuses=(201,))

    _, _, s1_sess = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "serial-accept-proj", "cardId": "S1"}, expect_statuses=(201,))
    _, _, s2_sess = http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "serial-accept-proj", "cardId": "S2"}, expect_statuses=(201,))
    _, _, x1_sess = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "cross-accept-proj", "cardId": "X1"}, expect_statuses=(201,))
    s1_sid = s1_sess["data"]["sessionId"]
    s2_sid = s2_sess["data"]["sessionId"]
    x1_sid = x1_sess["data"]["sessionId"]

    http_req("POST", f"/work/session/{s1_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/SerialAcceptProj/Impl/S1.lean",
        "content": "#eval IO.sleep 3500\nnamespace SerialAcceptProj.Impl.S1\ntheorem s1 : 1 + 1 = 2 := rfl\nend SerialAcceptProj.Impl.S1\n",
    })
    http_req("POST", f"/work/session/{s2_sid}/write_file", user_uuid=bob_uuid, body={
        "path": "src/SerialAcceptProj/Impl/S2.lean",
        "content": "namespace SerialAcceptProj.Impl.S2\ntheorem s2 : 3 + 3 = 6 := rfl\nend SerialAcceptProj.Impl.S2\n",
    })
    http_req("POST", f"/work/session/{x1_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/CrossAcceptProj/Impl/X1.lean",
        "content": "#eval IO.sleep 3500\nnamespace CrossAcceptProj.Impl.X1\ntheorem x1 : 2 + 2 = 4 := rfl\nend CrossAcceptProj.Impl.X1\n",
    })

    # Pause central briefly so S1, S2, and X1 all enqueue at the exact same baseline rev before dispatch begins.
    http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={"enabled": False})
    try:
        _, _, f_s1 = http_req("POST", f"/work/session/{s1_sid}/finish", user_uuid=alice_uuid, body={"review": "S1 complete"}, expect_statuses=(202,))
        time.sleep(0.05)
        _, _, f_s2 = http_req("POST", f"/work/session/{s2_sid}/finish", user_uuid=bob_uuid, body={"review": "S2 complete"}, expect_statuses=(202,))
        time.sleep(0.05)
        _, _, f_x1 = http_req("POST", f"/work/session/{x1_sid}/finish", user_uuid=alice_uuid, body={"review": "X1 complete"}, expect_statuses=(202,))
    finally:
        http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={"enabled": True})

    s1_job_id = f_s1["data"]["jobId"]
    s2_job_id = f_s2["data"]["jobId"]
    x1_job_id = f_x1["data"]["jobId"]

    in_flight_states = ("DISPATCHING", "RUNNING")
    terminal_states = ("PASSED", "FAILED", "CANCELLED", "RESOURCE_FAILED")
    s2_waited_queued = False
    cross_parallel_seen = False
    s1_job = s2_job = x1_job = None

    deadline = time.time() + 120.0
    while time.time() < deadline:
        _, _, st1 = http_req("GET", f"/work/session/{s1_sid}/status?limit=5", user_uuid=alice_uuid)
        _, _, st2 = http_req("GET", f"/work/session/{s2_sid}/status?limit=5", user_uuid=bob_uuid)
        _, _, stx = http_req("GET", f"/work/session/{x1_sid}/status?limit=5", user_uuid=alice_uuid)
        s1_job = next((j for j in st1["data"]["jobs"] if j["id"] == s1_job_id), None)
        s2_job = next((j for j in st2["data"]["jobs"] if j["id"] == s2_job_id), None)
        x1_job = next((j for j in stx["data"]["jobs"] if j["id"] == x1_job_id), None)
        if s1_job and s2_job and x1_job:
            s1_st, s2_st, x1_st = s1_job["state"], s2_job["state"], x1_job["state"]
            assert_true(
                not (s1_st in in_flight_states and s2_st in in_flight_states),
                f"Same-project ACCEPTANCE jobs S1 ({s1_st}) and S2 ({s2_st}) ran concurrently!",
            )
            if s1_st in in_flight_states and s2_st == "QUEUED":
                s2_waited_queued = True
            if s1_st in in_flight_states and x1_st in in_flight_states:
                cross_parallel_seen = True
            if s1_st in terminal_states and s2_st in terminal_states and x1_st in terminal_states:
                break
        time.sleep(0.2)

    assert_true(s1_job is not None and s2_job is not None and x1_job is not None, "T18 jobs missing")
    assert_eq(s1_job["state"], "PASSED", f"S1 failed: {s1_job}")
    assert_eq(s2_job["state"], "PASSED", f"S2 failed: {s2_job}")
    assert_eq(x1_job["state"], "PASSED", f"X1 failed: {x1_job}")
    assert_true(s2_waited_queued, "Expected S2 to remain QUEUED while same-project S1 was in flight")
    if target_slots >= 2:
        assert_true(cross_parallel_seen, "Expected cross-project X1 to run in parallel with S1 on 2-slot central")
    assert_eq(s2_job["attempt"], 1, f"S2 must succeed on first compile without wasted attempt: {s2_job}")
    assert_eq(
        s2_job["publishedRevisionSeq"],
        s1_job["publishedRevisionSeq"] + 1,
        f"S2 published rev must follow S1 sequentially: S1={s1_job['publishedRevisionSeq']}, S2={s2_job['publishedRevisionSeq']}",
    )

    _, _, s2_log = http_req("GET", f"/work/session/{s2_sid}/job/{s2_job_id}/log?offset=0&limit=65536", user_uuid=bob_uuid)
    assert_true(
        "Refreshed queued acceptance candidate onto latest mainline" in (s2_log["data"].get("content") or ""),
        f"S2 log must record pre-dispatch mainline refresh: {s2_log['data']}",
    )
    _, _, main_raw = http_req("GET", "/api/project/doc/raw?projectId=serial-accept-proj&path=src/SerialAcceptProj.lean", token=admin_tok, raw_bytes=True)
    assert_true(b"import SerialAcceptProj.Impl.S1" in main_raw and b"import SerialAcceptProj.Impl.S2" in main_raw, f"SerialAcceptProj.lean missing S1/S2 imports: {main_raw}")

    leaked_tx = int(psql_query("SELECT count(*) FROM pg_stat_activity WHERE datname='voirilean' AND state='idle in transaction';"))
    assert_eq(leaked_tx, 0, f"Detected {leaked_tx} leaked 'idle in transaction' PostgreSQL connections")
    record("T18", "serial_per_project_acceptance_and_cross_project_parallel", True)


def test_t19_project_code_stats_and_project_admin_rbac(users_ctx):
    alice_tok = users_ctx["alice"]["token"]
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_tok = users_ctx["bob"]["token"]
    bob_uuid = users_ctx["bob"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]

    # 1. Verify ProjectCodeStats on /api/projects and /api/snapshot
    _, _, proj_list = http_req("GET", "/api/projects")
    by_slug = {p["id"]: p for p in proj_list["data"]["projects"]}
    assert_true("serial-accept-proj" in by_slug and "demo" in by_slug, f"Missing expected projects: {list(by_slug.keys())}")

    ser_stats = by_slug["serial-accept-proj"]["codeStats"]
    # Impl/S1.lean + Impl/S2.lean + Targets/S1.lean + Targets/S2.lean = 4 non-generated .lean files (excluding Main.lean & AxiomAudit.lean)
    assert_eq(ser_stats["leanFiles"], 4, f"Expected 4 non-generated lean files, got {ser_stats}")
    assert_true(ser_stats["leanTotalLines"] >= ser_stats["leanCodeLines"] > 0, f"Invalid line stats: {ser_stats}")
    assert_true(ser_stats["theorems"] >= 4 and ser_stats["declarations"] >= ser_stats["theorems"], f"Expected >=4 theorems: {ser_stats}")
    assert_true(ser_stats["docFiles"] >= 1 and ser_stats["docBytes"] > 0, f"Expected doc stats: {ser_stats}")

    _, _, ser_snap = http_req("GET", "/api/snapshot?projectId=serial-accept-proj")
    assert_eq(ser_snap["data"]["codeStats"], ser_stats, "Snapshot codeStats must match ProjectSummary codeStats")

    demo_stats = by_slug["demo"]["codeStats"]
    assert_true(demo_stats["leanTotalLines"] >= demo_stats["leanCodeLines"] > 0, f"Expected demo non-zero Lean lines: {demo_stats}")
    assert_true(demo_stats["noteFiles"] >= 3 and demo_stats["noteLines"] >= 3, f"Expected demo TeX note stats >=3: {demo_stats}")

    # 2. Verify alice (plain USER) is rejected (403) before being granted Project Admin
    http_req("PATCH", "/api/admin/projects/serial-accept-proj/config", token=alice_tok, body={"title": "Blocked"}, expect_statuses=(403,))
    http_req("POST", "/api/admin/cards", token=alice_tok, body={
        "projectId": "serial-accept-proj", "code": "DENY1", "title": "Denied", "ownedPaths": ["src/SerialAcceptProj/Impl/Deny1.lean"], "targetCode": "example : True := trivial\n"
    }, expect_statuses=(403,))
    http_req("GET", "/api/admin/users", token=alice_tok, expect_statuses=(403,))

    # 3. Global admin grants alice Project Admin on serial-accept-proj
    _, _, grant_res = http_req("POST", "/api/admin/projects/serial-accept-proj/admins", token=admin_tok, body={"username": "alice"}, expect_statuses=(200,))
    assert_true(any(a["username"] == "alice" for a in grant_res["data"]["admins"]), f"alice missing from project admins: {grant_res}")
    assert_true(any(g["username"] == "admin" for g in grant_res["data"]["globalAdmins"]), f"admin missing from globalAdmins: {grant_res}")

    # Cannot redundantly add global ADMIN as project admin
    http_req("POST", "/api/admin/projects/serial-accept-proj/admins", token=admin_tok, body={"username": "admin"}, expect_statuses=(400,))

    # alice's /api/user/me now lists serial-accept-proj in adminProjectIds
    _, _, alice_me = http_req("GET", "/api/user/me", token=alice_tok)
    assert_true("serial-accept-proj" in (alice_me["data"].get("adminProjectIds") or []), f"Expected serial-accept-proj in alice adminProjectIds: {alice_me}")

    # 4. Project Admin alice can manage serial-accept-proj: config, overview, delegate bob, create card, mark CANCELED, force_close session
    _, _, cfg_upd = http_req("PATCH", "/api/admin/projects/serial-accept-proj/config", token=alice_tok, body={
        "title": "Serial Acceptance Project (Managed by Alice)",
    }, expect_statuses=(200,))
    assert_eq(cfg_upd["data"]["title"], "Serial Acceptance Project (Managed by Alice)")

    http_req("POST", "/api/admin/projects/serial-accept-proj/docs", token=alice_tok, body={
        "path": "OVERVIEW.md",
        "content": "# Updated by Project Admin Alice\n",
    }, expect_statuses=(200,))

    # Candidate search finds bob, then alice delegates Project Admin of serial-accept-proj to bob
    _, _, cands = http_req("GET", "/api/admin/projects/serial-accept-proj/admin-candidates?q=bo", token=alice_tok, expect_statuses=(200,))
    bob_cand = next((c for c in cands["data"] if c["username"] == "bob"), None)
    assert_true(bob_cand is not None, f"Expected bob in admin candidates: {cands}")
    bob_uid = bob_cand["userId"]

    _, _, grant_bob = http_req("POST", "/api/admin/projects/serial-accept-proj/admins", token=alice_tok, body={"userId": bob_uid}, expect_statuses=(200,))
    assert_true(any(a["username"] == "bob" and a["grantedByUsername"] == "alice" for a in grant_bob["data"]["admins"]), f"bob grant by alice missing: {grant_bob}")

    # bob can now also edit serial-accept-proj config
    http_req("PATCH", "/api/admin/projects/serial-accept-proj/config", token=bob_tok, body={
        "goal": "Updated goal by delegated project admin Bob",
    }, expect_statuses=(200,))

    # alice creates PA_C1 & PA_C2 in serial-accept-proj, marks PA_C1 CANCELED, and force-closes bob's active session on PA_C2
    for code in ("PA_C1", "PA_C2"):
        http_req("POST", "/api/admin/cards", token=alice_tok, body={
            "projectId": "serial-accept-proj",
            "code": code,
            "title": f"Project Admin Card {code}",
            "ownedPaths": [f"src/SerialAcceptProj/Impl/{code}.lean"],
            "targetCode": "example : True := trivial\n",
        }, expect_statuses=(201,))

    _, _, mark_res = http_req("POST", "/api/admin/cards/PA_C1/status?projectId=serial-accept-proj", token=alice_tok, body={
        "status": "CANCELED", "reason": "Project admin alice canceled PA_C1",
    }, expect_statuses=(200,))
    assert_eq(mark_res["data"]["status"], "CANCELED")

    _, _, bob_s = http_req("POST", "/work/session", user_uuid=bob_uuid, body={"projectId": "serial-accept-proj", "cardId": "PA_C2"}, expect_statuses=(201,))
    bob_sid = bob_s["data"]["sessionId"]
    _, _, fc_res = http_req("POST", f"/api/admin/sessions/{bob_sid}/force_close", token=alice_tok, body={"reason": "Project admin force close"}, expect_statuses=(200,))
    assert_eq(fc_res["data"]["state"], "GIVEN_UP")

    # 5. Strict isolation: alice MUST still receive 403 on OTHER projects and ALL global-only endpoints!
    http_req("PATCH", "/api/admin/projects/cross-accept-proj/config", token=alice_tok, body={"title": "Cross Hack"}, expect_statuses=(403,))
    http_req("POST", "/api/admin/projects/cross-accept-proj/admins", token=alice_tok, body={"username": "bob"}, expect_statuses=(403,))
    http_req("POST", "/api/admin/cards", token=alice_tok, body={
        "projectId": "cross-accept-proj", "code": "HACK1", "title": "Hack", "ownedPaths": ["src/CrossAcceptProj/Impl/Hack1.lean"], "targetCode": "example : True := trivial\n",
    }, expect_statuses=(403,))
    http_req("POST", "/api/admin/cards/X1/status?projectId=cross-accept-proj", token=alice_tok, body={"status": "CANCELED"}, expect_statuses=(403,))
    # Global-only operations remain strictly ADMIN only (unless granted canCreateProject)
    http_req("POST", "/api/admin/projects", token=alice_tok, body={
        "slug": "unauth-proj", "title": "Unauthorized", "goal": "Nope", "leanToolchain": TOOLCHAIN_NAME,
    }, expect_statuses=(403,))
    http_req("GET", "/api/admin/users", token=alice_tok, expect_statuses=(403,))
    http_req("PATCH", "/api/admin/users/1", token=alice_tok, body={"canCreateProject": True}, expect_statuses=(403,))
    _, _, workers_list = http_req("GET", "/api/monitor?range=1h", token=admin_tok)
    central_id = next(n["id"] for n in workers_list["data"]["nodes"] if n.get("isBuiltinCentral"))
    http_req("PATCH", f"/api/workers/{central_id}", token=alice_tok, body={"enabled": False}, expect_statuses=(403,))

    # 6. alice revokes bob's Project Admin on serial-accept-proj -> bob immediately gets 403
    _, _, rev_res = http_req("DELETE", f"/api/admin/projects/serial-accept-proj/admins/{bob_uid}", token=alice_tok, expect_statuses=(200,))
    assert_true(all(a["username"] != "bob" for a in rev_res["data"]["admins"]), f"bob must be removed: {rev_res}")
    http_req("PATCH", "/api/admin/projects/serial-accept-proj/config", token=bob_tok, body={"title": "Revoked"}, expect_statuses=(403,))

    # 7. Global ADMIN grants bob canCreateProject -> bob creates bob-owned-proj and is auto-assigned Project Admin of it
    http_req("POST", "/api/admin/projects", token=bob_tok, body={
        "slug": "bob-owned-proj", "title": "Bob Denied First", "goal": "Blocked before grant", "leanToolchain": TOOLCHAIN_NAME,
    }, expect_statuses=(403,))
    _, _, bob_upd = http_req("PATCH", f"/api/admin/users/{bob_uid}", token=admin_tok, body={"canCreateProject": True}, expect_statuses=(200,))
    assert_eq(bob_upd["data"]["canCreateProject"], True)
    _, _, bob_proj = http_req("POST", "/api/admin/projects", token=bob_tok, body={
        "slug": "bob-owned-proj", "title": "Bob Owned Project", "goal": "Verify auto project admin on create", "leanToolchain": TOOLCHAIN_NAME,
    }, expect_statuses=(201,))
    assert_eq(bob_proj["data"]["id"], "bob-owned-proj")
    _, _, bob_me = http_req("GET", "/api/user/me", token=bob_tok)
    assert_eq(bob_me["data"]["canCreateProject"], True)
    assert_true("bob-owned-proj" in (bob_me["data"].get("adminProjectIds") or []), f"bob must be auto-assigned Project Admin of bob-owned-proj: {bob_me}")
    _, _, bob_admins = http_req("GET", "/api/projects/bob-owned-proj/admins", token=bob_tok, expect_statuses=(200,))
    assert_true(any(a["username"] == "bob" for a in bob_admins["data"]["admins"]), f"bob missing from bob-owned-proj admins: {bob_admins}")
    http_req("PATCH", "/api/admin/projects/bob-owned-proj/config", token=bob_tok, body={"title": "Bob Owned Project Updated"}, expect_statuses=(200,))
    # bob still cannot modify other projects (strict isolation)
    http_req("PATCH", "/api/admin/projects/serial-accept-proj/config", token=bob_tok, body={"title": "Cross Hack"}, expect_statuses=(403,))

    leaked_tx = int(psql_query("SELECT count(*) FROM pg_stat_activity WHERE datname='voirilean' AND state='idle in transaction';"))
    assert_eq(leaked_tx, 0, f"Detected {leaked_tx} leaked 'idle in transaction' PostgreSQL connections")
    record("T19", "project_code_stats_and_project_admin_rbac", True)


def test_t20_inter_project_dependencies_transitive_pinning_and_guards(users_ctx):
    alice_uuid = users_ctx["alice"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]
    ws_dir: Path = users_ctx["alice"]["wsDir"]

    # 1. Create 3 projects dep-a (DepA), dep-b (DepB), dep-c (DepC) on Lean 4.16.0
    for slug, mod_root, title in [
        ("dep-a", "DepA", "Upstream Foundation A"),
        ("dep-b", "DepB", "Middle Layer B"),
        ("dep-c", "DepC", "Top Consumer C"),
    ]:
        _, _, res = http_req("POST", "/api/admin/projects", token=admin_tok, body={
            "slug": slug,
            "moduleRoot": mod_root,
            "title": title,
            "goal": f"Inter-project dependency test project {slug}",
            "leanToolchain": TOOLCHAIN_NAME,
            "config": {"requireCardNotes": False},
        }, expect_statuses=(201,))
        assert_eq(res["data"]["moduleRoot"], mod_root)

    wait_for(
        "central ready for dep-a/b/c",
        lambda: all(
            any(
                n.get("isBuiltinCentral") and n.get("runtimeMatched")
                for n in http_req("GET", f"/api/monitor?range=1h&projectId={slug}", token=admin_tok)[2]["data"]["nodes"]
            )
            for slug in ("dep-a", "dep-b", "dep-c")
        ),
        timeout_sec=30.0,
    )

    # 2. Complete card A1 in dep-a exporting DepA.Impl.Base.baseVal (leave dep-a ACTIVE!)
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "dep-a",
        "code": "A1",
        "title": "Export baseVal",
        "ownedPaths": ["src/DepA/Impl/Base.lean"],
        "targetCode": "import DepA.Impl.Base\ntheorem verify_a1 : DepA.Impl.Base.baseVal = 10 := DepA.Impl.Base.baseVal_eq\n",
    }, expect_statuses=(201,))
    _, _, sa1 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "dep-a", "cardId": "A1"}, expect_statuses=(201,))
    sa1_sid = sa1["data"]["sessionId"]
    http_req("POST", f"/work/session/{sa1_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/DepA/Impl/Base.lean",
        "content": (
            "namespace DepA.Impl.Base\n"
            "def baseVal : Nat := 10\n"
            "theorem baseVal_eq : baseVal = 10 := rfl\n"
            "end DepA.Impl.Base\n"
        ),
    })
    _, _, fa1 = http_req("POST", f"/work/session/{sa1_sid}/finish", user_uuid=alice_uuid, body={"review": "A1 exports baseVal"}, expect_statuses=(202,))
    _, ja1 = wait_job(sa1_sid, alice_uuid, fa1["data"]["jobId"], timeout_sec=120.0)
    assert_eq(ja1["state"], "PASSED", f"dep-a A1 failed: {ja1}")

    _, _, projs_a = http_req("GET", "/api/projects")
    dep_a_info = next(p for p in projs_a["data"]["projects"] if p["id"] == "dep-a")
    assert_eq(dep_a_info["status"], "ACTIVE", "dep-a must remain ACTIVE when depended on")
    dep_a_rev_k = int(dep_a_info["headLeanRevisionSeq"])
    assert_true(dep_a_rev_k >= 2, f"Expected dep-a headLeanRevisionSeq >= 2, got {dep_a_rev_k}")

    # 3. Pin dep-a@#k into dep-b (allowed while dep-a is ACTIVE!)
    _, _, dep_b_deps = http_req("POST", "/api/admin/projects/dep-b/dependencies", token=admin_tok, body={
        "dependsOnProjectId": "dep-a",
        "pinnedLeanRevisionSeq": dep_a_rev_k,
    }, expect_statuses=(200,))
    assert_eq(len(dep_b_deps["data"]["dependencies"]), 1)
    assert_eq(dep_b_deps["data"]["dependencies"][0]["pinnedLeanRevisionSeq"], dep_a_rev_k)
    assert_eq(dep_b_deps["data"]["dependencies"][0]["updateAvailable"], False)

    # Verify dep-b lakefile.toml has managed internal [[require]] block
    _, _, dep_b_lf = http_req("GET", "/api/document?projectId=dep-b&path=lakefile.toml", token=admin_tok)
    assert_true("BEGIN VOIRILEAN INTERNAL DEPS" in dep_b_lf["data"]["content"] and ".voirilean-deps/dep-a" in dep_b_lf["data"]["content"],
                f"dep-b lakefile.toml missing managed require block: {dep_b_lf['data']['content']}")

    # 4. Advance dep-a to #(k+1) by adding A2 (exporting baseValV2)
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "dep-a",
        "code": "A2",
        "title": "Export baseValV2",
        "ownedPaths": ["src/DepA/Impl/Extra.lean"],
        "targetCode": "import DepA.Impl.Extra\ntheorem verify_a2 : DepA.Impl.Extra.baseValV2 = 25 := DepA.Impl.Extra.baseValV2_eq\n",
    }, expect_statuses=(201,))
    _, _, sa2 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "dep-a", "cardId": "A2"}, expect_statuses=(201,))
    sa2_sid = sa2["data"]["sessionId"]
    http_req("POST", f"/work/session/{sa2_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/DepA/Impl/Extra.lean",
        "content": (
            "import DepA.Impl.Base\n"
            "namespace DepA.Impl.Extra\n"
            "def baseValV2 : Nat := DepA.Impl.Base.baseVal + 15\n"
            "theorem baseValV2_eq : baseValV2 = 25 := rfl\n"
            "end DepA.Impl.Extra\n"
        ),
    })
    _, _, fa2 = http_req("POST", f"/work/session/{sa2_sid}/finish", user_uuid=alice_uuid, body={"review": "A2 exports baseValV2"}, expect_statuses=(202,))
    _, ja2 = wait_job(sa2_sid, alice_uuid, fa2["data"]["jobId"], timeout_sec=120.0)
    assert_eq(ja2["state"], "PASSED", f"dep-a A2 failed: {ja2}")

    _, _, projs_a2 = http_req("GET", "/api/projects")
    dep_a_rev_k1 = int(next(p for p in projs_a2["data"]["projects"] if p["id"] == "dep-a")["headLeanRevisionSeq"])
    assert_true(dep_a_rev_k1 > dep_a_rev_k, f"dep-a rev must advance: {dep_a_rev_k} -> {dep_a_rev_k1}")

    # Verify dep-b still pinned at #k and shows updateAvailable == True
    _, _, dep_b_status_before = http_req("GET", "/api/projects/dep-b/dependencies")
    assert_eq(dep_b_status_before["data"]["dependencies"][0]["pinnedLeanRevisionSeq"], dep_a_rev_k)
    assert_eq(dep_b_status_before["data"]["dependencies"][0]["latestLeanRevisionSeq"], dep_a_rev_k1)
    assert_eq(dep_b_status_before["data"]["dependencies"][0]["updateAvailable"], True)

    # 5. In dep-b (still pinned at #k): verify importing DepA.Impl.Extra FAILS (not in #k!), while DepA.Impl.Base SUCCEEDS + AxiomAudit passes!
    # Also verify HARD REVERSE-IMPORT BAN (Impl importing Targets.* fails SOURCE check AND split stub importing Targets.* returns 400)
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "dep-b",
        "code": "B1",
        "title": "Use DepA baseVal",
        "ownedPaths": ["src/DepB/Impl/Mid.lean"],
        "targetCode": "import DepA.Impl.Base\nimport DepB.Impl.Mid\ntheorem verify_b1 : DepB.Impl.Mid.midVal = 11 := DepB.Impl.Mid.midVal_eq\n",
    }, expect_statuses=(201,))
    _, _, sb1 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "dep-b", "cardId": "B1"}, expect_statuses=(201,))
    sb1_sid = sb1["data"]["sessionId"]

    # 5a. Hard reverse-import ban in SOURCE check (even on Impl file)
    http_req("POST", f"/work/session/{sb1_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/DepB/Impl/Mid.lean",
        "content": "import Targets.B1\nnamespace DepB.Impl.Mid\ndef midVal : Nat := 11\ntheorem midVal_eq : midVal = 11 := rfl\nend DepB.Impl.Mid\n",
    })
    _, _, rev_src_chk = http_req("POST", f"/work/session/{sb1_sid}/check", user_uuid=alice_uuid, body={"kind": "SOURCE"}, expect_statuses=(200,))
    assert_eq(rev_src_chk["data"]["state"], "FAILED", f"Reverse import Targets.B1 in Impl must FAIL SOURCE check: {rev_src_chk}")
    assert_true("import Targets" in (rev_src_chk["data"].get("logExcerpt") or ""), f"Expected 'import Targets' in violation: {rev_src_chk}")

    # 5b. Hard reverse-import ban in split temporary stubFiles (must return 400!)
    http_req("POST", f"/work/session/{sb1_sid}/split", user_uuid=alice_uuid, body={
        "children": [
            {"code": "B1_SUB", "title": "Sub", "ownedPaths": ["src/DepB/Impl/B1Sub.lean"], "targetCode": "example : True := trivial\n"},
        ],
        "rewireParentDependsOn": ["B1_SUB"],
        "stubFiles": {
            "src/DepB/Impl/B1Sub.lean": "import Targets.B1\ntheorem stub_bad : True := sorry\n",
        },
    }, expect_statuses=(400,))

    # 5c. Importing DepA.Impl.Extra (from #k+1) MUST FAIL while dep-b is pinned at #k
    http_req("POST", f"/work/session/{sb1_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/DepB/Impl/Mid.lean",
        "content": "import DepA.Impl.Extra\nnamespace DepB.Impl.Mid\ndef midVal : Nat := DepA.Impl.Extra.baseValV2\nend DepB.Impl.Mid\n",
    })
    _, _, chk_stale = http_req("POST", f"/work/session/{sb1_sid}/check", user_uuid=alice_uuid, body={"kind": "LEAN", "path": "src/DepB/Impl/Mid.lean"}, expect_statuses=(202,))
    _, j_stale = wait_job(sb1_sid, alice_uuid, chk_stale["data"]["jobId"], timeout_sec=120.0)
    assert_eq(j_stale["state"], "FAILED", f"dep-b pinned at #k must NOT see DepA.Impl.Extra from #k+1: {j_stale}")

    # 5d. Valid proof importing DepA.Impl.Base (present in #k) passes ACCEPTANCE + AxiomAudit!
    http_req("POST", f"/work/session/{sb1_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/DepB/Impl/Mid.lean",
        "content": (
            "import DepA.Impl.Base\n"
            "namespace DepB.Impl.Mid\n"
            "def midVal : Nat := DepA.Impl.Base.baseVal + 1\n"
            "theorem midVal_eq : midVal = 11 := rfl\n"
            "end DepB.Impl.Mid\n"
        ),
    })
    _, _, fb1 = http_req("POST", f"/work/session/{sb1_sid}/finish", user_uuid=alice_uuid, body={"review": "B1 uses pinned DepA@#k"}, expect_statuses=(202,))
    _, jb1 = wait_job(sb1_sid, alice_uuid, fb1["data"]["jobId"], timeout_sec=120.0)
    assert_eq(jb1["state"], "PASSED", f"dep-b B1 acceptance against DepA@#k failed: {jb1}")

    # 6. Upgrade dep-b's pin on dep-a from #k -> #(k+1): headLeanRevisionSeq MUST increment even though lakefile.toml bytes stay identical!
    dep_b_rev_before_upg = int(psql_query("SELECT head_lean_revision_seq FROM projects WHERE id='dep-b';"))
    _, _, dep_b_upg = http_req("POST", "/api/admin/projects/dep-b/dependencies", token=admin_tok, body={
        "dependsOnProjectId": "dep-a",
        "pinnedLeanRevisionSeq": dep_a_rev_k1,
    }, expect_statuses=(200,))
    assert_eq(dep_b_upg["data"]["dependencies"][0]["pinnedLeanRevisionSeq"], dep_a_rev_k1)
    assert_eq(dep_b_upg["data"]["dependencies"][0]["updateAvailable"], False)
    dep_b_rev_after_upg = int(psql_query("SELECT head_lean_revision_seq FROM projects WHERE id='dep-b';"))
    assert_true(dep_b_rev_after_upg > dep_b_rev_before_upg,
                f"Upgrading pinnedLeanRevisionSeq MUST advance dep-b head_lean_revision_seq ({dep_b_rev_before_upg} -> {dep_b_rev_after_upg})")

    # Now dep-b can compile against DepA.Impl.Extra.baseValV2!
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "dep-b",
        "code": "B2",
        "title": "Use DepA baseValV2",
        "ownedPaths": ["src/DepB/Impl/MidV2.lean"],
        "targetCode": "import DepA.Impl.Extra\nimport DepB.Impl.MidV2\ntheorem verify_b2 : DepB.Impl.MidV2.midV2 = 26 := DepB.Impl.MidV2.midV2_eq\n",
    }, expect_statuses=(201,))
    _, _, sb2 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "dep-b", "cardId": "B2"}, expect_statuses=(201,))
    sb2_sid = sb2["data"]["sessionId"]
    http_req("POST", f"/work/session/{sb2_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/DepB/Impl/MidV2.lean",
        "content": (
            "import DepA.Impl.Extra\n"
            "namespace DepB.Impl.MidV2\n"
            "def midV2 : Nat := DepA.Impl.Extra.baseValV2 + 1\n"
            "theorem midV2_eq : midV2 = 26 := rfl\n"
            "end DepB.Impl.MidV2\n"
        ),
    })
    _, _, fb2 = http_req("POST", f"/work/session/{sb2_sid}/finish", user_uuid=alice_uuid, body={"review": "B2 uses upgraded DepA@#k+1"}, expect_statuses=(202,))
    _, jb2 = wait_job(sb2_sid, alice_uuid, fb2["data"]["jobId"], timeout_sec=120.0)
    assert_eq(jb2["state"], "PASSED", f"dep-b B2 acceptance against DepA@#k+1 failed: {jb2}")

    # 7. Create 3-level transitive chain: dep-a -> dep-b -> dep-c
    _, _, dep_c_deps = http_req("POST", "/api/admin/projects/dep-c/dependencies", token=admin_tok, body={
        "dependsOnProjectId": "dep-b",
    }, expect_statuses=(200,))
    assert_eq([d["dependsOnProjectId"] for d in dep_c_deps["data"]["dependencies"]], ["dep-b"])
    assert_eq([d["dependsOnProjectId"] for d in dep_c_deps["data"]["transitiveDependencies"]], ["dep-a"])
    assert_eq(dep_c_deps["data"]["transitiveDependencies"][0]["pinnedLeanRevisionSeq"], dep_a_rev_k1)

    # 8. Verify virtual .deps/ read-only exploration (via vl.sh docs & doc) and vl.sh search across deps
    _, dep_c_docs, _ = run_vl(ws_dir, ["docs", "--project", "dep-c", ".deps"])
    assert_true(isinstance(dep_c_docs, str) and ".deps/dep-a/src/DepA/Impl/Base.lean" in dep_c_docs, f"Missing transitive .deps/dep-a file: {dep_c_docs}")
    assert_true(".deps/dep-b/src/DepB/Impl/Mid.lean" in dep_c_docs, f"Missing direct .deps/dep-b file: {dep_c_docs}")
    assert_true("/src/Targets/" not in dep_c_docs, f"Upstream private Targets/ MUST NEVER be exposed under .deps/: {dep_c_docs}")

    _, dep_a_base_doc, _ = run_vl(ws_dir, ["doc", "--project", "dep-c", ".deps/dep-a/src/DepA/Impl/Base.lean"])
    assert_true(isinstance(dep_a_base_doc, str) and "def baseVal : Nat := 10" in dep_a_base_doc)

    _, search_out, _ = run_vl(ws_dir, ["search", "--project", "dep-c", "baseValV2"])
    search_hits = search_out["hits"]
    assert_true(any(h["isDependency"] is True and h["projectId"] == "dep-a" and h["path"] == ".deps/dep-a/src/DepA/Impl/Extra.lean" for h in search_hits),
                f"vl.sh search must find transitive dep-a declaration: {search_hits}")

    # 9. Complete card C1 in dep-c importing BOTH DepA.Impl.Base and DepB.Impl.MidV2 + full AxiomAudit!
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "dep-c",
        "code": "C1",
        "title": "Transitive 3-level proof",
        "ownedPaths": ["src/DepC/Impl/Top.lean"],
        "targetCode": "import DepA.Impl.Base\nimport DepB.Impl.MidV2\nimport DepC.Impl.Top\ntheorem verify_c1 : DepC.Impl.Top.topVal = 36 := DepC.Impl.Top.topVal_eq\n",
    }, expect_statuses=(201,))
    _, _, sc1 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "dep-c", "cardId": "C1"}, expect_statuses=(201,))
    sc1_sid = sc1["data"]["sessionId"]
    http_req("POST", f"/work/session/{sc1_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/DepC/Impl/Top.lean",
        "content": (
            "import DepA.Impl.Base\n"
            "import DepB.Impl.MidV2\n"
            "namespace DepC.Impl.Top\n"
            "def topVal : Nat := DepA.Impl.Base.baseVal + DepB.Impl.MidV2.midV2\n"
            "theorem topVal_eq : topVal = 36 := rfl\n"
            "end DepC.Impl.Top\n"
        ),
    })

    # First run CHECK -> hydrates/reuses ProjectDependencyCache (with pinned artifacts pulled for dep-a/dep-b)
    _, _, chk_c1 = http_req("POST", f"/work/session/{sc1_sid}/check", user_uuid=alice_uuid, body={"kind": "CHECK"}, expect_statuses=(202,))
    _, j_chk_c1 = wait_job(sc1_sid, alice_uuid, chk_c1["data"]["jobId"], timeout_sec=120.0)
    assert_eq(j_chk_c1["state"], "PASSED", f"dep-c C1 CHECK failed: {j_chk_c1}")

    # Second run ACCEPTANCE -> MUST reuse cached upstream ProjectDependencyCache dirs!
    _, _, fc1 = http_req("POST", f"/work/session/{sc1_sid}/finish", user_uuid=alice_uuid, body={"review": "3-level transitive chain verified"}, expect_statuses=(202,))
    _, jc1 = wait_job(sc1_sid, alice_uuid, fc1["data"]["jobId"], timeout_sec=120.0)
    assert_eq(jc1["state"], "PASSED", f"dep-c C1 ACCEPTANCE failed: {jc1}")
    _, _, jc1_log = http_req("GET", f"/work/session/{sc1_sid}/job/{fc1['data']['jobId']}/log?offset=0&limit=65536", user_uuid=alice_uuid)
    assert_true("Reused cached upstream dep dep-a" in (jc1_log["data"].get("content") or "")
                and "Reused cached upstream dep dep-b" in (jc1_log["data"].get("content") or ""),
                f"Expected warm ProjectDependencyCache reuse in dep-c ACCEPTANCE log: {jc1_log['data']}")

    # 10. Guard checks:
    # 10a. Cycle rejection: dep-a -> dep-c (409)
    http_req("POST", "/api/admin/projects/dep-a/dependencies", token=admin_tok, body={
        "dependsOnProjectId": "dep-c",
    }, expect_statuses=(409,))

    # 10b. Diamond version conflict: dep-c directly pinning old dep-a@#k conflicts with dep-b -> dep-a@#(k+1) (409)
    http_req("POST", "/api/admin/projects/dep-c/dependencies", token=admin_tok, body={
        "dependsOnProjectId": "dep-a",
        "pinnedLeanRevisionSeq": dep_a_rev_k,
    }, expect_statuses=(409,))

    # 10c. Env mismatch rejection: create project with different toolchain (409)
    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "dep-other-env",
        "moduleRoot": "DepOtherEnv",
        "title": "Different Toolchain Project",
        "goal": "Env mismatch check",
        "leanToolchain": "leanprover/lean4:v4.17.0",
    }, expect_statuses=(201,))
    http_req("POST", "/api/admin/projects/dep-c/dependencies", token=admin_tok, body={
        "dependsOnProjectId": "dep-other-env",
    }, expect_statuses=(409,))

    # 10d. Toolchain lock when dependencies exist (both upstream dep-a and downstream dep-b return 409)
    http_req("PATCH", "/api/admin/projects/dep-a/config", token=admin_tok, body={
        "leanToolchain": "leanprover/lean4:v4.17.0",
    }, expect_statuses=(409,))
    http_req("PATCH", "/api/admin/projects/dep-b/config", token=admin_tok, body={
        "leanToolchain": "leanprover/lean4:v4.17.0",
    }, expect_statuses=(409,))

    # 10e. Static import removal guard: DELETE dep-b from dep-c fails with 409 when force=false, succeeds with force=true
    _, _, rem_blocked = http_req("DELETE", "/api/admin/projects/dep-c/dependencies/dep-b", token=admin_tok, expect_statuses=(409,))
    assert_true("DepB" in (rem_blocked.get("message") or ""), f"Expected DepB import warning: {rem_blocked}")
    _, _, rem_forced = http_req("DELETE", "/api/admin/projects/dep-c/dependencies/dep-b?force=true", token=admin_tok, expect_statuses=(200,))
    assert_eq(rem_forced["data"]["dependencies"], [])

    leaked_tx = int(psql_query("SELECT count(*) FROM pg_stat_activity WHERE datname='voirilean' AND state='idle in transaction';"))
    assert_eq(leaked_tx, 0, f"Detected {leaked_tx} leaked 'idle in transaction' PostgreSQL connections")
    record("T20", "inter_project_dependencies_transitive_pinning_and_guards", True)


def test_t21_agent_dependency_request_approval_workflow(users_ctx):
    alice_tok = users_ctx["alice"]["token"]
    alice_uuid = users_ctx["alice"]["uuid"]
    bob_uuid = users_ctx["bob"]["uuid"]
    admin_tok = users_ctx["admin"]["token"]
    ws_dir: Path = users_ctx["alice"]["wsDir"]

    # Create target project dep-req-proj with no active sessions for alice
    http_req("POST", "/api/admin/projects", token=admin_tok, body={
        "slug": "dep-req-proj",
        "moduleRoot": "DepReqProj",
        "title": "Dependency Request Workflow Project",
        "goal": "Verify Agent dependency request & admin approval flow",
        "leanToolchain": TOOLCHAIN_NAME,
        "config": {"requireCardNotes": False},
    }, expect_statuses=(201,))

    # 1. Agent (non-admin alice, NO active session!) runs vl.sh deps
    _, deps_out, _ = run_vl(ws_dir, ["deps", "--project", "dep-req-proj"])
    assert_eq(deps_out["dependencies"], [])

    # 2. Short reason (<10 chars) rejected with 400
    http_req("POST", "/work/project/dep-req-proj/dependency-requests", user_uuid=alice_uuid, body={
        "action": "ADD",
        "dependsOnProjectId": "dep-a",
        "reason": "too short",
    }, expect_statuses=(400,))

    # 3. Valid ADD request via vl.sh request-dep (no active session required!)
    _, req1_out, _ = run_vl(ws_dir, [
        "request-dep", "--project", "dep-req-proj",
        "--action", "ADD", "--upstream", "dep-a",
        "--reason", "Need DepA foundational definitions and lemmas for proofs",
    ])
    req1_id = req1_out["id"]
    assert_eq(req1_out["status"], "PENDING")
    assert_eq(req1_out["action"], "ADD")

    # 4. Duplicate PENDING request for same (project, upstream, action) rejected with 409
    http_req("POST", "/work/project/dep-req-proj/dependency-requests", user_uuid=alice_uuid, body={
        "action": "ADD",
        "dependsOnProjectId": "dep-a",
        "reason": "Duplicate request should fail with 409 conflict",
    }, expect_statuses=(409,))

    # 5. Non-admin cannot review (403); unrelated user bob cannot cancel alice's request (403); alice CAN self-cancel via CLI!
    http_req("POST", f"/api/admin/projects/dep-req-proj/dependency-requests/{req1_id}/review", token=alice_tok, body={
        "approved": True, "reviewNote": "Unauthorized self-approval",
    }, expect_statuses=(403,))
    http_req("DELETE", f"/work/project/dep-req-proj/dependency-requests/{req1_id}", user_uuid=bob_uuid, expect_statuses=(403,))
    _, cancel_out, _ = run_vl(ws_dir, ["cancel-dep-request", "--project", "dep-req-proj", req1_id])
    assert_eq(cancel_out["status"], "CANCELED")

    # 6. Resubmit ADD -> admin REJECTS with reviewNote -> status REJECTED & dependency NOT added
    _, _, req2 = http_req("POST", "/work/project/dep-req-proj/dependency-requests", user_uuid=alice_uuid, body={
        "action": "ADD",
        "dependsOnProjectId": "dep-a",
        "reason": "Second request to test admin rejection workflow",
    }, expect_statuses=(201,))
    req2_id = req2["data"]["id"]
    _, _, rej_res = http_req("POST", f"/api/admin/projects/dep-req-proj/dependency-requests/{req2_id}/review", token=admin_tok, body={
        "approved": False, "reviewNote": "Please narrow scope first",
    }, expect_statuses=(200,))
    assert_eq(rej_res["data"]["status"], "REJECTED")
    assert_eq(rej_res["data"]["reviewNote"], "Please narrow scope first")
    assert_eq(http_req("GET", "/api/projects/dep-req-proj/dependencies")[2]["data"]["dependencies"], [])

    # 7. Resubmit ADD pinning current dep-a revision; then advance dep-a by 1 Lean rev BEFORE admin approves!
    # Verifies snapshot freezing in submitDependencyRequest keeps the requested revision available for approval!
    dep_a_rev_before = int(psql_query("SELECT head_lean_revision_seq FROM projects WHERE id='dep-a';"))
    _, _, req3 = http_req("POST", "/work/project/dep-req-proj/dependency-requests", user_uuid=alice_uuid, body={
        "action": "ADD",
        "dependsOnProjectId": "dep-a",
        "targetLeanRevisionSeq": dep_a_rev_before,
        "reason": "Pinning exact current dep-a revision before upstream moves forward",
    }, expect_statuses=(201,))
    req3_id = req3["data"]["id"]

    # Advance dep-a by completing card A3
    http_req("POST", "/api/admin/cards", token=admin_tok, body={
        "projectId": "dep-a",
        "code": "A3",
        "title": "Advance dep-a after request",
        "ownedPaths": ["src/DepA/Impl/V3.lean"],
        "targetCode": "import DepA.Impl.V3\ntheorem verify_a3 : DepA.Impl.V3.v3 = 99 := rfl\n",
    }, expect_statuses=(201,))
    _, _, sa3 = http_req("POST", "/work/session", user_uuid=alice_uuid, body={"projectId": "dep-a", "cardId": "A3"}, expect_statuses=(201,))
    sa3_sid = sa3["data"]["sessionId"]
    http_req("POST", f"/work/session/{sa3_sid}/write_file", user_uuid=alice_uuid, body={
        "path": "src/DepA/Impl/V3.lean",
        "content": "namespace DepA.Impl.V3\ndef v3 : Nat := 99\nend DepA.Impl.V3\n",
    })
    _, _, fa3 = http_req("POST", f"/work/session/{sa3_sid}/finish", user_uuid=alice_uuid, body={"review": "Advance dep-a to v3"}, expect_statuses=(202,))
    assert_eq(wait_job(sa3_sid, alice_uuid, fa3["data"]["jobId"], timeout_sec=120.0)[1]["state"], "PASSED")
    dep_a_rev_latest = int(psql_query("SELECT head_lean_revision_seq FROM projects WHERE id='dep-a';"))
    assert_true(dep_a_rev_latest > dep_a_rev_before, "dep-a must advance beyond requested rev")

    # Admin approves req3 -> atomically adds dep-a pinned at dep_a_rev_before, updates lakefile.toml, bumps headLeanRevisionSeq!
    rev_before_app = int(psql_query("SELECT head_lean_revision_seq FROM projects WHERE id='dep-req-proj';"))
    _, _, app3 = http_req("POST", f"/api/admin/projects/dep-req-proj/dependency-requests/{req3_id}/review", token=admin_tok, body={
        "approved": True, "reviewNote": "Approved exact pinned rev",
    }, expect_statuses=(200,))
    assert_eq(app3["data"]["status"], "APPROVED")
    assert_eq(app3["data"]["appliedLeanRevisionSeq"], dep_a_rev_before)
    rev_after_app = int(psql_query("SELECT head_lean_revision_seq FROM projects WHERE id='dep-req-proj';"))
    assert_true(rev_after_app > rev_before_app, "Approving ADD request must advance head_lean_revision_seq")
    _, _, req_proj_lf = http_req("GET", "/api/document?projectId=dep-req-proj&path=lakefile.toml", token=admin_tok)
    assert_true(".voirilean-deps/dep-a" in req_proj_lf["data"]["content"], "Approving ADD must sync lakefile.toml")

    # 8. Submit UPGRADE request -> admin approves -> pin upgraded to dep_a_rev_latest
    _, _, req4 = http_req("POST", "/work/project/dep-req-proj/dependency-requests", user_uuid=alice_uuid, body={
        "action": "UPGRADE",
        "dependsOnProjectId": "dep-a",
        "reason": "Upgrade dep-a pin to incorporate V3 definitions",
    }, expect_statuses=(201,))
    _, _, app4 = http_req("POST", f"/api/admin/projects/dep-req-proj/dependency-requests/{req4['data']['id']}/review", token=admin_tok, body={
        "approved": True, "reviewNote": "Upgraded to latest dep-a",
    }, expect_statuses=(200,))
    assert_eq(app4["data"]["status"], "APPROVED")
    assert_eq(app4["data"]["appliedLeanRevisionSeq"], dep_a_rev_latest)
    deps_after_upg = http_req("GET", "/api/projects/dep-req-proj/dependencies")[2]["data"]["dependencies"]
    assert_eq(deps_after_upg[0]["pinnedLeanRevisionSeq"], dep_a_rev_latest)

    # 9. Submit REMOVE request -> admin approves -> dependency removed & lakefile cleaned
    _, _, req5 = http_req("POST", "/work/project/dep-req-proj/dependency-requests", user_uuid=alice_uuid, body={
        "action": "REMOVE",
        "dependsOnProjectId": "dep-a",
        "reason": "No longer need dep-a after refactoring proofs locally",
    }, expect_statuses=(201,))
    _, _, app5 = http_req("POST", f"/api/admin/projects/dep-req-proj/dependency-requests/{req5['data']['id']}/review", token=admin_tok, body={
        "approved": True, "reviewNote": "Removed cleanly",
    }, expect_statuses=(200,))
    assert_eq(app5["data"]["status"], "APPROVED")
    assert_eq(http_req("GET", "/api/projects/dep-req-proj/dependencies")[2]["data"]["dependencies"], [])
    _, _, req_proj_lf_clean = http_req("GET", "/api/document?projectId=dep-req-proj&path=lakefile.toml", token=admin_tok)
    assert_true(".voirilean-deps/dep-a" not in req_proj_lf_clean["data"]["content"], "Approving REMOVE must strip lakefile require")

    leaked_tx = int(psql_query("SELECT count(*) FROM pg_stat_activity WHERE datname='voirilean' AND state='idle in transaction';"))
    assert_eq(leaked_tx, 0, f"Detected {leaked_tx} leaked 'idle in transaction' PostgreSQL connections")
    record("T21", "agent_dependency_request_approval_workflow", True)


def wait_panel_job_log(job_id: str, token: str, timeout_sec: float = 120.0):
    """Polls GET /api/jobs/{jobId}/log until terminal eof, returning (final_state, full_log)."""
    offset = 0
    chunks = []
    state = "QUEUED"
    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        _, _, resp = http_req("GET", f"/api/jobs/{job_id}/log?offset={offset}&limit=65536", token=token)
        data = resp["data"]
        state = data["state"]
        if data.get("content"):
            chunks.append(data["content"])
        offset = data.get("nextOffset", offset)
        if data.get("eof"):
            return state, "".join(chunks)
        time.sleep(0.5)
    raise AssertionError(f"Timed out waiting for job {job_id} (last state={state})")


def test_t22_project_rebuild_verification_and_cache_prewarm(users_ctx):
    print("\n=== T22: One-Click Project Rebuild Verification & Central Cache Pre-Warm ===", flush=True)
    admin_tok = users_ctx["admin"]["token"]
    bob_tok = users_ctx["bob"]["token"]

    # 1. Verify e2e-flow is COMPLETED and capture pre-rebuild revision numbers
    _, _, proj_list_before = http_req("GET", "/api/projects", token=admin_tok)
    e2e_before = next((p for p in proj_list_before["data"]["projects"] if p["id"] == "e2e-flow"), None)
    assert_true(e2e_before is not None, "e2e-flow project must exist after T9")
    assert_eq(e2e_before["status"], "COMPLETED")
    prev_rev = e2e_before["headRevisionSeq"]
    prev_lean_rev = e2e_before["headLeanRevisionSeq"]

    # 2. Non-admin cannot trigger rebuild (403)
    http_req("POST", "/api/admin/projects/e2e-flow/rebuild", token=bob_tok, body={"clean": False}, expect_statuses=(403,))

    # 3. Admin triggers REBUILD on COMPLETED project e2e-flow (standard mode)
    _, _, rb1 = http_req("POST", "/api/admin/projects/e2e-flow/rebuild", token=admin_tok, body={"clean": False}, expect_statuses=(201,))
    rb1_id = rb1["data"]["jobId"]
    assert_eq(rb1["data"]["projectId"], "e2e-flow")
    assert_eq(rb1["data"]["moduleRoot"], "E2eFlow")
    assert_eq(rb1["data"]["targetLeanRevisionSeq"], prev_lean_rev)
    assert_eq(rb1["data"]["clean"], False)

    state1, log1 = wait_panel_job_log(rb1_id, admin_tok, timeout_sec=120.0)
    assert_eq(state1, "PASSED", f"e2e-flow REBUILD failed ({state1}):\n{log1[-1200:]}")
    assert_true("Axiom audit passed" in log1, f"REBUILD log must include explicit axiom audit pass:\n{log1[-800:]}")

    # 4. Verify COMPLETED status & revisions did NOT change, and buildCache is up-to-date
    _, _, proj_list_after = http_req("GET", "/api/projects", token=admin_tok)
    e2e_after = next(p for p in proj_list_after["data"]["projects"] if p["id"] == "e2e-flow")
    assert_eq(e2e_after["status"], "COMPLETED")
    assert_eq(e2e_after["headRevisionSeq"], prev_rev)
    assert_eq(e2e_after["headLeanRevisionSeq"], prev_lean_rev)
    bc = e2e_after["buildCache"]
    assert_true(bc["cached"] is True and bc["upToDate"] is True, f"Expected warmed up-to-date buildCache, got: {bc}")
    assert_eq(bc["cachedLeanRevisionSeq"], prev_lean_rev)
    assert_true(bc["cachedModules"] >= 1, f"Expected cachedModules >= 1, got: {bc}")
    assert_true(bc["activeRebuildJobId"] is None, f"activeRebuildJobId must be null after completion: {bc}")
    assert_eq(bc["lastRebuildJobId"], rb1_id)
    assert_eq(bc["lastRebuildState"], "PASSED")
    assert_true((TEST_DIR / "central" / "data" / "build-artifacts" / "projects" / "e2e-flow.json").is_file(),
                "Central build-artifacts/projects/e2e-flow.json must exist after REBUILD")

    # 5. Verify operations / history / monitor / queue-metrics handle session-less REBUILD jobs cleanly
    _, _, hist_resp = http_req("GET", "/api/operations/history?projectId=e2e-flow", token=admin_tok)
    rb_rows = [r for r in hist_resp["data"]["list"] if r["id"] == rb1_id]
    assert_eq(len(rb_rows), 1, "REBUILD job must appear in /api/operations/history list")
    assert_eq(rb_rows[0]["kind"], "REBUILD")
    assert_eq(rb_rows[0]["cardCode"], "REBUILD")
    assert_true(rb_rows[0].get("sessionId") is None, f"REBUILD OpsJobRow sessionId must be null, got: {rb_rows[0]}")
    http_req("GET", "/api/monitor?range=1h", token=admin_tok, expect_statuses=(200,))
    http_req("GET", "/api/queue-metrics", token=admin_tok, expect_statuses=(200,))

    # 6. Trigger clean=true REBUILD on dep-a (which has an active dependency snapshot) and verify clean flag + pinned backfill
    _, _, rb_clean = http_req("POST", "/api/admin/projects/dep-a/rebuild", token=admin_tok, body={"clean": True}, expect_statuses=(201,))
    rb_clean_id = rb_clean["data"]["jobId"]
    assert_eq(rb_clean["data"]["clean"], True)
    state_clean, log_clean = wait_panel_job_log(rb_clean_id, admin_tok, timeout_sec=120.0)
    assert_eq(state_clean, "PASSED", f"dep-a clean REBUILD failed ({state_clean}):\n{log_clean[-1200:]}")
    assert_true("Clean rebuild requested: skipping warm build seed & remote artifact pull" in log_clean,
                f"Expected clean rebuild notice in log:\n{log_clean[:800]}")
    assert_true((TEST_DIR / "central" / "data" / "build-artifacts" / "projects" / "dep-a.json").is_file(),
                "Central build-artifacts/projects/dep-a.json must exist after clean REBUILD")

    # 6b. Verify GET /api/jobs/{id}/detail returns newest-first attempts with structured multi-step progress
    _, _, job_detail_resp = http_req("GET", f"/api/jobs/{rb_clean_id}/detail", token=admin_tok, expect_statuses=(200,))
    jd = job_detail_resp["data"]
    assert_eq(jd["job"]["id"], rb_clean_id)
    assert_eq(jd["job"]["kind"], "REBUILD")
    assert_eq(jd["job"]["state"], "passed")
    assert_true(len(jd.get("attempts", [])) >= 1, f"Expected non-empty attempts in /api/jobs/{{id}}/detail: {jd}")
    att0 = jd["attempts"][0]
    assert_eq(att0["attempt"], 1)
    assert_eq(att0["state"], "passed")
    step_map = {s["key"]: s for s in att0.get("steps", [])}
    for req_key in ("queue", "sync_source", "source_check", "build_lib", "axiom_audit", "publish_cache"):
        assert_true(req_key in step_map, f"Missing expected step '{req_key}' in job detail steps: {list(step_map.keys())}")
    assert_eq(step_map["sync_cache"]["status"], "skipped", f"Clean REBUILD sync_cache must be skipped: {step_map['sync_cache']}")
    assert_eq(step_map["axiom_audit"]["status"], "passed", f"Clean REBUILD axiom_audit must be passed: {step_map['axiom_audit']}")
    assert_eq(step_map["publish_cache"]["status"], "passed", f"Clean REBUILD publish_cache must be passed: {step_map['publish_cache']}")

    # 7. Concurrent 409 guard & cancel of a QUEUED REBUILD job (temporarily pause central worker so job stays QUEUED)
    _, _, workers_resp = http_req("GET", "/api/monitor?range=1h", token=admin_tok)
    central_worker = next(w for w in workers_resp["data"]["nodes"] if w.get("isBuiltinCentral"))
    central_id = central_worker["id"]
    http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={
        "enabled": False,
        "configuredSlots": central_worker["configuredSlots"],
        "trusted": central_worker["trusted"],
        "allowDiagnostic": central_worker["allowDiagnostic"],
        "allowTypecheck": central_worker["allowTypecheck"],
        "allowAcceptance": central_worker["allowAcceptance"],
    }, expect_statuses=(200,))
    try:
        _, _, rb_q = http_req("POST", "/api/admin/projects/e2e-flow/rebuild", token=admin_tok, body={"clean": False}, expect_statuses=(201,))
        rb_q_id = rb_q["data"]["jobId"]
        assert_true(bool(rb_q["data"].get("warning")), "Expected offline trusted worker warning on queued REBUILD")

        # Duplicate REBUILD on same project must return 409 Conflict
        http_req("POST", "/api/admin/projects/e2e-flow/rebuild", token=admin_tok, body={"clean": False}, expect_statuses=(409,))

        # Project summary must reflect activeRebuildJobId == rb_q_id
        _, _, proj_list_q = http_req("GET", "/api/projects", token=admin_tok)
        e2e_q = next(p for p in proj_list_q["data"]["projects"] if p["id"] == "e2e-flow")
        assert_eq(e2e_q["buildCache"]["activeRebuildJobId"], rb_q_id)
        assert_eq(e2e_q["buildCache"]["activeRebuildState"], "QUEUED")

        # Cancel via standard /api/jobs/{id}/cancel
        _, _, cancel_res = http_req("POST", f"/api/jobs/{rb_q_id}/cancel", token=admin_tok,
                                    body={"reason": "T22 cancel rebuild test"}, expect_statuses=(200,))
        assert_eq(cancel_res["data"]["state"], "CANCELLED")
        assert_eq(cancel_res["data"]["kind"], "REBUILD")
        assert_true(cancel_res["data"].get("sessionId") is None, f"Cancelled REBUILD must have null sessionId: {cancel_res['data']}")
    finally:
        http_req("PATCH", f"/api/workers/{central_id}", token=admin_tok, body={
            "enabled": True,
            "configuredSlots": central_worker["configuredSlots"],
            "trusted": central_worker["trusted"],
            "allowDiagnostic": central_worker["allowDiagnostic"],
            "allowTypecheck": central_worker["allowTypecheck"],
            "allowAcceptance": central_worker["allowAcceptance"],
        }, expect_statuses=(200,))

    leaked_tx = int(psql_query("SELECT count(*) FROM pg_stat_activity WHERE datname='voirilean' AND state='idle in transaction';"))
    assert_eq(leaked_tx, 0, f"Detected {leaked_tx} leaked 'idle in transaction' PostgreSQL connections")
    record("T22", "project_rebuild_verification_and_cache_prewarm", True)


def main():
    assert_true(JAR_PATH.is_file(), f"Missing fatJar: {JAR_PATH}")
    assert_true((FRONTEND_DIST / "index.html").is_file(), f"Missing frontend dist: {FRONTEND_DIST}")
    clean_runtime_dirs()
    reset_postgres_schema()

    try:
        configure_central_and_t1()
        users_ctx = test_t2_auth_and_workspace_zip()
        test_t3_projects_rbac_and_cards(users_ctx)
        c01_sid = test_t4_work_apis_cli_and_timeout(users_ctx)
        test_t5_workers_and_auto_provision(users_ctx)
        test_t6_real_lean_diagnostics(users_ctx, c01_sid)
        test_t7_acceptance_audit_notes_and_merge(users_ctx, c01_sid)
        test_t8_panel_sse_monitor_and_static()
        test_t9_genesis_terminal_approval_lifecycle(users_ctx)
        test_t10_split_single_sink_dag_and_stubs(users_ctx)
        test_t11_invalid_statement_rollback_preserves_completed(users_ctx)
        test_t13_genesis_spec_split_and_approval_context(users_ctx)
        t12_sid, t12_diag_id = test_t12_zero_worker_resilience_and_bounded_cli(users_ctx)
        test_t14_builtin_central_executor_and_force_giveup(users_ctx, t12_sid, t12_diag_id)
        test_t15_maintenance_card_target_repair_and_recovery(users_ctx)
        test_t16_cancel_inflight_job_via_cli_and_web_api(users_ctx)
        test_t17_panel_card_detail_and_admin_mark_status(users_ctx)
        test_t18_serial_per_project_acceptance_and_cross_project_parallel(users_ctx)
        test_t19_project_code_stats_and_project_admin_rbac(users_ctx)
        test_t20_inter_project_dependencies_transitive_pinning_and_guards(users_ctx)
        test_t21_agent_dependency_request_approval_workflow(users_ctx)
        test_t22_project_rebuild_verification_and_cache_prewarm(users_ctx)
        REPORT["status"] = "PASSED"
        REPORT["finishedAt"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        (LOGS_DIR / "test-report.json").write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print("\nALL END-TO-END TESTS (T1~T22) PASSED!", flush=True)
    except Exception as exc:
        import traceback
        traceback.print_exc()
        REPORT["status"] = "FAILED"
        REPORT["error"] = str(exc)
        REPORT["finishedAt"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        LOGS_DIR.mkdir(parents=True, exist_ok=True)
        (LOGS_DIR / "test-report.json").write_text(json.dumps(REPORT, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(f"\nTEST SUITE FAILED: {exc}", file=sys.stderr, flush=True)
        sys.exit(1)
    finally:
        stop_all_daemons()


if __name__ == "__main__":
    main()
