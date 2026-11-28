"""Local model registry and live switcher for single-GPU Strata/ORCHID backends.

Reads an optional JSON registry (FRIDAY_MODELS_CONFIG or ~/.config/friday/models.json).
When absent, the gateway keeps its single-model behavior unchanged.
"""
import asyncio
import json
import logging
import os
from pathlib import Path
import time

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

log = logging.getLogger('uvicorn.error')


def _read_env_model(path: Path) -> str | None:
    try:
        for line in path.read_text(encoding='utf-8').splitlines():
            line = line.strip()
            if not line or line.startswith('#'):
                continue
            key, sep, val = line.partition('=')
            if sep and key.strip() == 'ORCHID_SPECPREFILL_MODEL':
                return val.strip().strip('"').strip("'")
    except OSError:
        return None
    return None


def _atomic_copy(src: Path, dst: Path) -> None:
    data = src.read_bytes()
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_suffix(dst.suffix + '.tmp')
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, 'wb') as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise
    tmp.replace(dst)


class SelectModelRequest(BaseModel):
    model: str = Field(min_length=1, max_length=200)
    wait: bool = False


class ModelSwitcher:
    def __init__(self, config: dict, raw_llm, gate, command_runner=None):
        self.config = config
        self.raw_llm = raw_llm
        self.gate = gate
        self.unit = config.get('unit', 'assistant-strata.service')
        self.active_env = Path(os.path.expanduser(config['active_env']))
        self.reload_timeout = int(config.get('reload_timeout_seconds', 900))
        self.models = [dict(m) for m in config.get('models', []) if m.get('id')]
        if not self.models:
            raise ValueError('Model registry must list at least one model')
        self._by_key: dict[str, dict] = {}
        for m in self.models:
            self._by_key[m['id'].lower()] = m
            for alias in m.get('aliases') or ():
                self._by_key[str(alias).lower()] = m
        self._runner = command_runner or self._run_command
        self.active_id: str = self._detect_initial_active()
        self.switching_to: str | None = None
        self.error: str | None = None
        self._switch_task: asyncio.Task | None = None
        self._apply_active_metadata(self.resolve(self.active_id))

    @classmethod
    def from_path(cls, path, raw_llm, gate, command_runner=None):
        p = Path(os.path.expanduser(str(path)))
        if not p.is_file():
            return None
        return cls(json.loads(p.read_text(encoding='utf-8')), raw_llm, gate, command_runner=command_runner)

    def _detect_initial_active(self) -> str:
        env_model = _read_env_model(self.active_env)
        if env_model:
            found = self.resolve(env_model)
            if found:
                return found['id']
        default_id = self.config.get('default')
        if default_id:
            found = self.resolve(default_id)
            if found:
                return found['id']
        return self.models[0]['id']

    def _apply_active_metadata(self, entry: dict | None) -> None:
        if not entry:
            return
        if hasattr(self.raw_llm, 'active_model'):
            self.raw_llm.active_model = entry['id']
        if entry.get('context_window'):
            os.environ['FRIDAY_LLM_CONTEXT'] = str(int(entry['context_window']))
        if 'context_managed' in entry:
            os.environ['FRIDAY_CONTEXT_MANAGED'] = '1' if entry['context_managed'] else '0'

    def resolve(self, name: str | None) -> dict | None:
        if not name or not isinstance(name, str):
            return None
        return self._by_key.get(name.strip().lower())

    def ordered_models(self) -> list[dict]:
        active = self.resolve(self.active_id)
        rest = [m for m in self.models if not active or m['id'] != active['id']]
        return ([active] if active else []) + rest

    def openai_models(self) -> dict:
        now = int(time.time())
        return {
            'object': 'list',
            'data': [
                {
                    'id': m['id'],
                    'object': 'model',
                    'created': now,
                    'owned_by': 'local',
                    'label': m.get('label') or m['id'],
                    'short_label': m.get('short_label') or m.get('label') or m['id'],
                    'active': m['id'] == self.active_id and self.switching_to is None,
                    'switching': m['id'] == self.switching_to,
                    'context_window': m.get('context_window'),
                    'vision': bool(m.get('vision', False)),
                }
                for m in self.ordered_models()
            ],
        }

    def status(self) -> dict:
        return {
            'models': [
                {
                    'id': m['id'],
                    'label': m.get('label') or m['id'],
                    'short_label': m.get('short_label') or m.get('label') or m['id'],
                    'active': m['id'] == self.active_id and self.switching_to is None,
                    'switching': m['id'] == self.switching_to,
                    'context_window': m.get('context_window'),
                    'vision': bool(m.get('vision', False)),
                }
                for m in self.models
            ],
            'active': self.active_id,
            'switching_to': self.switching_to,
            'phase': self.gate.phase,
            'error': self.error,
        }

    async def sync_from_live(self) -> None:
        """Probe the running backend once to align active_id if the unit was switched externally."""
        try:
            r = await self.raw_llm.get('/v1/status', timeout=3)
            if r.status_code == 200:
                model = r.json().get('model')
                found = self.resolve(model)
                if found:
                    self.active_id = found['id']
                    self._apply_active_metadata(found)
        except Exception:
            pass

    async def select(self, model_id: str, *, wait: bool = False) -> dict:
        target = self.resolve(model_id)
        if not target:
            raise HTTPException(404, f'Unknown local model: {model_id}')
        env_path = Path(os.path.expanduser(target['env_file']))
        if not env_path.is_file():
            raise HTTPException(400, f'Model configuration file is missing: {env_path.name}')
        if self._switch_task is not None and not self._switch_task.done():
            if self.switching_to == target['id']:
                if wait:
                    await asyncio.shield(self._switch_task)
                return self.status()
            raise HTTPException(409, f'Already switching to {self.switching_to}; wait for it to finish.')
        if target['id'] == self.active_id and self.error is None:
            self._apply_active_metadata(target)
            return self.status()
        self.error = None
        self.switching_to = target['id']
        self._switch_task = asyncio.create_task(self._perform_switch(target, env_path))
        if wait:
            await asyncio.shield(self._switch_task)
            if self.error:
                raise HTTPException(503, f'Could not switch to {target["id"]}: {self.error}')
        return self.status()

    async def ensure_active(self, model_id: str | None) -> None:
        if not model_id:
            return
        target = self.resolve(model_id)
        if not target:
            return
        if target['id'] == self.active_id and (self._switch_task is None or self._switch_task.done()) and self.error is None:
            return
        await self.select(target['id'], wait=True)

    async def _perform_switch(self, target: dict, env_path: Path) -> None:
        previous_env = self.active_env.read_bytes() if self.active_env.is_file() else None
        try:
            async with self.gate.shared_image_lease():
                self.gate.phase = 'switching_model'
                self.gate.error = None
                log.info('Model switcher: switching from %s to %s', self.active_id, target['id'])
                await asyncio.to_thread(_atomic_copy, env_path, self.active_env)
                await self._runner('systemctl', '--user', 'restart', self.unit, timeout=240)
                await self._wait_loaded(target['id'])
                self.active_id = target['id']
                self._apply_active_metadata(target)
                try:
                    if hasattr(self.raw_llm, 'after_reload'):
                        await self.raw_llm.after_reload()
                except Exception as err:
                    log.warning('Model switcher: opening warmup skipped after switch (%s: %s)',
                                type(err).__name__, err)
                self.gate.phase = 'chat_ready'
                self.error = None
                log.info('Model switcher: active model is now %s', self.active_id)
        except Exception as err:
            self.error = str(err) or type(err).__name__
            log.error('Model switcher: switch to %s failed: %s', target['id'], self.error)
            if previous_env is not None:
                try:
                    tmp = self.active_env.with_suffix(self.active_env.suffix + '.rollback')
                    tmp.write_bytes(previous_env)
                    os.chmod(tmp, 0o600)
                    tmp.replace(self.active_env)
                    await self._runner('systemctl', '--user', 'restart', self.unit, timeout=240)
                except Exception as rb_err:
                    log.warning('Model switcher: rollback restart failed: %s', rb_err)
            self.gate.phase = 'chat_ready'
        finally:
            self.switching_to = None

    async def _wait_loaded(self, expected_id: str) -> None:
        deadline = time.monotonic() + self.reload_timeout
        checks = 0
        while time.monotonic() < deadline:
            try:
                r = await self.raw_llm.get('/health', timeout=3)
                if r.status_code == 200:
                    payload = r.json()
                    if payload.get('loaded') is True:
                        found = self.resolve(payload.get('model'))
                        if found is None or found['id'] == expected_id:
                            return
            except Exception:
                pass
            checks += 1
            if checks % 10 == 0:
                try:
                    state = (await self._runner('systemctl', '--user', 'is-active', self.unit, timeout=5)).strip()
                    if state == 'failed':
                        raise RuntimeError(f'{self.unit} failed while loading {expected_id}')
                except RuntimeError as unit_err:
                    if 'failed while loading' in str(unit_err):
                        raise
            await asyncio.sleep(1.0)
        raise RuntimeError(f'{expected_id} did not become ready within {self.reload_timeout}s')

    @staticmethod
    async def _run_command(*args, timeout: float = 120):
        proc = await asyncio.create_subprocess_exec(
            *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        try:
            out, err = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        except BaseException:
            proc.kill()
            await proc.wait()
            raise
        if proc.returncode:
            raise RuntimeError(f'{" ".join(args)} failed: {err.decode(errors="replace")[-400:]}')
        return out.decode(errors='replace')


def enable(app, auth, raw_llm, gate, config_path=None):
    path = config_path or os.environ.get('FRIDAY_MODELS_CONFIG') or '~/.config/friday/models.json'
    switcher = ModelSwitcher.from_path(path, raw_llm, gate)
    if switcher is None:
        return None
    router = APIRouter(prefix='/workspace/models', dependencies=auth)

    @router.get('')
    async def list_models():
        return switcher.status()

    @router.post('/select')
    async def select_model(body: SelectModelRequest):
        return await switcher.select(body.model, wait=body.wait)

    app.include_router(router)
    app.on_event('startup')(switcher.sync_from_live)
    return switcher
