"""Proactive agent core: standing goals, live read-only signal watchers, and propose-first nudges.

By default, FRIDAY runs only low-risk read-only checks (follow-ups, upcoming calendar
events, web/price change searches, stalled tasks, and opt-in email triage) and drafts
proposed actions for one-tap user approval. Every approval, snooze, or dismissal updates
preference weights so FRIDAY adapts to what the user actually wants to hear about.
"""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
import hashlib
import json
import sqlite3
import time
import uuid
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field

from .briefing import quiet


class Strict(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)


class GoalCreate(Strict):
    title: str = Field(min_length=1, max_length=200)
    description: str = Field(default='', max_length=1000)
    kind: str = Field(default='general', pattern=r'^(watch|followup|coding|calendar|general)$')
    check_query: str = Field(default='', max_length=500)
    cadence_minutes: int = Field(default=240, ge=15, le=10080)
    autonomy: str = Field(default='propose_first', pattern=r'^(propose_first|notify_only|auto_readonly)$')
    scope: str = Field(default='', max_length=100)


class GoalUpdate(Strict):
    status: str | None = Field(default=None, pattern=r'^(active|paused|completed)$')
    cadence_minutes: int | None = Field(default=None, ge=15, le=10080)
    autonomy: str | None = Field(default=None, pattern=r'^(propose_first|notify_only|auto_readonly)$')
    description: str | None = Field(default=None, max_length=1000)


class SignalConfig(Strict):
    followups: bool = True
    calendar: bool = True
    web_watch: bool = True
    tasks: bool = True
    email: bool = False
    calendar_lead_minutes: int = Field(default=60, ge=15, le=240)


class SnoozeRequest(Strict):
    hours: int = Field(default=2, ge=1, le=72)


class EvaluateRequest(Strict):
    scope: str = Field(default='', max_length=100)
    force: bool = False


class ProactiveEngine:
    """Tracks standing goals, evaluates live read-only signals, and manages propose-first nudges."""

    def __init__(self, root: Path | str, briefing=None, approvals=None, accounts=None, search=None, now=time.time):
        self.root = Path(root)
        self.path = self.root / 'proactive.sqlite'
        self.briefing = briefing
        self.approvals = approvals
        self.accounts = accounts
        self.search = search
        self.now = now
        self.root.mkdir(parents=True, exist_ok=True)
        with self.db() as db:
            db.executescript('''
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS goals(
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    description TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    check_query TEXT NOT NULL,
                    cadence_minutes INTEGER NOT NULL,
                    autonomy TEXT NOT NULL,
                    scope TEXT NOT NULL,
                    status TEXT NOT NULL,
                    last_checked REAL NOT NULL,
                    last_signal TEXT NOT NULL,
                    created REAL NOT NULL,
                    updated REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS nudges(
                    id TEXT PRIMARY KEY,
                    goal_id TEXT,
                    source_key TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    title TEXT NOT NULL,
                    summary TEXT NOT NULL,
                    rationale TEXT NOT NULL,
                    proposed_action TEXT NOT NULL,
                    priority TEXT NOT NULL,
                    status TEXT NOT NULL,
                    snooze_until REAL NOT NULL,
                    created REAL NOT NULL,
                    updated REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS feedback(
                    kind TEXT PRIMARY KEY,
                    approved INTEGER NOT NULL DEFAULT 0,
                    snoozed INTEGER NOT NULL DEFAULT 0,
                    dismissed INTEGER NOT NULL DEFAULT 0,
                    updated REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS signal_settings(
                    id INTEGER PRIMARY KEY,
                    value TEXT NOT NULL,
                    updated REAL NOT NULL
                );
            ''')
        self.path.chmod(0o600)

    def db(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.path, timeout=3)
        conn.row_factory = sqlite3.Row
        return conn

    # ---- Signal Settings -----------------------------------------------------

    def signals(self) -> dict[str, Any]:
        defaults = SignalConfig().model_dump()
        with self.db() as db:
            row = db.execute('SELECT value FROM signal_settings WHERE id=1').fetchone()
        if row:
            try:
                saved = json.loads(row['value'])
                if isinstance(saved, dict):
                    defaults.update({k: saved[k] for k in defaults if k in saved})
            except (ValueError, TypeError):
                pass
        return defaults

    def set_signals(self, body: SignalConfig) -> dict[str, Any]:
        data = body.model_dump()
        with self.db() as db:
            db.execute('INSERT OR REPLACE INTO signal_settings VALUES(1,?,?)', (json.dumps(data), self.now()))
        return data

    # ---- Goals ---------------------------------------------------------------

    def list_goals(self, scope: str = '') -> list[dict[str, Any]]:
        with self.db() as db:
            rows = db.execute(
                "SELECT * FROM goals WHERE status IN ('active','paused') AND (scope='' OR scope=?) "
                "ORDER BY CASE status WHEN 'active' THEN 0 ELSE 1 END, updated DESC LIMIT 100",
                (scope,),
            ).fetchall()
        return [dict(r) for r in rows]

    def create_goal(self, body: GoalCreate) -> dict[str, Any]:
        title = body.title.strip()
        if not title:
            raise ValueError('Goal title cannot be blank')
        now = self.now()
        gid = uuid.uuid4().hex
        with self.db() as db:
            if db.execute("SELECT count(*) FROM goals WHERE status IN ('active','paused')").fetchone()[0] >= 50:
                raise ValueError('Complete or remove an existing goal first (50 goal limit)')
            db.execute(
                'INSERT INTO goals VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)',
                (
                    gid, title, body.description.strip(), body.kind, body.check_query.strip(),
                    body.cadence_minutes, body.autonomy, body.scope, 'active', 0.0, '', now, now,
                ),
            )
            row = db.execute('SELECT * FROM goals WHERE id=?', (gid,)).fetchone()
        return dict(row)

    def update_goal(self, goal_id: str, body: GoalUpdate) -> dict[str, Any]:
        now = self.now()
        with self.db() as db:
            row = db.execute('SELECT * FROM goals WHERE id=?', (goal_id,)).fetchone()
            if not row:
                raise ValueError('Goal not found')
            status = body.status if body.status is not None else row['status']
            cadence = body.cadence_minutes if body.cadence_minutes is not None else row['cadence_minutes']
            autonomy = body.autonomy if body.autonomy is not None else row['autonomy']
            desc = body.description.strip() if body.description is not None else row['description']
            db.execute(
                'UPDATE goals SET status=?, cadence_minutes=?, autonomy=?, description=?, updated=? WHERE id=?',
                (status, cadence, autonomy, desc, now, goal_id),
            )
            if status != 'active':
                db.execute("UPDATE nudges SET status='dismissed', updated=? WHERE goal_id=? AND status='pending'", (now, goal_id))
            updated = db.execute('SELECT * FROM goals WHERE id=?', (goal_id,)).fetchone()
        return dict(updated)

    def delete_goal(self, goal_id: str) -> dict[str, Any]:
        with self.db() as db:
            changed = db.execute('DELETE FROM goals WHERE id=?', (goal_id,)).rowcount
            db.execute('DELETE FROM nudges WHERE goal_id=?', (goal_id,))
        if not changed:
            raise ValueError('Goal not found')
        return {'deleted': True}

    # ---- Feedback / Preference Learning --------------------------------------

    def _record_feedback(self, db: sqlite3.Connection, kind: str, field: str, now: float) -> None:
        if field not in ('approved', 'snoozed', 'dismissed'):
            return
        db.execute(
            f"INSERT INTO feedback(kind, {field}, updated) VALUES(?, 1, ?) "
            f"ON CONFLICT(kind) DO UPDATE SET {field} = {field} + 1, updated = excluded.updated",
            (kind, now),
        )

    def preferences_summary(self) -> dict[str, dict[str, int]]:
        with self.db() as db:
            rows = db.execute('SELECT kind, approved, snoozed, dismissed FROM feedback').fetchall()
        return {r['kind']: {'approved': r['approved'], 'snoozed': r['snoozed'], 'dismissed': r['dismissed']} for r in rows}

    def _kind_cooled_down(self, db: sqlite3.Connection, kind: str) -> bool:
        """If the user repeatedly dismisses a nudge kind without approving, dampen it."""
        row = db.execute('SELECT approved, dismissed FROM feedback WHERE kind=?', (kind,)).fetchone()
        if not row:
            return False
        return row['dismissed'] >= 5 and row['approved'] == 0

    # ---- Nudges & Live Signal Evaluation -------------------------------------

    def _format_nudge(self, row: sqlite3.Row) -> dict[str, Any]:
        d = dict(row)
        try:
            d['proposed_action'] = json.loads(d['proposed_action'])
        except (ValueError, TypeError):
            d['proposed_action'] = {}
        return d

    def list_nudges(self, include_snoozed: bool = False) -> dict[str, Any]:
        now = self.now()
        with self.db() as db:
            db.execute(
                "UPDATE nudges SET status='pending', updated=? WHERE status='snoozed' AND snooze_until<=?",
                (now, now),
            )
            if include_snoozed:
                rows = db.execute(
                    "SELECT * FROM nudges WHERE status IN ('pending','snoozed') "
                    "ORDER BY CASE priority WHEN 'high' THEN 0 WHEN 'normal' THEN 1 ELSE 2 END, created DESC LIMIT 25"
                ).fetchall()
            else:
                rows = db.execute(
                    "SELECT * FROM nudges WHERE status='pending' "
                    "ORDER BY CASE priority WHEN 'high' THEN 0 WHEN 'normal' THEN 1 ELSE 2 END, created DESC LIMIT 25"
                ).fetchall()
        return {
            'items': [self._format_nudge(r) for r in rows],
            'preferences': self.preferences_summary(),
            'signals': self.signals(),
        }

    def _upsert_nudge(
        self,
        db: sqlite3.Connection,
        *,
        goal_id: str | None,
        source_key: str,
        kind: str,
        title: str,
        summary: str,
        rationale: str,
        proposed_action: dict[str, Any],
        priority: str,
        now: float,
    ) -> bool:
        existing = db.execute(
            "SELECT id, status FROM nudges WHERE source_key=? AND status IN ('pending','snoozed','dismissed','approved') "
            "ORDER BY created DESC LIMIT 1",
            (source_key,),
        ).fetchone()
        if existing:
            return False
        nid = uuid.uuid4().hex
        db.execute(
            'INSERT INTO nudges VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)',
            (
                nid, goal_id, source_key, kind, title[:200], summary[:600], rationale[:400],
                json.dumps(proposed_action, ensure_ascii=False), priority, 'pending', 0.0, now, now,
            ),
        )
        return True

    async def _run_web_watch(self, query: str) -> tuple[str, str, str] | None:
        """Runs a read-only web search and returns (fingerprint, headline_summary, top_url)."""
        if self.search is None or not query.strip():
            return None
        try:
            raw = await self.search(query.strip(), 5)
        except Exception:
            return None
        results = raw.get('results') if isinstance(raw, dict) else (raw if isinstance(raw, list) else [])
        if not isinstance(results, list) or not results:
            return None
        top = []
        for item in results[:3]:
            if not isinstance(item, dict):
                continue
            title = str(item.get('title') or '').strip()[:140]
            snippet = str(item.get('content') or item.get('snippet') or '').strip()[:200]
            url = str(item.get('url') or '').strip()[:300]
            if title or snippet:
                top.append((title, snippet, url))
        if not top:
            return None
        fp = hashlib.sha256(json.dumps([(t, s) for t, s, _ in top], ensure_ascii=False).encode()).hexdigest()[:16]
        lead_title, lead_snippet, lead_url = top[0]
        summary = f"{lead_title}: {lead_snippet}" if lead_snippet else lead_title
        return fp, summary[:450], lead_url

    async def evaluate(self, scope: str = '', force: bool = False) -> dict[str, Any]:
        """Run low-risk read-only signal checks and draft propose-first nudges."""
        now = self.now()
        sig = self.signals()
        silent = False
        brief_cfg: dict[str, Any] = {}
        if self.briefing is not None:
            try:
                brief_cfg = self.briefing.settings()
                silent = quiet(brief_cfg, now)
                if silent and not force:
                    return {**self.list_nudges(), 'quiet': True, 'notify': False, 'created': 0}
            except Exception:
                pass

        # Perform async read-only fetches outside the SQLite write lock.
        upcoming_events: list[dict[str, Any]] = []
        if sig['calendar'] and self.accounts is not None and brief_cfg.get('calendar_account_id'):
            try:
                tz = ZoneInfo(brief_cfg.get('timezone') or 'UTC')
                start_dt = datetime.fromtimestamp(now, tz)
                end_dt = start_dt + timedelta(minutes=int(sig['calendar_lead_minutes']))
                cal_res = await self.accounts.read_calendar(
                    brief_cfg['calendar_account_id'], start_dt.isoformat(), end_dt.isoformat(), 10
                )
                upcoming_events = cal_res.get('events') or []
            except Exception:
                upcoming_events = []

        unread_mail: list[tuple[str, dict[str, Any]]] = []
        if sig['email'] and self.accounts is not None and getattr(self.accounts, 'vault', None) is not None:
            try:
                for acc in self.accounts.vault.list()[:3]:
                    aid = acc.get('id')
                    if not aid:
                        continue
                    try:
                        res = await self.accounts.read_messages(aid, query='is:unread', limit=3)
                    except Exception:
                        continue
                    for msg in (res.get('messages') or [])[:3]:
                        if isinstance(msg, dict) and msg.get('id'):
                            unread_mail.append((aid, msg))
            except Exception:
                unread_mail = []

        with self.db() as db:
            due_goals = [
                dict(r) for r in db.execute(
                    "SELECT * FROM goals WHERE status='active' AND (scope='' OR scope=?)", (scope,)
                ).fetchall()
            ]

        web_results: dict[str, tuple[str, str, str]] = {}
        if sig['web_watch'] and self.search is not None:
            for g in due_goals:
                interval = max(15, int(g['cadence_minutes'])) * 60
                if not force and (now - float(g['last_checked'])) < interval:
                    continue
                if g['kind'] == 'watch' and g['check_query']:
                    res = await self._run_web_watch(g['check_query'])
                    if res is not None:
                        web_results[g['id']] = res

        created = 0
        with self.db() as db:
            # 1. Overdue & due-soon follow-ups
            if sig['followups'] and self.briefing is not None and not self._kind_cooled_down(db, 'overdue_followup'):
                try:
                    for fu in self.briefing.followups(scope):
                        due = fu.get('due')
                        if due is None:
                            continue
                        if due <= now + 3600:
                            overdue = due <= now
                            source_key = f"followup:{fu['id']}:{int(due)}"
                            ok = self._upsert_nudge(
                                db,
                                goal_id=None,
                                source_key=source_key,
                                kind='overdue_followup',
                                title=f"{'Overdue' if overdue else 'Due soon'}: {fu['title'][:120]}",
                                summary='Tap Handle with FRIDAY to work through this, or Snooze to push it back.',
                                rationale='Saved follow-up reached its due window.',
                                proposed_action={
                                    'type': 'chat_turn',
                                    'label': 'Handle with FRIDAY',
                                    'prompt': f"Help me handle this follow-up now: {fu['title']}",
                                    'followup_id': fu['id'],
                                },
                                priority='high' if overdue else 'normal',
                                now=now,
                            )
                            if ok:
                                created += 1
                except Exception:
                    pass

            # 2. Upcoming calendar event prep
            if sig['calendar'] and upcoming_events and not self._kind_cooled_down(db, 'upcoming_event'):
                for ev in upcoming_events[:5]:
                    ev_id = str(ev.get('id') or '')[:128]
                    ev_title = str(ev.get('title') or ev.get('summary') or '').strip()[:140]
                    if not ev_title:
                        continue
                    start_obj = ev.get('start') if isinstance(ev.get('start'), dict) else {}
                    start_str = str(start_obj.get('dateTime') or start_obj.get('date') or '')
                    loc = str(ev.get('location') or '').strip()[:120]
                    source_key = f"cal:{ev_id or ev_title}:{start_str}"
                    loc_note = f" · {loc}" if loc else ''
                    ok = self._upsert_nudge(
                        db,
                        goal_id=None,
                        source_key=source_key,
                        kind='upcoming_event',
                        title=f"Coming up: {ev_title}",
                        summary=f"Starts soon ({start_str}){loc_note}. Want a quick prep brief?",
                        rationale=f"Calendar event starts within {sig['calendar_lead_minutes']} minutes.",
                        proposed_action={
                            'type': 'chat_turn',
                            'label': 'Prep with FRIDAY',
                            'prompt': f"Help me prepare for my upcoming event \"{ev_title}\"{loc_note}.",
                        },
                        priority='high',
                        now=now,
                    )
                    if ok:
                        created += 1

            # 3. Standing goals & live web/price watchers
            for g in due_goals:
                interval = max(15, int(g['cadence_minutes'])) * 60
                if not force and (now - float(g['last_checked'])) < interval:
                    continue
                if self._kind_cooled_down(db, 'goal_check') and not force:
                    continue

                if g['id'] in web_results:
                    fp, web_summary, top_url = web_results[g['id']]
                    changed = (fp != g['last_signal'])
                    db.execute('UPDATE goals SET last_checked=?, last_signal=?, updated=? WHERE id=?', (now, fp, now, g['id']))
                    if not changed and not force:
                        continue
                    source_key = f"watch:{g['id']}:{fp}"
                    ok = self._upsert_nudge(
                        db,
                        goal_id=g['id'],
                        source_key=source_key,
                        kind='goal_check',
                        title=f"Update on: {g['title']}",
                        summary=web_summary,
                        rationale=f"Web watcher detected new results for \"{g['check_query']}\".",
                        proposed_action={
                            'type': 'chat_turn',
                            'label': 'Review update',
                            'prompt': f"Review the latest update for my goal \"{g['title']}\" (query: {g['check_query']}). Top result: {web_summary} ({top_url}). Summarize what changed and suggest next steps.",
                            'goal_id': g['id'],
                            'url': top_url,
                        },
                        priority='normal',
                        now=now,
                    )
                    if ok:
                        created += 1
                    continue

                bucket = int(now // interval)
                source_key = f"goal:{g['id']}:{bucket}"
                query_hint = f" ({g['check_query']})" if g['check_query'] else ''
                action_prompt = (
                    f"Check on my goal \"{g['title']}\"{query_hint}. "
                    f"{g['description']} Summarize what's new and propose next steps."
                ).strip()
                ok = self._upsert_nudge(
                    db,
                    goal_id=g['id'],
                    source_key=source_key,
                    kind='goal_check',
                    title=f"Goal check-in: {g['title']}",
                    summary=g['description'] or f"Ready to run a read-only check{query_hint}.",
                    rationale=f"Standing {g['kind']} goal is due for its {g['cadence_minutes']}m check.",
                    proposed_action={
                        'type': 'chat_turn',
                        'label': 'Run check' if g['autonomy'] != 'notify_only' else 'Open in chat',
                        'prompt': action_prompt,
                        'goal_id': g['id'],
                    },
                    priority='normal',
                    now=now,
                )
                db.execute('UPDATE goals SET last_checked=?, updated=? WHERE id=?', (now, now, g['id']))
                if ok:
                    created += 1

            # 4. Opt-in email triage
            if sig['email'] and unread_mail and not self._kind_cooled_down(db, 'email_triage'):
                for aid, msg in unread_mail[:5]:
                    mid = str(msg.get('id') or '')[:128]
                    subj = str(msg.get('subject') or '(No subject)').strip()[:140]
                    sender = str(msg.get('from') or 'Unknown sender').strip()[:100]
                    preview = str(msg.get('preview') or '').strip()[:200]
                    source_key = f"mail:{aid}:{mid}"
                    ok = self._upsert_nudge(
                        db,
                        goal_id=None,
                        source_key=source_key,
                        kind='email_triage',
                        title=f"Unread email: {subj}",
                        summary=f"From {sender}" + (f" — {preview}" if preview else ''),
                        rationale='Opt-in unread email watcher found a new message.',
                        proposed_action={
                            'type': 'chat_turn',
                            'label': 'Triage in chat',
                            'prompt': f"Help me review and draft a reply to the email \"{subj}\" from {sender} (account {aid}, message {mid}).",
                        },
                        priority='normal',
                        now=now,
                    )
                    if ok:
                        created += 1

            # 5. Stalled / awaiting approval agent tasks
            if sig['tasks'] and self.approvals is not None and not self._kind_cooled_down(db, 'stalled_task'):
                try:
                    tasks = self.approvals.list(limit=30)
                    for task in tasks:
                        status = task.get('status')
                        if status in ('proposed', 'awaiting_setup', 'interrupted'):
                            tid = task.get('id', '')
                            prompt = (task.get('proposal') or {}).get('prompt', 'Background task')
                            source_key = f"task:{tid}:{status}"
                            ok = self._upsert_nudge(
                                db,
                                goal_id=None,
                                source_key=source_key,
                                kind='stalled_task',
                                title=f"Task waiting: {prompt[:100]}",
                                summary=f"Status is {status.replace('_', ' ')} and needs your review.",
                                rationale='Background agent task cannot continue without your input.',
                                proposed_action={
                                    'type': 'open_activity',
                                    'label': 'Review task',
                                    'task_id': tid,
                                },
                                priority='high',
                                now=now,
                            )
                            if ok:
                                created += 1
                except Exception:
                    pass

        listing = self.list_nudges()
        return {**listing, 'quiet': silent, 'notify': not silent, 'created': created}

    def approve_nudge(self, nudge_id: str) -> dict[str, Any]:
        now = self.now()
        with self.db() as db:
            row = db.execute("SELECT * FROM nudges WHERE id=? AND status IN ('pending','snoozed')", (nudge_id,)).fetchone()
            if not row:
                raise ValueError('Nudge is no longer pending')
            db.execute("UPDATE nudges SET status='approved', updated=? WHERE id=?", (now, nudge_id))
            self._record_feedback(db, row['kind'], 'approved', now)
            updated = db.execute('SELECT * FROM nudges WHERE id=?', (nudge_id,)).fetchone()
        return {'approved': True, 'nudge': self._format_nudge(updated)}

    def snooze_nudge(self, nudge_id: str, hours: int = 2) -> dict[str, Any]:
        now = self.now()
        until = now + max(1, min(72, hours)) * 3600
        with self.db() as db:
            row = db.execute("SELECT * FROM nudges WHERE id=? AND status IN ('pending','snoozed')", (nudge_id,)).fetchone()
            if not row:
                raise ValueError('Nudge is no longer pending')
            db.execute("UPDATE nudges SET status='snoozed', snooze_until=?, updated=? WHERE id=?", (until, now, nudge_id))
            self._record_feedback(db, row['kind'], 'snoozed', now)
        return {'snoozed': True, 'snooze_until': until}

    def dismiss_nudge(self, nudge_id: str) -> dict[str, Any]:
        now = self.now()
        with self.db() as db:
            row = db.execute("SELECT * FROM nudges WHERE id=? AND status IN ('pending','snoozed')", (nudge_id,)).fetchone()
            if not row:
                raise ValueError('Nudge is no longer pending')
            db.execute("UPDATE nudges SET status='dismissed', updated=? WHERE id=?", (now, nudge_id))
            self._record_feedback(db, row['kind'], 'dismissed', now)
        return {'dismissed': True}


def routes(router, engine: ProactiveEngine):
    def checked(fn, *args):
        try:
            return fn(*args)
        except (ValueError, KeyError, TypeError) as err:
            raise HTTPException(409, str(err)) from None

    @router.get('/proactive/signals')
    async def get_signals():
        return engine.signals()

    @router.put('/proactive/signals')
    async def put_signals(body: SignalConfig):
        return checked(engine.set_signals, body)

    @router.get('/proactive/goals')
    async def list_goals(scope: str = ''):
        return {'items': engine.list_goals(scope[:100])}

    @router.post('/proactive/goals')
    async def create_goal(body: GoalCreate):
        return checked(engine.create_goal, body)

    @router.patch('/proactive/goals/{goal_id}')
    async def update_goal(goal_id: str, body: GoalUpdate):
        return checked(engine.update_goal, goal_id, body)

    @router.delete('/proactive/goals/{goal_id}')
    async def delete_goal(goal_id: str):
        return checked(engine.delete_goal, goal_id)

    @router.get('/proactive/nudges')
    async def list_nudges(include_snoozed: bool = False):
        return engine.list_nudges(include_snoozed=include_snoozed)

    @router.post('/proactive/evaluate')
    async def evaluate(body: EvaluateRequest):
        return await engine.evaluate(scope=body.scope, force=body.force)

    @router.post('/proactive/nudges/{nudge_id}/approve')
    async def approve_nudge(nudge_id: str):
        return checked(engine.approve_nudge, nudge_id)

    @router.post('/proactive/nudges/{nudge_id}/snooze')
    async def snooze_nudge(nudge_id: str, body: SnoozeRequest):
        return checked(engine.snooze_nudge, nudge_id, body.hours)

    @router.post('/proactive/nudges/{nudge_id}/dismiss')
    async def dismiss_nudge(nudge_id: str):
        return checked(engine.dismiss_nudge, nudge_id)
