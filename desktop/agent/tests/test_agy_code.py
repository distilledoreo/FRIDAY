import asyncio
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from desktop.agent.agy_code import AgyCodeRunner, parse_agy_models
from desktop.agent.code import CodeProjects, StartTask
from desktop.agent.tests import test_code as fixtures
from desktop.agent.tests.test_code import IDENTITY, FAKE_GH, git
from desktop.agent.tests.test_pc import FakePc


FAKE_AGY = '''#!/usr/bin/env python3
import json, os, sys, time

if len(sys.argv) > 1 and sys.argv[1] == 'models':
    print('\\r⠋ Fetching available models...\\rgemini-4-neon-high             Gemini 4 Neon (High)')
    print('gemini-4-neon-xhigh            Gemini 4 Neon (XHigh)')
    print('gemini-4-neon-low              Gemini 4 Neon (Low)')
    print('claude-opus-5-5-medium         Claude Opus 5.5 (Medium)')
    print('claude-opus-5-5-high           Claude Opus 5.5 (High)')
    sys.exit(0)

log_path = os.environ.get('FAKE_AGY_LOG')
if log_path:
    with open(log_path, 'a', encoding='utf-8') as f:
        f.write(json.dumps(sys.argv[1:]) + '\\n')

model = 'gemini-4-neon-high'
conv = 'conv-1234'
prompt = ''
for i, arg in enumerate(sys.argv[1:]):
    if arg == '--model' and i + 2 < len(sys.argv):
        model = sys.argv[i + 2]
    elif arg == '--conversation' and i + 2 < len(sys.argv):
        conv = sys.argv[i + 2]
    elif arg.startswith('--print='):
        prompt = arg.split('=', 1)[1]

print(json.dumps({'event': 'init', 'conversation_id': conv, 'init': {'model': model, 'cwd': os.getcwd()}}), flush=True)
if 'SLEEP_FOREVER' in prompt:
    print(json.dumps({'event': 'step_update', 'step_update': {'conversation_id': conv, 'step_index': 1, 'state': 'ACTIVE', 'step_type': 'tool', 'tool_name': 'run_command', 'tool_info': {'name': 'run_command', 'parameters': {'CommandLine': 'sleep 30'}}}}), flush=True)
    time.sleep(30)
    sys.exit(0)

print(json.dumps({'event': 'step_update', 'step_update': {'conversation_id': conv, 'step_index': 1, 'state': 'ACTIVE', 'step_type': 'tool', 'tool_name': 'run_command', 'tool_info': {'name': 'run_command', 'parameters': {'CommandLine': 'echo hi'}}}}), flush=True)
print(json.dumps({'event': 'step_update', 'step_update': {'conversation_id': conv, 'step_index': 1, 'state': 'DONE', 'step_type': 'tool', 'tool_name': 'run_command', 'tool_info': {'name': 'run_command', 'parameters': {'CommandLine': 'echo hi'}, 'output': 'hi\\n'}}}), flush=True)
print(json.dumps({'event': 'step_update', 'step_update': {'conversation_id': conv, 'step_index': 2, 'state': 'ACTIVE', 'step_type': 'agent_response', 'text_delta': 'Done with '}}), flush=True)
print(json.dumps({'event': 'step_update', 'step_update': {'conversation_id': conv, 'step_index': 2, 'state': 'DONE', 'step_type': 'agent_response', 'text_delta': model}}), flush=True)
print(json.dumps({'event': 'result', 'result': {'conversation_id': conv, 'status': 'SUCCESS', 'response': 'Done with ' + model}}), flush=True)
'''


class FakeSwitcher:
    def __init__(self):
        self.models = [
            {'id': 'qwen3.8-flash-next-swift-iq3_s', 'label': 'Qwen3.8 Flash Next', 'short_label': 'Qwen3.8 Flash'},
            {'id': 'inkling-2-mini-sq-15', 'label': 'Inkling 2 Mini (SQ-15)', 'short_label': 'Inkling 2 Mini'},
        ]
        self.active_id = 'qwen3.8-flash-next-swift-iq3_s'
        self.switching_to = None
        self.ensure_calls = []

    def resolve(self, name):
        if not name:
            return None
        for m in self.models:
            if m['id'].lower() == name.strip().lower():
                return m
        return None

    def status(self):
        return {
            'active': self.active_id,
            'switching_to': self.switching_to,
            'models': [
                {**m, 'active': m['id'] == self.active_id, 'switching': False}
                for m in self.models
            ],
        }

    async def ensure_active(self, model_id):
        self.ensure_calls.append(model_id)
        found = self.resolve(model_id)
        if found:
            self.active_id = found['id']


class AgyModelsParseTest(unittest.TestCase):
    def test_parses_families_and_orders_thinking_levels(self):
        sample = (
            '\r⠋ Fetching available models...\r'
            'gemini-4-neon-high             Gemini 4 Neon (High)\n'
            'gemini-4-neon-xhigh            Gemini 4 Neon (XHigh)\n'
            'gemini-4-neon-low              Gemini 4 Neon (Low)\n'
            'gemini-4-neon-medium           Gemini 4 Neon (Medium)\n'
            'gemini-pro-orchestrator-neon   Orchestrator (Neon)\n'
            'gemini-pro-orchestrator        Orchestrator (Carbon)\n'
            'claude-opus-5-5-high           Claude Opus 5.5 (High)\n'
            'claude-opus-5-5-low            Claude Opus 5.5 (Low)\n'
        )
        families = parse_agy_models(sample)
        self.assertEqual([f['name'] for f in families], ['Gemini 4 Neon', 'Orchestrator', 'Claude Opus 5.5'])
        self.assertEqual([l['level'] for l in families[0]['levels']], ['Low', 'Medium', 'High', 'XHigh'])
        self.assertEqual([l['id'] for l in families[2]['levels']], ['claude-opus-5-5-low', 'claude-opus-5-5-high'])


class AgyAndLocalCodingIntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        root = Path(self.temp.name)
        patcher = patch.dict(os.environ, {**IDENTITY, 'GIT_CONFIG_NOSYSTEM': '1', 'GIT_CONFIG_GLOBAL': os.devnull})
        patcher.start()
        self.addCleanup(patcher.stop)

        seed = root / 'seed'
        seed.mkdir()
        git('init', '--quiet', '-b', 'main', cwd=seed)
        (seed / 'app.py').write_text('print("hello")\n')
        git('add', '-A', cwd=seed)
        git('commit', '--quiet', '-m', 'Initial', cwd=seed)
        self.origin = root / 'origin.git'
        git('clone', '--quiet', '--bare', str(seed), str(self.origin), cwd=root)

        gh = root / 'gh'
        gh.write_text(FAKE_GH)
        gh.chmod(0o755)
        self.agy_bin = root / 'fake-agy'
        self.agy_bin.write_text(FAKE_AGY)
        self.agy_bin.chmod(0o755)
        self.agy_log = root / 'agy.log'

        env = patch.dict(os.environ, {
            'FAKE_ORIGIN': str(self.origin),
            'GH_LOG': str(root / 'gh.log'),
            'FAKE_AGY_LOG': str(self.agy_log),
        })
        env.start()
        self.addCleanup(env.stop)

        self.pc = FakePc(root / 'state')
        self.switcher = FakeSwitcher()
        self.agy = AgyCodeRunner(root / 'state' / 'code', binary=str(self.agy_bin))
        self.code = CodeProjects(root / 'state', self.pc, workspace=root / 'repos', gh=str(gh),
                                 switcher=self.switcher, agy=self.agy)

    async def asyncTearDown(self):
        await self.agy.stop()

    async def _wait_idle(self, task_id: str):
        for _ in range(50):
            view = await self.code.view(task_id)
            if not view['session']['busy']:
                return view
            await asyncio.sleep(0.05)
        self.fail('Agy task did not become idle')

    async def test_options_expose_local_models_and_agy_families(self):
        opts = await self.code.options()
        self.assertEqual([m['id'] for m in opts['local']['models']], ['qwen3.8-flash-next-swift-iq3_s', 'inkling-2-mini-sq-15'])
        self.assertTrue(opts['agy']['available'])
        self.assertEqual(opts['agy']['default_model'], 'gemini-4-neon-high')
        self.assertEqual([f['name'] for f in opts['agy']['families']], ['Gemini 4 Neon', 'Claude Opus 5.5'])

    async def test_local_model_selection_switches_active_local_model(self):
        project = await self.code.add('octo/demo')
        task = await self.code.start(StartTask(
            project=project['id'],
            prompt='Use inkling locally',
            model_choice='local',
            model_id='inkling-2-mini-sq-15',
        ))
        self.assertEqual(task['model_choice'], 'local')
        self.assertEqual(task['model_id'], 'inkling-2-mini-sq-15')
        self.assertEqual(self.switcher.ensure_calls, ['inkling-2-mini-sq-15'])
        self.assertEqual(self.switcher.active_id, 'inkling-2-mini-sq-15')
        view = await self.code.view(task['id'])
        self.assertEqual(view['session']['model'], 'Inkling 2 Mini')

    async def test_agy_plan_implement_followup_steer_and_queue_resume(self):
        project = await self.code.add('octo/demo')
        task = await self.code.start(StartTask(
            project=project['id'],
            prompt='Plan this refactor',
            model_choice='agy',
            model_id='gemini-4-neon-xhigh',
            mode='plan',
        ))
        self.assertEqual(task['model_choice'], 'agy')
        self.assertEqual(task['model_id'], 'gemini-4-neon-xhigh')
        self.assertEqual(task['mode'], 'plan')

        view = await self._wait_idle(task['id'])
        self.assertEqual(view['session']['model'], 'Gemini 4 Neon (XHigh)')
        self.assertTrue(any(i['kind'] == 'tool' and i['output'] == 'hi\n' for i in view['session']['items']))
        self.assertTrue(any(i['kind'] == 'text' and i['role'] == 'assistant' and 'Done with gemini-4-neon-xhigh' in i['text'] for i in view['session']['items']))

        # Approve plan -> transitions to code mode with --dangerously-skip-permissions and resumes conversation.
        await self.code.implement_plan(task['id'])
        view = await self._wait_idle(task['id'])
        self.assertEqual(view['mode'], 'code')
        logged = [json.loads(line) for line in self.agy_log.read_text().splitlines()]
        self.assertIn('--mode', logged[0])
        self.assertIn('plan', logged[0])
        self.assertIn('--conversation', logged[1])
        self.assertIn('conv-1234', logged[1])
        self.assertIn('--dangerously-skip-permissions', logged[1])

        # Start a slow turn, steer it cleanly, verify cancellation + new turn.
        await self.code.follow_up(task['id'], 'SLEEP_FOREVER')
        await asyncio.sleep(0.15)
        await self.code.control.steer(task['id'], 'Pivot to docs')
        view = await self._wait_idle(task['id'])
        self.assertEqual(view['state'], 'idle')

        # Cancel pauses queue; explicitly enqueueing resumes queue when no uncertain items exist.
        await self.code.cancel(task['id'])
        self.assertTrue(self.code.control.view(task['id'])['paused'])
        qstate = self.code.control.enqueue(task['id'], 'Follow up via queue')
        self.assertFalse(qstate['paused'])
        await self.code.control.pump_once()
        self.assertEqual(self.code.control.view(task['id'])['messages'][-1]['state'], 'sent')
        await self._wait_idle(task['id'])
