import unittest
from pathlib import Path
import tempfile

from desktop.agent.briefing import Briefing, Followup
from desktop.agent.proactive import GoalCreate, GoalUpdate, ProactiveEngine


class ProactiveEngineTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.clock = 1_760_000_000.0  # midday UTC (outside default 21:00-08:00 quiet hours)
        self.briefing = Briefing(Path(self.tmp.name) / 'agent', accounts=None, now=lambda: self.clock)
        self.engine = ProactiveEngine(Path(self.tmp.name) / 'agent', briefing=self.briefing, now=lambda: self.clock)

    def tearDown(self):
        self.tmp.cleanup()

    def test_goal_lifecycle_and_evaluation(self):
        goal = self.engine.create_goal(GoalCreate(
            title='Track flight prices to Tokyo',
            description='Alert me if round-trip drops below $900',
            kind='watch',
            check_query='SFO to NRT flights',
            cadence_minutes=60,
        ))
        self.assertEqual(goal['status'], 'active')
        self.assertEqual(len(self.engine.list_goals()), 1)

        res = self.engine.evaluate(force=True)
        self.assertEqual(res['created'], 1)
        self.assertEqual(len(res['items']), 1)
        nudge = res['items'][0]
        self.assertEqual(nudge['kind'], 'goal_check')
        self.assertEqual(nudge['proposed_action']['type'], 'chat_turn')

        # Deduplicated within the same cadence bucket
        res2 = self.engine.evaluate()
        self.assertEqual(res2['created'], 0)

        # Approve records positive feedback
        approved = self.engine.approve_nudge(nudge['id'])
        self.assertTrue(approved['approved'])
        self.assertEqual(self.engine.preferences_summary()['goal_check']['approved'], 1)

        # Pause & delete
        paused = self.engine.update_goal(goal['id'], GoalUpdate(status='paused'))
        self.assertEqual(paused['status'], 'paused')
        self.assertTrue(self.engine.delete_goal(goal['id'])['deleted'])
        self.assertEqual(len(self.engine.list_goals()), 0)

    def test_overdue_followup_nudge_and_snooze(self):
        self.briefing.add_followup(Followup(title='Send tax receipt', due='2025-10-09T00:00:00+00:00'))
        res = self.engine.evaluate(force=True)
        self.assertEqual(res['created'], 1)
        nudge = res['items'][0]
        self.assertEqual(nudge['kind'], 'overdue_followup')
        self.assertEqual(nudge['priority'], 'high')

        snoozed = self.engine.snooze_nudge(nudge['id'], hours=2)
        self.assertTrue(snoozed['snoozed'])
        self.assertEqual(len(self.engine.list_nudges()['items']), 0)

        # Advance clock past snooze window -> nudge wakes back up
        self.clock += 2 * 3600 + 10
        woke = self.engine.list_nudges()
        self.assertEqual(len(woke['items']), 1)

        # Dismiss removes it and records feedback
        self.engine.dismiss_nudge(nudge['id'])
        self.assertEqual(len(self.engine.list_nudges()['items']), 0)
        self.assertEqual(self.engine.preferences_summary()['overdue_followup']['dismissed'], 1)


if __name__ == '__main__':
    unittest.main()
