"""Own shared GPU handoffs or resident dedicated-GPU image jobs."""
import asyncio
import base64
import contextlib
import hashlib
import io
import json
import math
import os
from pathlib import Path
import time
import uuid

import httpx
from fastapi import HTTPException
from PIL import Image
from .policy import validate, MAX_LOAD_SECONDS, MAX_RENDER_SECONDS
from .spawn import spawn_args


def atomic(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix('.tmp')
    with temporary.open('w') as f:
        json.dump(value, f)
        f.flush()
        os.fsync(f.fileno())
    temporary.replace(path)


class GpuGate:
    def __init__(self):
        self.condition = asyncio.Condition()
        self.readers = 0
        self.exclusive = False
        self.phase = 'chat_ready'
        self.error = None
        self.foreground = {}
        self.maintenance_file = None
        self.image_lock = asyncio.Lock()
        # While a video renders on both cards, when chat is expected back (wall-clock seconds).
        self.video_until = None

    def maintenance_paused(self):
        return bool(self.maintenance_file and self.maintenance_file.exists())

    def background_allowed(self, concurrent=False):
        return (not self.exclusive and not self.maintenance_paused() and
                (concurrent or (self.readers == 0 and not any(deadline > time.monotonic() for deadline in self.foreground.values()))))

    async def acquire_chat(self):
        async with self.condition:
            if self.exclusive and self.phase == 'video':
                # Not the brief handoff clients wait through: a different flag, so they report it instead of retrying.
                minutes = max(1, round(((self.video_until or time.time()) - time.time()) / 60))
                raise HTTPException(503, {'code': 'gpu_video', 'phase': self.phase, 'minutes_left': minutes,
                                         'message': f'Chat is paused while a video renders on both GPUs, back in about {minutes} min.'},
                                    headers={'Retry-After': '60', 'X-Assistant-GPU-Busy': 'video'})
            if self.exclusive:
                msg = ('Switching local model. Retry shortly.' if self.phase == 'switching_model'
                       else 'GPU is generating an image or restoring chat. Retry shortly.')
                raise HTTPException(503, {'code': 'gpu_busy', 'phase': self.phase,
                                         'message': msg},
                                    headers={'Retry-After': '3', 'X-Assistant-GPU-Busy':'1'})
            self.readers += 1

    async def release_chat(self):
        async with self.condition:
            self.readers -= 1
            self.condition.notify_all()

    @contextlib.asynccontextmanager
    async def image_lease(self, borrow_chat=True):
        async with self.image_lock:
            if not borrow_chat:
                yield
                return
            async with self.shared_image_lease():
                yield

    @contextlib.asynccontextmanager
    async def shared_image_lease(self):
        async with self.condition:
            if self.exclusive:
                raise RuntimeError('Another GPU handoff is active')
            self.exclusive = True
            self.phase = 'waiting_for_chat'
        try:
            async with self.condition:
                await asyncio.wait_for(self.condition.wait_for(lambda: self.readers == 0), 600)
            yield
        finally:
            async with self.condition:
                # Recovery failure blocks inference until an explicit successful recovery.
                self.exclusive = self.phase == 'recovery_failed'
                self.condition.notify_all()


class GatedClient:
    """Track the entire HTTP stream, including its final close, before allowing a swap."""
    def __init__(self, client, gate):
        self.client, self.gate = client, gate

    def build_request(self, *args, **kwargs):
        return self.client.build_request(*args, **kwargs)

    async def get(self, path, **kwargs):
        if path == '/health':
            return await self.client.get(path, **kwargs)
        return await self.wait_send(self.build_request('GET', path, **kwargs))

    async def post(self, path, **kwargs):
        return await self.wait_send(self.build_request('POST', path, **kwargs))

    @contextlib.asynccontextmanager
    async def stream(self, method, path, **kwargs):
        """httpx-style streaming for saved browser chats; the lease is held until the stream closes."""
        response = await self.wait_send(self.build_request(method, path, **kwargs), stream=True)
        try:
            yield response
        finally:
            await response.aclose()

    async def wait_send(self, request, stream=False):
        deadline = time.monotonic() + 600
        while True:
            if not self.gate.background_allowed():
                if self.gate.phase == "recovery_failed":raise HTTPException(503, 'Chat recovery failed')
                await asyncio.sleep(.25)
                continue
            try:
                return await self.send(request, stream=stream)
            except HTTPException as error:
                if error.status_code != 503 or self.gate.phase == "recovery_failed" or time.monotonic() >= deadline:
                    raise
                await asyncio.sleep(1)

    async def send(self, request, stream=False, **kwargs):
        await self.gate.acquire_chat()
        try:
            response = await self.client.send(request, stream=stream, **kwargs)
        except BaseException:
            await self.gate.release_chat()
            raise
        if not stream:
            await self.gate.release_chat()
            return response
        original_close = response.aclose
        released = False
        async def close():
            nonlocal released
            try:
                await original_close()
            finally:
                if not released:
                    released = True
                    await self.gate.release_chat()
        response.aclose = close
        return response


class SystemRuntime:
    IMAGE_UNIT = 'assistant-qwen-image.service'

    def __init__(self, config, raw_llm):
        self.config = config
        self.raw_llm = raw_llm
        self.http = httpx.AsyncClient(base_url='http://127.0.0.1:8192', timeout=30)
        self.dedicated = config.get('placement', 'shared') == 'dedicated'
        self.loaded = False
        if config.get('placement', 'shared') not in ('shared', 'dedicated'):
            raise ValueError('Image placement must be shared or dedicated')
        if self.dedicated:
            device = config.get('environment', {}).get('CUDA_VISIBLE_DEVICES', '')
            if not device.startswith('GPU-') or ',' in device:
                raise ValueError('Dedicated images require one physical GPU UUID in CUDA_VISIBLE_DEVICES')

    async def command(self, *args, timeout=65):
        argv, spawn = spawn_args(*args)
        proc = await asyncio.create_subprocess_exec(*argv, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE, **spawn)
        try:
            out, err = await asyncio.wait_for(proc.communicate(), timeout)
        except BaseException:
            proc.kill()
            await proc.wait()
            raise
        if proc.returncode:
            raise RuntimeError(f'{args[0]} failed: {err.decode()[-500:]}')
        return out.decode()

    async def preflight(self):
        def verify():
            c = self.config
            for item in c['files'] + [{'path': c['command'][0], 'sha256': c['binary_sha256']}]:
                p = Path(item['path'])
                if not p.is_file():
                    raise RuntimeError(f'Image runtime file is missing: {p.name}')
                if 'bytes' in item and p.stat().st_size != item['bytes']:
                    raise RuntimeError(f'Image model size mismatch: {p.name}')
            # Config was generated after checksum verification; recheck when metadata changes.
            for item in c['files']:
                stat = Path(item['path']).stat()
                if stat.st_size != item['verified_size'] or stat.st_mtime_ns != item['verified_mtime_ns']:
                    raise RuntimeError('Image model changed since verification. Reverify before using it.')
            p = Path(c['command'][0]); stat = p.stat()
            if stat.st_size != c['binary_size'] or stat.st_mtime_ns != c['binary_mtime_ns']:
                raise RuntimeError('Image runtime changed since verification. Reverify before using it.')
        await asyncio.to_thread(verify)
        if self.dedicated:
            return
        # Never stop a directly connected client outside our gateway while it is generating.
        end = time.monotonic() + 600
        while True:
            r = await self.raw_llm.get('/slots', timeout=5)
            r.raise_for_status()
            if not any(s.get('is_processing') for s in r.json()):
                break
            if time.monotonic() > end:
                raise RuntimeError('Chat model is still busy; image generation was not started')
            await asyncio.sleep(1)
        argv, spawn = spawn_args('systemctl', '--user', 'is-active', '--quiet', self.config['llm_unit'])
        proc = await asyncio.create_subprocess_exec(*argv, **spawn)
        if await proc.wait() != 0:
            raise RuntimeError('Chat service is not active; restore it before requesting images')

    async def unload_chat(self):
        await self.command('systemctl', '--user', 'stop', self.config['llm_unit'])
        gpu = await self.command('nvidia-smi', '--query-compute-apps=pid,used_memory', '--format=csv,noheader,nounits')
        if any(line.strip() for line in gpu.splitlines()):
            raise RuntimeError('Another GPU compute process is active; image model was not started')

    async def load_image(self, cancelled):
        if self.dedicated:
            state = (await self.command('systemctl', '--user', 'show', self.IMAGE_UNIT,
                                        '--property=ActiveState', '--value')).strip()
            if state in ('active', 'activating'):
                await self.wait_image(cancelled)
                return
        command = self.config['command']
        environment = ['--setenv=' + key + '=' + value for key, value in self.config.get('environment', {}).items()]
        await self.command('systemd-run', '--user', '--unit=assistant-qwen-image', '--collect',
                           '--property=KillMode=control-group', '--property=TimeoutStopSec=30',
                           '--property=BindsTo=assistant-api.service', '--property=After=assistant-api.service',
                           *environment, *command)
        await self.wait_image(cancelled)

    async def wait_image(self, cancelled):
        end = time.monotonic() + MAX_LOAD_SECONDS
        while time.monotonic() < end:
            if cancelled():
                raise asyncio.CancelledError()
            try:
                r = await self.http.get('/sdcpp/v1/capabilities', timeout=3)
                if r.status_code == 200:
                    model = r.json().get('model', {})
                    command = self.config['command']
                    expected = Path(command[command.index('--diffusion-model') + 1]).stem
                    if expected not in str(model):
                        raise RuntimeError('Unexpected image model on the managed port')
                    self.loaded = True
                    return
            except httpx.HTTPError:
                pass
            await asyncio.sleep(1)
        raise RuntimeError(f'Qwen Image did not become ready within {MAX_LOAD_SECONDS // 60} minutes')

    async def image_ready(self):
        try:
            response = await self.http.get('/sdcpp/v1/capabilities', timeout=2)
            command = self.config['command']
            expected = Path(command[command.index('--diffusion-model') + 1]).stem
            self.loaded = response.status_code == 200 and expected in str(response.json().get('model', {}))
        except (httpx.HTTPError, ValueError):
            self.loaded = False
        return self.loaded

    async def generate(self, request, cancelled, update):
        prompt = request['prompt']
        if request.get('transparent'):
            prompt = 'This is an RGBA image with transparency. ' + prompt + ' The image has alpha channel and the background is transparent.'
        body = {'prompt': prompt, 'width': request['width'], 'height': request['height'],
                'seed': request['seed'], 'batch_count': 1, 'output_format': 'png',
                'sample_params': {'sample_method': 'euler', 'sample_steps': request['steps'],
                                  'guidance': {'txt_cfg': 4}}}
        # Distilled models can pin their required schedule and CFG in the local config.
        body['sample_params'].update(self.config.get('sample_params', {}))
        if self.config.get('sampling_profile') == 'qwen-image-2.1-lightning':
            # LightX2V's four-step training schedule: exponential dynamic shift,
            # 256/8192 sequence anchors, shifts 0.5/0.9, no terminal stretching.
            sequence = (request['width'] // 16) * (request['height'] // 16)
            shift = math.exp(0.5 + (sequence - 256) * (0.9 - 0.5) / (8192 - 256))
            # A fixed shift for a model the adapter wasn't trained on: on Qwen Image 2.1 Turbo at partial
            # strength, 3 keeps detail without the over-sharpening and stray objects of the default at every size.
            if isinstance(self.config.get('lightning_shift'), (int, float)) and self.config['lightning_shift'] > 0:
                shift = float(self.config['lightning_shift'])
            sigmas = [1.0] + [shift / (shift + 1 / t - 1) for t in (0.75, 0.5, 0.25)] + [0.0]
            body['sample_params'].update(sample_method='euler', sample_steps=4,
                                         guidance={'txt_cfg':1}, custom_sigmas=sigmas)
        if self.config.get('lora'):
            body['lora'] = self.config['lora']
        if request.get('references'):
            body['ref_images'] = request['references']
            body['auto_resize_ref_image'] = False
        r = await self.http.post('/sdcpp/v1/img_gen', json=body)
        r.raise_for_status()
        remote_id = r.json()['id']
        update(remote_id=remote_id)
        end = time.monotonic() + MAX_RENDER_SECONDS
        while time.monotonic() < end:
            if cancelled():
                raise asyncio.CancelledError()
            r = await self.http.get(f'/sdcpp/v1/jobs/{remote_id}')
            r.raise_for_status()
            state = r.json()
            if state['status'] == 'completed':
                raw = base64.b64decode(state['result']['images'][0]['b64_json'], validate=True)
                with Image.open(io.BytesIO(raw)) as image:
                    if image.size != (request['width'], request['height']):
                        raise RuntimeError('Image output has unexpected dimensions')
                    image.verify()
                return raw
            if state['status'] in ('failed', 'cancelled'):
                raise RuntimeError(str(state.get('error') or state['status'])[:500])
            update(progress=state.get('progress'))
            await asyncio.sleep(1)
        raise RuntimeError('Image generation exceeded the 15-minute render limit')

    async def unload_image(self):
        # This unit is owned exclusively by this manager, never a prior panorama server.
        state = (await self.command('systemctl', '--user', 'show', self.IMAGE_UNIT, '--property=LoadState', '--value')).strip()
        if state != 'not-found':
            await self.command('systemctl', '--user', 'stop', self.IMAGE_UNIT)
        self.loaded = False

    async def restore_chat(self):
        seconds = float(self.config.get('llm_reload_timeout_seconds', 240))
        if not 30 <= seconds <= 1800:
            raise ValueError('Model reload timeout must be between 30 and 1800 seconds')
        await self.command('systemctl', '--user', 'start', self.config['llm_unit'])
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            try:
                response = await self.raw_llm.get('/health', timeout=3)
                if response.status_code == 200:
                    try:
                        state = response.json()
                    except ValueError:
                        state = None
                    if isinstance(state, dict) and state.get('loaded', True):
                        after_reload = getattr(self.raw_llm, 'after_reload', None)
                        if after_reload is not None:
                            await after_reload()
                        return
            except httpx.HTTPError:
                pass
            await asyncio.sleep(1)
        raise RuntimeError(f'Chat service did not reload within {seconds:g} seconds')


class ImageManager:
    TERMINAL = {'completed', 'failed', 'cancelled'}

    def __init__(self, root, gate, runtime, store, owns_runtime=True):
        self.root = Path(root); self.root.mkdir(parents=True, exist_ok=True)
        self.gate, self.runtime, self.store = gate, runtime, store
        self.worker_task = None
        self.current = None
        self.current_job_id = None
        self.stopping = False
        self.journal = self.root / 'gpu-state.json'
        self.dedicated = getattr(runtime, 'dedicated', False)
        self.owns_runtime = owns_runtime
        self.warm_error = None
        # True while a video is rendering or queued (set by the video service); a warm-up then would only be undone.
        self.video_busy = lambda: False
        self.warming = None

    def path(self, job_id):
        try:
            job_id = uuid.UUID(job_id).hex
        except ValueError:
            raise HTTPException(400, 'Invalid image job id')
        return self.root / f'{job_id}.json'

    def get(self, job_id):
        p = self.path(job_id)
        if not p.exists():
            raise HTTPException(404, 'Image job not found')
        return json.loads(p.read_text())

    def jobs(self):
        return sorted((json.loads(p.read_text()) for p in self.root.glob('*.json') if p.name != self.journal.name), key=lambda j:j['created'], reverse=True)[:100]

    def update(self, job_id, **fields):
        job = self.get(job_id); job.update(fields, updated=time.time()); atomic(self.path(job_id), job)
        return job

    def create(self, request):
        if self.gate.maintenance_paused():raise HTTPException(503, "Image generation is paused during model experiments. Try again when tests finish.")
        try:
            validate(request)
            for file_id in request.get('reference_file_ids', []):
                if not isinstance(file_id, str) or len(file_id) != 32 or any(c not in '0123456789abcdef' for c in file_id):
                    raise ValueError('Invalid reference image id')
                if not self.store.file(file_id)['mime'].startswith('image/'):
                    raise ValueError('References must be image files')
        except ValueError as e:
            raise HTTPException(400, str(e))
        p = self.path(request['id'])
        if p.exists():
            old = self.get(request['id'])
            if old['request'] != request:
                raise HTTPException(409, 'Image job id already has different parameters')
            return old
        if sum(j['status'] not in self.TERMINAL for j in self.jobs()) >= 4:
            raise HTTPException(429, 'Image queue is full')
        if len(self.jobs()) >= 100:
            raise HTTPException(429, 'Remove finished image jobs before creating more')
        job = {'id': uuid.UUID(request['id']).hex, 'request': request, 'prompt': request['prompt'],
               'status':'queued', 'phase':'queued', 'created':time.time(), 'updated':time.time(),
               'cancel_requested':False, 'artifact':None, 'error':None}
        atomic(p, job)
        return job

    def cancel(self, job_id):
        """A job that hasn't started is cancelled at once; a running one stops at its next check."""
        job = self.get(job_id)
        if job['status'] in self.TERMINAL:
            return job
        if job['status'] == 'queued':
            return self.update(job_id, cancel_requested=True, status='cancelled', phase='cancelled')
        return self.update(job_id, cancel_requested=True)

    async def recover(self):
        if self.journal.exists() and json.loads(self.journal.read_text()).get('borrowed'):
            self.gate.exclusive = True
            self.gate.phase = 'restoring_chat'
            try:
                await self.runtime.unload_image()
                await self.runtime.restore_chat()
                atomic(self.journal, {'borrowed':False})
            except Exception as e:
                self.gate.phase = 'recovery_failed'; self.gate.error = str(e)
                raise
            self.gate.exclusive = False; self.gate.phase = 'chat_ready'
        for job in self.jobs():
            if job['status'] == 'running':
                self.update(job['id'], status='failed', phase='interrupted', error='Server restarted during generation; chat restored. Start a new image request to retry.')
            elif job['status'] == 'completed' and not job.get('artifact'):
                self.update(job['id'], status='failed', phase='failed', error='Image generation ended without an image. Start a new image request to retry.')

    async def execute(self, job):
        job_id = job['id']
        def update(**fields):
            if 'phase' in fields and not self.dedicated:
                self.gate.phase = fields['phase']
            return self.update(job_id, **fields)
        def cancelled():
            return self.get(job_id)['cancel_requested']
        if cancelled():
            update(status='cancelled', phase='cancelled'); return
        result = None; error = None; borrowed = False; was_cancelled = False
        async with self.gate.image_lease(borrow_chat=not self.dedicated):
            if cancelled():
                # Cancelled while it waited for the GPU (cancel() already marked it): nothing ran.
                update(status='cancelled', phase='cancelled'); return
            try:
                update(status='running', phase='preparing')
                await self.runtime.preflight()
                if cancelled():
                    raise asyncio.CancelledError()
                # Persist before the stop command, so a crash always triggers restoration.
                if not self.dedicated:
                    atomic(self.journal, {'borrowed':True, 'job_id':job_id})
                    borrowed = True
                    update(phase='unloading_chat')
                    await self.runtime.unload_chat()
                update(phase='loading_image')
                await self.runtime.load_image(cancelled)
                self.warm_error = None
                update(phase='generating')
                request = dict(job['request'])
                def references():
                    encoded = []
                    for file_id in request.get('reference_file_ids', []):
                        with Image.open(self.store.files / file_id) as image:
                            if image.width * image.height > 32_000_000:
                                raise ValueError('Reference image is too large')
                            image = image.convert('RGB'); image.thumbnail((512, 512))
                            # Qwen's VAE requires a 32-pixel grid when runtime resizing is disabled.
                            size = tuple(max(32, ((side + 16) // 32) * 32) for side in image.size)
                            if image.size != size:
                                image = image.resize(size, Image.Resampling.LANCZOS)
                            out = io.BytesIO(); image.save(out, format='PNG')
                            encoded.append(base64.b64encode(out.getvalue()).decode())
                    return encoded
                request['references'] = await asyncio.to_thread(references)
                result = await asyncio.wait_for(self.runtime.generate(request, cancelled, update), MAX_RENDER_SECONDS + 5)
                # Save the artifact before advertising completion or restoring shared-card chat.
                artifact = await asyncio.to_thread(self.store.put_file, result, f'qwen-image-{job_id[:8]}.png', 'image/png')
                update(artifact=artifact)
            except asyncio.CancelledError:
                was_cancelled = True
            except Exception as e:
                error = (str(e).strip() or type(e).__name__)[:1000]
            finally:
                if self.dedicated and (was_cancelled or error):
                    # Recycle an interrupted/failed renderer without leaving uncertain
                    # sampler work alive. The next image reloads; chat/ASR stay loaded.
                    try:
                        await self.runtime.unload_image()
                    except Exception as e:
                        error = f'Image cleanup failed: {e}'
                if borrowed:
                    update(phase='restoring_chat')
                    try:
                        await self.runtime.unload_image()
                        await self.runtime.restore_chat()
                        atomic(self.journal, {'borrowed':False})
                    except Exception as e:
                        self.gate.phase = 'recovery_failed'; self.gate.error = str(e)
                        update(status='failed', phase='recovery_failed', error=f'Chat restoration failed: {e}')
                        return
                self.gate.phase = 'chat_ready'
                update(status='cancelled' if was_cancelled else 'failed' if error else 'completed',
                       phase='cancelled' if was_cancelled else 'failed' if error else 'completed', error=error)
                self.gate.phase = 'chat_ready'

    async def warm(self):
        """Starts loading the resident model in the background when someone is about to want it (the Images page
        opened), unless it is loaded, already loading, or a video needs the card. Says whether it started."""
        if not self.dedicated or self.stopping or self.video_busy() or (self.warming and not self.warming.done()):
            return False
        if await self.runtime.image_ready():
            return False
        self.warming = asyncio.create_task(self.rewarm())
        return True

    async def rewarm(self):
        """Reload the resident image model after something else borrowed its card (a video render)."""
        if not self.dedicated or self.stopping or self.gate.maintenance_paused():
            return
        try:
            async with self.gate.image_lease(borrow_chat=False):
                await self.runtime.preflight()
                await self.runtime.load_image(lambda: self.stopping)
            self.warm_error = None
        except asyncio.CancelledError:
            raise
        except Exception as e:
            self.warm_error = str(e)[:500]

    async def worker(self):
        while not self.stopping:
            job = next((j for j in reversed(self.jobs()) if j['status'] == 'queued'), None)
            if job and self.gate.phase != 'recovery_failed' and not self.gate.maintenance_paused():
                self.current_job_id = job['id']
                self.current = asyncio.create_task(self.execute(job))
                try:
                    await self.current
                except Exception as error:
                    self.update(job['id'], status='failed', phase='recovery_failed' if self.gate.phase == 'recovery_failed' else 'failed', error=str(error)[:500])
                finally:
                    self.current = None
                    self.current_job_id = None
            await asyncio.sleep(.5)

    async def start(self):
        await self.recover()
        self.worker_task = asyncio.create_task(self.warm_and_work())

    async def warm_and_work(self):
        if self.dedicated and not self.gate.maintenance_paused():
            try:
                async with self.gate.image_lease(borrow_chat=False):
                    await self.runtime.preflight()
                    await self.runtime.load_image(lambda: self.stopping)
            except asyncio.CancelledError:
                raise
            except Exception as e:
                self.warm_error = str(e)[:500]
        await self.worker()

    async def stop(self):
        self.stopping = True
        if self.current:
            job_id = self.current_job_id
            self.current.cancel()
            try:
                await self.current  # Restoration must finish before the API exits.
            except asyncio.CancelledError:
                # Cancellation while waiting for the image lock has not entered execute's
                # cleanup block and must not interrupt closing a private session.
                if job_id:
                    self.update(job_id, status='cancelled', phase='cancelled')
        if self.worker_task:
            self.worker_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self.worker_task
        if self.dedicated:
            if self.owns_runtime:
                await self.runtime.unload_image()
            else:
                # Native job responses include prompts/images in process memory. Clear
                # them when a private session ends, after any other session's render.
                async with self.gate.image_lease(borrow_chat=False):
                    await self.runtime.unload_image()
