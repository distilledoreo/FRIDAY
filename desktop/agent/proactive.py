"""Proactive agent core: standing goals, read-only signal checks, and propose-first nudges.

By default, FRIDAY runs only low-risk read-only checks and drafts proposed actions
for one-tap user approval. Every approval, snooze, or dismissal updates preference
weights so FRIDAY adapts to what the user actually wants to hear about.
"""
from __future__ import annotations

import json
import sqlite3
import time
import uuid
from pathlib import Path
from typing import Any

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


class SnoozeRequest(Strict):
    hours: int = Field(default=2, ge=1, le=72)


class EvaluateRequest(Strict):
    scope: str = Field(default='', max_length=100)
    force: bool = False


class ProactiveEngine:
    """Tracks standing goals, evaluates read-only signals, and manages propose-first nudges."""

    def __init__(self, root: Path | str, briefing=None, approvals=None, now=time.time):
        self.root = Path(root)
        self.path = self.root / 'proactive.sqlite'
        self.briefing = briefing
        self.approvals = approvals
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
            ''')
        self.path.chmod(0o600)

    def db(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.path, timeout=3)
        conn.row_factory = sqlite3.Row
        return conn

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

    # ---- Nudges & Evaluation -------------------------------------------------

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
            # Wake up snoozed nudges whose timer has elapsed.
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

    def evaluate(self, scope: str = '', force: bool = False) -> dict[str, Any]:
        """Run low-risk read-only signal checks and draft propose-first nudges."""
        now = self.now()
        silent = False
        if self.briefing is not None:
            try:
                settings = self.briefing.settings()
                silent = quiet(settings, now)
                if silent and not force:
                    return {**self.list_nudges(), 'quiet': True, 'notify': False, 'created': 0}
            except Exception:
                pass

        created = 0
        with self.db() as db:
            # 1. Overdue & due-soon follow-ups from briefing store
            if self.briefing is not None and not self._kind_cooled_down(db, 'overdue_followup'):
                try:
                    for fu in self.briefing.followups(scope):
                        due = fu.get('due')
                        if due is None:
                            continue
                        if due <= now + 3600:  # due within the next hour or overdue
                            overdue = due <= now
                            source_key = f"followup:{fu['id']}:{int(due)}"
                            ok = self._upsert_nudge(
                                db,
                                goal_id=None,
                                source_key=source_key,
                                kind='overdue_followup',
                                title=f"{'Overdue' if overdue else 'Due soon'}: {fu['title'][:120]}",
                                summary='Tap Approve to work through this with FRIDAY, or Snooze to push it back.',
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

            # 2. Standing goals whose check cadence has elapsed
            goals = db.execute(
                "SELECT * FROM goals WHERE status='active' AND (scope='' OR scope=?)",
                (scope,),
            ).fetchall()
            for g in goals:
                interval = max(15, int(g['cadence_minutes'])) * 60
                if not force and (now - float(g['last_checked'])) < interval:
                    continue
                if self._kind_cooled_down(db, 'goal_check') and not force:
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

            # 3. Stalled / awaiting approval agent tasks
            if self.approvals is not None and not self._kind_cooled_down(db, 'stalled_task'):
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
        return engine.evaluate(scope=body.scope, force=body.force)

    @router.post('/proactive/nudges/{nudge_id}/approve')
    async def approve_nudge(nudge_id: str):
        return checked(engine.approve_nudge, nudge_id)

    @router.post('/proactive/nudges/{nudge_id}/snooze')
    async def snooze_nudge(nudge_id: str, body: SnoozeRequest):
        return checked(engine.snooze_nudge, nudge_id, body.hours)

    @router.post('/proactive/nudges/{nudge_id}/dismiss')
    async def dismiss_nudge(nudge_id: str):
        return checked(engine.dismiss_nudge, nudge_id)
