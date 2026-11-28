import unittest
from pathlib import Path
import tempfile

from desktop.agent.briefing import Briefing, Followup
from desktop.agent.proactive import GoalCreate, GoalUpdate, ProactiveEngine, SignalConfig


class FakeVault:
    def list(self):
        return [{'id': 'acc1', 'provider': 'google', 'label': 'Work'}]


class FakeAccounts:
    def __init__(self):
        self.vault = FakeVault()

    async def read_calendar(self, identifier, start, end, limit=30):
        return {'events': [{'id': 'ev1', 'title': 'Design Review', 'location': 'Room 4B', 'start': {'dateTime': start}}]}

    async def read_messages(self, identifier, query='', limit=10):
        return {'messages': [{'id': 'm1', 'subject': 'Contract ready', 'from': 'alice@example.com', 'preview': 'Please review by 5pm'}]}


class ProactiveEngineTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.clock = 1_760_000_000.0  # midday UTC (outside default 21:00-08:00 quiet hours)
        self.briefing = Briefing(Path(self.tmp.name) / 'agent', accounts=None, now=lambda: self.clock)
        self.web_payload = {'results': [{'title': 'SFO-NRT $850 sale', 'content': 'Nonstop deal', 'url': 'https://example.com/flight'}]}

        async def fake_search(q, n=5):
            return self.web_payload

        self.engine = ProactiveEngine(
            Path(self.tmp.name) / 'agent',
            briefing=self.briefing,
            accounts=FakeAccounts(),
            search=fake_search,
            now=lambda: self.clock,
        )

    def tearDown(self):
        self.tmp.cleanup()

    async def test_goal_lifecycle_and_web_watch_change_detection(self):
        goal = self.engine.create_goal(GoalCreate(
            title='Track flight prices to Tokyo',
            description='Alert me if round-trip drops below $900',
            kind='watch',
            check_query='SFO to NRT flights',
            cadence_minutes=60,
        ))
        self.assertEqual(goal['status'], 'active')

        # First check creates a baseline nudge with the actual search result
        res = await self.engine.evaluate(force=True)
        self.assertEqual(res['created'], 1)
        nudge = res['items'][0]
        self.assertEqual(nudge['kind'], 'goal_check')
        self.assertIn('SFO-NRT $850 sale', nudge['summary'])

        # Same search results after cadence elapses -> stays quiet (no duplicate nudge)
        self.clock += 3601
        res2 = await self.engine.evaluate()
        self.assertEqual(res2['created'], 0)

        # Search results change -> creates a fresh update nudge!
        self.web_payload = {'results': [{'title': 'SFO-NRT $780 flash drop', 'content': 'New low', 'url': 'https://example.com/deal2'}]}
        self.clock += 3601
        res3 = await self.engine.evaluate()
        self.assertEqual(res3['created'], 1)
        self.assertTrue(any('$780' in item['summary'] for item in res3['items']))

        # Approve records positive feedback
        approved = self.engine.approve_nudge(nudge['id'])
        self.assertTrue(approved['approved'])
        self.assertEqual(self.engine.preferences_summary()['goal_check']['approved'], 1)

        # Pause & delete
        paused = self.engine.update_goal(goal['id'], GoalUpdate(status='paused'))
        self.assertEqual(paused['status'], 'paused')
        self.assertTrue(self.engine.delete_goal(goal['id'])['deleted'])
        self.assertEqual(len(self.engine.list_goals()), 0)

    async def test_overdue_followup_and_opt_in_email_triage(self):
        self.briefing.add_followup(Followup(title='Send tax receipt', due='2025-10-09T00:00:00+00:00'))
        # Email is off by default -> only follow-up nudge is created
        res = await self.engine.evaluate(force=True)
        self.assertEqual(res['created'], 1)
        self.assertEqual(res['items'][0]['kind'], 'overdue_followup')

        # Enable opt-in email signal -> unread email nudge is created
        self.engine.set_signals(SignalConfig(email=True))
        res_mail = await self.engine.evaluate(force=True)
        self.assertEqual(res_mail['created'], 1)
        mail_nudge = next(i for i in res_mail['items'] if i['kind'] == 'email_triage')
        self.assertIn('Contract ready', mail_nudge['title'])

        # Snooze & wake
        self.engine.snooze_nudge(mail_nudge['id'], hours=2)
        self.assertFalse(any(i['id'] == mail_nudge['id'] for i in self.engine.list_nudges()['items']))
        self.clock += 2 * 3600 + 10
        self.assertTrue(any(i['id'] == mail_nudge['id'] for i in self.engine.list_nudges()['items']))

        # Dismiss records feedback
        self.engine.dismiss_nudge(mail_nudge['id'])
        self.assertEqual(self.engine.preferences_summary()['email_triage']['dismissed'], 1)


if __name__ == '__main__':
    unittest.main()
