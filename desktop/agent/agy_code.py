"""Antigravity CLI (agy) runner for FRIDAY Coding Space tasks.

Provides the same session contract that CodeProjects expects from PcAgent:
- dynamic model + thinking-level discovery via `agy models`
- isolated per-task runs in the task's git worktree via `agy --output-format stream-json`
- live transcript persistence in SQLite (text deltas, tool calls, outputs, errors, timing)
- conversation resumption across follow-ups, steer, and plan -> code transitions
- clean process-group cancellation on stop / steer / shutdown
"""
import asyncio
import contextlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import sqlite3
import time

from fastapi import HTTPException

LEVEL_ORDER = {'low': 0, 'medium': 1, 'high': 2, 'xhigh': 3, 'max': 4, 'neon': 0, 'carbon': 1, 'argon': 2}
ANSI_RE = re.compile(r'\x1b\[[0-9;?]*[A-Za-z]')
SPINNER_CHARS = '⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏'


def find_agy_binary() -> str | None:
    override = os.environ.get('FRIDAY_AGY_BIN')
    if override and Path(override).is_file():
        return override
    found = shutil.which('agy')
    if found:
        return found
    candidate = Path.home() / '.local' / 'bin' / 'agy'
    if candidate.is_file():
        return str(candidate)
    return None


def parse_agy_models(output: str) -> list[dict]:
    """Parse `agy models` output into structured model families and thinking levels."""
    cleaned = ANSI_RE.sub('', output).replace('\r', '\n')
    families: dict[str, list[dict]] = {}
    family_order: list[str] = []
    seen_ids: set[str] = set()
    for raw_line in cleaned.splitlines():
        line = raw_line.strip().lstrip(SPINNER_CHARS).strip()
        if not line or line.lower().startswith('fetching '):
            continue
        match = re.match(r'^([a-zA-Z0-9][a-zA-Z0-9._-]+)\s+(.+)$', line)
        if not match:
            continue
        model_id, label = match.group(1).strip(), match.group(2).strip()
        if model_id in seen_ids:
            continue
        seen_ids.add(model_id)
        paren = re.match(r'^(.+?)\s*\(([^()]+)\)\s*$', label)
        if paren:
            family, level = paren.group(1).strip(), paren.group(2).strip()
        else:
            family, level = label, 'Default'
        if family not in families:
            families[family] = []
            family_order.append(family)
        families[family].append({'id': model_id, 'label': label, 'level': level})
    result = []
    for name in family_order:
        levels = sorted(
            families[name],
            key=lambda item: (LEVEL_ORDER.get(item['level'].lower(), 50), item['level'].lower()),
        )
        result.append({'name': name, 'levels': levels})
    return result


def describe_agy_tool(tool: str, parameters: dict) -> str:
    params = parameters if isinstance(parameters, dict) else {}
    if tool == 'run_command':
        return str(params.get('CommandLine') or 'Run a command')[:200]
    if tool in ('view_file', 'read_file'):
        return f"Read {params.get('AbsolutePath') or params.get('Path') or ''}".strip()
    if tool in ('write_to_file', 'write_file'):
        return f"Write {params.get('TargetFile') or params.get('Path') or ''}".strip()
    if tool in ('replace_file_content', 'multi_replace_file_content', 'edit_file', 'sed_file'):
        return f"Edit {params.get('TargetFile') or params.get('Path') or ''}".strip()
    if tool == 'grep_search':
        return f"Search {params.get('Query') or ''}".strip()[:160]
    if tool == 'find_by_name':
        return f"Find {params.get('Pattern') or params.get('SearchDirectory') or ''}".strip()[:160]
    if tool == 'list_dir':
        return f"List {params.get('DirectoryPath') or ''}".strip()[:160]
    if tool == 'search_web':
        return f"Web search: {params.get('query') or ''}".strip()[:160]
    return tool or 'Tool'


def _trim_output(value) -> str:
    if not isinstance(value, str):
        return ''
    if len(value) > 1500:
        return '[Earlier output omitted]\n' + value[-1500:]
    return value


class AgyCodeRunner:
    """Manages Antigravity CLI coding sessions backed by SQLite."""

    MODEL_CACHE_TTL = 300.0

    def __init__(self, root: Path, binary: str | None = None):
        self.root = Path(root)
        self.root.mkdir(parents=True, exist_ok=True)
        self.db_path = self.root / 'agy.sqlite3'
        self._binary_override = binary
        self._models_cache: tuple[float, list[dict]] | None = None
        self._procs: dict[str, asyncio.subprocess.Process] = {}
        self._tasks: dict[str, asyncio.Task] = {}
        self._locks: dict[str, asyncio.Lock] = {}
        self._init_db()

    def binary(self) -> str | None:
        return self._binary_override or find_agy_binary()

    def db(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.db_path)
        conn.row_factory = sqlite3.Row
        return conn

    def _init_db(self) -> None:
        with self.db() as conn:
            conn.executescript(
                '''
                CREATE TABLE IF NOT EXISTS agy_sessions(
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    created REAL NOT NULL,
                    state TEXT NOT NULL,
                    directory TEXT,
                    agent TEXT NOT NULL,
                    model_id TEXT NOT NULL,
                    model_label TEXT NOT NULL,
                    conversation_id TEXT,
                    failure_reason TEXT,
                    started_at REAL,
                    elapsed_seconds REAL NOT NULL DEFAULT 0,
                    turn_count INTEGER NOT NULL DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS agy_items(
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL,
                    item_id TEXT NOT NULL,
                    role TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    tool TEXT,
                    status TEXT,
                    title TEXT,
                    text TEXT,
                    output TEXT,
                    UNIQUE(session_id, item_id)
                );
                '''
            )
            # Any session left busy across a server restart has no live subprocess.
            conn.execute(
                "UPDATE agy_sessions SET state='error', "
                "failure_reason=COALESCE(failure_reason, 'Interrupted by server restart') "
                "WHERE state='busy'"
            )

    def _lock(self, session_id: str) -> asyncio.Lock:
        lock = self._locks.get(session_id)
        if lock is None:
            lock = asyncio.Lock()
            self._locks[session_id] = lock
        return lock

    async def list_models(self, *, refresh: bool = False) -> dict:
        binary = self.binary()
        if not binary:
            return {'available': False, 'default_model': None, 'families': []}
        now = time.monotonic()
        if not refresh and self._models_cache and (now - self._models_cache[0]) < self.MODEL_CACHE_TTL:
            families = self._models_cache[1]
        else:
            families = await self._fetch_models(binary)
            if families:
                self._models_cache = (now, families)
        all_ids = [lvl['id'] for fam in families for lvl in fam['levels']]
        default_model = 'gemini-4-neon-high' if 'gemini-4-neon-high' in all_ids else (all_ids[0] if all_ids else None)
        return {'available': bool(families), 'default_model': default_model, 'families': families}

    async def _fetch_models(self, binary: str) -> list[dict]:
        env = self._env()
        proc = None
        try:
            proc = await asyncio.create_subprocess_exec(
                binary, 'models',
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                env=env,
            )
            out, _ = await asyncio.wait_for(proc.communicate(), timeout=20)
            if proc.returncode != 0:
                return []
            return parse_agy_models(out.decode('utf-8', errors='replace'))
        except (OSError, asyncio.TimeoutError):
            if proc and proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    proc.kill()
                with contextlib.suppress(Exception):
                    await proc.wait()
            return []

    async def resolve_model(self, model_id: str | None) -> tuple[str, str]:
        info = await self.list_models()
        if not info['available']:
            raise HTTPException(503, 'Antigravity CLI (agy) is not available on this PC')
        lookup = {lvl['id']: lvl['label'] for fam in info['families'] for lvl in fam['levels']}
        chosen = (model_id or '').strip() or info['default_model']
        if not chosen or chosen not in lookup:
            raise HTTPException(422, f'Unknown Antigravity model: {model_id}')
        return chosen, lookup[chosen]

    def _env(self) -> dict[str, str]:
        env = dict(os.environ)
        local_bin = str(Path.home() / '.local' / 'bin')
        path_parts = [p for p in env.get('PATH', '').split(os.pathsep) if p]
        if local_bin not in path_parts:
            env['PATH'] = os.pathsep.join([local_bin, *path_parts])
        env.setdefault('HOME', str(Path.home()))
        env.update(GIT_TERMINAL_PROMPT='0', GH_PROMPT_DISABLED='1', PAGER='cat')
        return env

    def active_count(self) -> int:
        return sum(1 for task in self._tasks.values() if not task.done())

    def record(self, session_id: str) -> dict:
        with self.db() as conn:
            row = conn.execute('SELECT * FROM agy_sessions WHERE id=?', (session_id,)).fetchone()
        if not row:
            raise HTTPException(404, 'Not one of FRIDAY’s Antigravity sessions')
        return dict(row)

    def agent_of(self, session_id: str) -> str:
        return self.record(session_id)['agent']

    def set_agent(self, session_id: str, agent: str) -> None:
        self.record(session_id)
        with self.db() as conn:
            conn.execute('UPDATE agy_sessions SET agent=? WHERE id=?', (agent, session_id))

    async def create_idle(self, title: str, directory: str | None, agent: str, model_id: str | None) -> dict:
        resolved_id, label = await self.resolve_model(model_id)
        sid = 'agy_' + secrets.token_hex(8)
        with self.db() as conn:
            conn.execute(
                'INSERT INTO agy_sessions(id,title,created,state,directory,agent,model_id,model_label) VALUES(?,?,?,?,?,?,?,?)',
                (sid, title, time.time(), 'idle', directory, agent, resolved_id, label),
            )
        return {'id': sid, 'title': title, 'model_id': resolved_id, 'model_label': label}

    async def start(self, title: str, prompt: str, directory: str | None, agent: str, model_id: str | None) -> dict:
        if self.active_count() >= 4:
            raise HTTPException(409, 'Four Antigravity coding tasks are already active')
        created = await self.create_idle(title, directory, agent, model_id)
        try:
            await self.send(created['id'], prompt)
        except Exception:
            with self.db() as conn:
                conn.execute("UPDATE agy_sessions SET state='error' WHERE id=?", (created['id'],))
            raise
        return created

    def _upsert_item(self, session_id: str, item_id: str, role: str, kind: str, *,
                     tool: str | None = None, status: str | None = None,
                     title: str | None = None, text: str | None = None, output: str | None = None) -> None:
        with self.db() as conn:
            conn.execute(
                '''
                INSERT INTO agy_items(session_id,item_id,role,kind,tool,status,title,text,output)
                VALUES(?,?,?,?,?,?,?,?,?)
                ON CONFLICT(session_id,item_id) DO UPDATE SET
                    status=COALESCE(excluded.status, agy_items.status),
                    title=COALESCE(excluded.title, agy_items.title),
                    text=COALESCE(excluded.text, agy_items.text),
                    output=COALESCE(excluded.output, agy_items.output)
                ''',
                (session_id, item_id, role, kind, tool, status, title, text, output),
            )

    def _append_text(self, session_id: str, item_id: str, delta: str) -> None:
        if not delta:
            return
        with self.db() as conn:
            row = conn.execute(
                'SELECT text FROM agy_items WHERE session_id=? AND item_id=?',
                (session_id, item_id),
            ).fetchone()
            if row is None:
                conn.execute(
                    'INSERT INTO agy_items(session_id,item_id,role,kind,text) VALUES(?,?,?,?,?)',
                    (session_id, item_id, 'assistant', 'text', delta[-20000:]),
                )
            else:
                updated = ((row['text'] or '') + delta)[-20000:]
                conn.execute(
                    'UPDATE agy_items SET text=? WHERE session_id=? AND item_id=?',
                    (updated, session_id, item_id),
                )

    def _build_args(self, binary: str, rec: dict, prompt: str) -> list[str]:
        args = [binary, '--output-format', 'stream-json', '--model', rec['model_id']]
        if rec.get('conversation_id'):
            args += ['--conversation', rec['conversation_id']]
        if rec['agent'] == 'friday-code-plan':
            args += ['--mode', 'plan']
        else:
            args += ['--dangerously-skip-permissions']
        args.append(f'--print={prompt}')
        return args

    async def send(self, session_id: str, text: str) -> None:
        async with self._lock(session_id):
            rec = self.record(session_id)
            running = self._tasks.get(session_id)
            if running and not running.done():
                raise HTTPException(409, 'This PC task is already working')
            binary = self.binary()
            if not binary:
                raise HTTPException(503, 'Antigravity CLI (agy) is not available on this PC')
            turn = int(rec.get('turn_count') or 0) + 1
            now = time.time()
            self._upsert_item(session_id, f'turn{turn}-user', 'user', 'text', text=text[-20000:])
            with self.db() as conn:
                conn.execute(
                    "UPDATE agy_sessions SET state='busy',failure_reason=NULL,started_at=?,turn_count=? WHERE id=?",
                    (now, turn, session_id),
                )
            args = self._build_args(binary, rec, text)
            cwd = rec['directory'] if rec.get('directory') and Path(rec['directory']).is_dir() else str(Path.home())
            try:
                proc = await asyncio.create_subprocess_exec(
                    *args,
                    cwd=cwd,
                    env=self._env(),
                    stdin=asyncio.subprocess.DEVNULL,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                    limit=4 * 1024 * 1024,
                    start_new_session=True,
                )
            except OSError as err:
                reason = f'Could not start Antigravity CLI: {err}'
                self._upsert_item(session_id, f'turn{turn}-start-err', 'assistant', 'error', text=reason)
                with self.db() as conn:
                    conn.execute("UPDATE agy_sessions SET state='error',failure_reason=? WHERE id=?", (reason, session_id))
                raise HTTPException(502, reason) from None
            self._procs[session_id] = proc
            self._tasks[session_id] = asyncio.create_task(self._consume(session_id, turn, proc, now))

    async def _consume(self, session_id: str, turn: int, proc: asyncio.subprocess.Process, started_at: float) -> None:
        saw_text = False
        saw_error = False
        stderr_task = asyncio.create_task(proc.stderr.read()) if proc.stderr else None
        try:
            assert proc.stdout is not None
            while True:
                raw_line = await proc.stdout.readline()
                if not raw_line:
                    break
                line = raw_line.decode('utf-8', errors='replace').strip()
                if not line or not line.startswith('{'):
                    continue
                try:
                    event = json.loads(line)
                except ValueError:
                    continue
                kind = event.get('event')
                if kind == 'init':
                    conv_id = event.get('conversation_id')
                    if conv_id:
                        with self.db() as conn:
                            conn.execute('UPDATE agy_sessions SET conversation_id=? WHERE id=?', (conv_id, session_id))
                elif kind == 'step_update':
                    upd = event.get('step_update') or {}
                    conv_id = upd.get('conversation_id')
                    if conv_id:
                        with self.db() as conn:
                            conn.execute(
                                'UPDATE agy_sessions SET conversation_id=COALESCE(conversation_id, ?) WHERE id=?',
                                (conv_id, session_id),
                            )
                    step_type = upd.get('step_type')
                    step_index = upd.get('step_index', 0)
                    state = upd.get('state')
                    if step_type == 'agent_response':
                        delta = upd.get('text_delta') or ''
                        if delta:
                            saw_text = True
                            self._append_text(session_id, f'turn{turn}-step{step_index}', delta)
                    elif step_type == 'tool':
                        info = upd.get('tool_info') or {}
                        tool_name = upd.get('tool_name') or info.get('name') or 'tool'
                        params = info.get('parameters') or {}
                        status = 'running' if state == 'ACTIVE' else ('error' if state == 'ERROR' else 'completed')
                        out_raw = info.get('output') or info.get('error') or ''
                        self._upsert_item(
                            session_id,
                            f'turn{turn}-tool{step_index}',
                            'assistant',
                            'tool',
                            tool=tool_name,
                            status=status,
                            title=describe_agy_tool(tool_name, params),
                            output=_trim_output(out_raw),
                        )
                elif kind == 'result':
                    res = event.get('result') or {}
                    conv_id = res.get('conversation_id')
                    if conv_id:
                        with self.db() as conn:
                            conn.execute('UPDATE agy_sessions SET conversation_id=? WHERE id=?', (conv_id, session_id))
                    status = str(res.get('status') or '').upper()
                    error_msg = res.get('error') or ''
                    if status == 'ERROR' or error_msg:
                        saw_error = True
                        msg = str(error_msg or 'Antigravity CLI returned an error')[:2000]
                        self._upsert_item(session_id, f'turn{turn}-error', 'assistant', 'error', text=msg)
                        with self.db() as conn:
                            conn.execute("UPDATE agy_sessions SET state='error',failure_reason=? WHERE id=?", (msg, session_id))
                    else:
                        response_text = res.get('response') or ''
                        if response_text and not saw_text:
                            saw_text = True
                            self._upsert_item(session_id, f'turn{turn}-final', 'assistant', 'text', text=response_text[-20000:])
            code = await proc.wait()
            stderr_text = ''
            if stderr_task:
                with contextlib.suppress(Exception):
                    stderr_text = (await stderr_task).decode('utf-8', errors='replace').strip()
            elapsed_delta = max(0.0, time.time() - started_at)
            with self.db() as conn:
                current = conn.execute('SELECT state FROM agy_sessions WHERE id=?', (session_id,)).fetchone()
                cur_state = current['state'] if current else 'idle'
                if cur_state == 'cancelled':
                    conn.execute(
                        "UPDATE agy_items SET status='cancelled' WHERE session_id=? AND kind='tool' AND status IN ('pending','running')",
                        (session_id,),
                    )
                    conn.execute(
                        'UPDATE agy_sessions SET elapsed_seconds=elapsed_seconds+?, started_at=NULL WHERE id=?',
                        (elapsed_delta, session_id),
                    )
                elif code != 0 and not saw_error:
                    msg = (stderr_text[-1000:] if stderr_text else f'Antigravity CLI exited with status {code}')
                    conn.execute(
                        'INSERT OR REPLACE INTO agy_items(session_id,item_id,role,kind,text) VALUES(?,?,?,?,?)',
                        (session_id, f'turn{turn}-exit-error', 'assistant', 'error', msg),
                    )
                    conn.execute(
                        "UPDATE agy_sessions SET state='error',failure_reason=?,elapsed_seconds=elapsed_seconds+?,started_at=NULL WHERE id=?",
                        (msg, elapsed_delta, session_id),
                    )
                else:
                    next_state = 'error' if (saw_error or cur_state == 'error') else 'idle'
                    conn.execute(
                        'UPDATE agy_sessions SET state=?,elapsed_seconds=elapsed_seconds+?,started_at=NULL WHERE id=?',
                        (next_state, elapsed_delta, session_id),
                    )
        except asyncio.CancelledError:
            with contextlib.suppress(Exception):
                if stderr_task and not stderr_task.done():
                    stderr_task.cancel()
            raise
        except Exception as err:
            msg = f'Antigravity stream error: {err}'
            self._upsert_item(session_id, f'turn{turn}-stream-err', 'assistant', 'error', text=msg)
            with self.db() as conn:
                conn.execute(
                    "UPDATE agy_sessions SET state='error',failure_reason=?,started_at=NULL WHERE id=?",
                    (msg, session_id),
                )
        finally:
            if self._procs.get(session_id) is proc:
                self._procs.pop(session_id, None)

    async def cancel(self, session_id: str) -> dict:
        self.record(session_id)
        with self.db() as conn:
            conn.execute("UPDATE agy_sessions SET state='cancelled',started_at=NULL WHERE id=?", (session_id,))
            conn.execute(
                "UPDATE agy_items SET status='cancelled' WHERE session_id=? AND kind='tool' AND status IN ('pending','running')",
                (session_id,),
            )
        proc = self._procs.get(session_id)
        if proc and proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                os.killpg(proc.pid, signal.SIGTERM)
            try:
                await asyncio.wait_for(proc.wait(), timeout=5.0)
            except asyncio.TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    os.killpg(proc.pid, signal.SIGKILL)
                with contextlib.suppress(Exception):
                    await proc.wait()
        task = self._tasks.pop(session_id, None)
        if task and not task.done():
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await task
        self._procs.pop(session_id, None)
        return {'cancelled': True}

    async def view(self, session_id: str, since: str | None = None) -> dict:
        rec = self.record(session_id)
        task = self._tasks.get(session_id)
        busy = bool(task and not task.done())
        with self.db() as conn:
            rows = conn.execute(
                'SELECT item_id, role, kind, tool, status, title, text, output FROM agy_items WHERE session_id=? ORDER BY seq ASC',
                (session_id,),
            ).fetchall()
        items = []
        for row in rows[-200:]:
            if row['kind'] == 'tool':
                items.append({
                    'id': row['item_id'],
                    'role': 'assistant',
                    'kind': 'tool',
                    'tool': row['tool'] or 'tool',
                    'status': row['status'] or 'completed',
                    'title': row['title'] or row['tool'] or 'Tool',
                    'output': row['output'] or '',
                })
            else:
                items.append({
                    'id': row['item_id'],
                    'role': row['role'],
                    'kind': row['kind'],
                    'text': (row['text'] or '')[-20000:],
                })
        elapsed = float(rec.get('elapsed_seconds') or 0.0)
        if busy and rec.get('started_at'):
            elapsed += max(0.0, time.time() - float(rec['started_at']))
        timing = {'elapsed_seconds': round(elapsed, 3), 'models': [f"agy/{rec['model_id']}"]} if elapsed > 0 or busy else None
        return {
            'id': session_id,
            'title': rec['title'],
            'busy': busy,
            'model_choice': 'agy',
            'model_id': rec['model_id'],
            'timing': timing,
            'state': 'busy' if busy else rec['state'],
            'model': rec['model_label'] or rec['model_id'],
            'items': items,
            'permissions': [],
            'questions': [],
        }

    async def history(self, session_id: str, before: str | None = None) -> dict:
        view = await self.view(session_id)
        return {'items': view['items'], 'before': None}

    async def stop(self) -> None:
        for sid in list(self._procs):
            with contextlib.suppress(Exception):
                await self.cancel(sid)
