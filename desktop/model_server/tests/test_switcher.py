import asyncio
import json
from pathlib import Path
import tempfile
import unittest

import httpx
from fastapi import HTTPException

from desktop.imagegen.manager import GpuGate
from desktop.model_server.strata import StrataClient
from desktop.model_server.switcher import ModelSwitcher


class SwitcherTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.qwen_env = root / 'qwen.env'
        self.inkling_env = root / 'inkling.env'
        self.active_env = root / 'active.env'
        self.qwen_env.write_text('ORCHID_SPECPREFILL_MODEL=qwen3.8-flash-next-swift-iq3_s\n')
        self.inkling_env.write_text('ORCHID_SPECPREFILL_MODEL=inkling-2-mini-gsq-rco-iq3_s\n')
        self.active_env.write_text(self.qwen_env.read_text())

        self.live_model = 'qwen3.8-flash-next-swift-iq3_s'
        self.commands = []
        self.reloaded = 0

        async def transport(req):
            if req.url.path in ('/health', '/v1/status'):
                return httpx.Response(200, json={'loaded': True, 'model': self.live_model})
            return httpx.Response(200, json={'ok': True})

        async def runner(*args, timeout=120):
            self.commands.append(args)
            if 'ORCHID_SPECPREFILL_MODEL=inkling-2-mini' in self.active_env.read_text():
                self.live_model = 'inkling-2-mini-gsq-rco-iq3_s'
            else:
                self.live_model = 'qwen3.8-flash-next-swift-iq3_s'
            return ''

        self.raw_http = httpx.AsyncClient(base_url='http://fixture', transport=httpx.MockTransport(transport))
        self.client = StrataClient(self.raw_http)
        async def hook():
            self.reloaded += 1
        self.client.reload_hook = hook
        self.gate = GpuGate()
        self.cfg = {
            'default': 'qwen3.8-flash-next-swift-iq3_s',
            'active_env': str(self.active_env),
            'unit': 'assistant-strata.service',
            'models': [
                {
                    'id': 'qwen3.8-flash-next-swift-iq3_s',
                    'label': 'Qwen3.8 Flash Next',
                    'short_label': 'Qwen3.8',
                    'aliases': ['qwen3.8-flash-next'],
                    'env_file': str(self.qwen_env),
                    'context_window': 262144,
                    'context_managed': True,
                    'vision': True,
                },
                {
                    'id': 'inkling-2-mini-gsq-rco-iq3_s',
                    'label': 'Inkling 2 Mini',
                    'short_label': 'Inkling 2',
                    'aliases': ['inkling-2-mini'],
                    'env_file': str(self.inkling_env),
                    'context_window': 131072,
                    'context_managed': True,
                    'vision': True,
                },
            ],
        }
        self.switcher = ModelSwitcher(self.cfg, self.client, self.gate, command_runner=runner)

    async def asyncTearDown(self):
        await self.client.aclose()
        self.tmp.cleanup()

    async def test_lists_both_models_with_active_first(self):
        data = self.switcher.openai_models()['data']
        self.assertEqual([m['id'] for m in data], ['qwen3.8-flash-next-swift-iq3_s', 'inkling-2-mini-gsq-rco-iq3_s'])
        self.assertTrue(data[0]['active'])
        self.assertFalse(data[1]['active'])

    async def test_switches_model_updates_env_and_metadata(self):
        status = await self.switcher.select('inkling-2-mini', wait=True)
        self.assertEqual(status['active'], 'inkling-2-mini-gsq-rco-iq3_s')
        self.assertIsNone(status['switching_to'])
        self.assertEqual(self.client.active_model, 'inkling-2-mini-gsq-rco-iq3_s')
        self.assertIn('inkling-2-mini-gsq-rco-iq3_s', self.active_env.read_text())
        self.assertEqual(self.reloaded, 1)
        self.assertEqual(self.gate.phase, 'chat_ready')
        self.assertFalse(self.gate.exclusive)
        data = self.switcher.openai_models()['data']
        self.assertEqual(data[0]['id'], 'inkling-2-mini-gsq-rco-iq3_s')

    async def test_unknown_model_raises_404(self):
        with self.assertRaises(HTTPException) as ctx:
            await self.switcher.select('nonexistent')
        self.assertEqual(ctx.exception.status_code, 404)


if __name__ == '__main__':
    unittest.main()
