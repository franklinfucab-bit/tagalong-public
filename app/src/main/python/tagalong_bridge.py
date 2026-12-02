"""Android bridge around the UNCHANGED desktop RX4 receiver.

beacon_dsp.py, highband_dsp.py, joint_delay_dsp.py, arrival_dsp.py,
beacon_importer.py and runtime_tuning.py are byte-identical copies of
SEN0325-Pico-Setup (see RX4_SOURCES.sha256). This file only converts the
Kotlin packet into the same (4096, 7) int16 array and health dict that
Session.record_beacon() builds, and records trials in the same layout as
tests/capture_rx4_phone_trial.py so the PC can replay them.

Receive-only: nothing here plays audio. A rejected estimate is never a 0 deg bearing.
"""
from datetime import datetime
import hashlib
import json
import math
import os
import time

import numpy as np

from beacon_dsp import BeaconEstimator, CHANNELS, PROFILES, SIZE

PAYLOAD_BYTES = SIZE * len(CHANNELS) * 2
CHECKPOINT = 'RX4'
RECEIVER = 'android-chaquopy'

_estimator = None
_geometry_path = None
_profile = None
_trial = None


def _bytes(data):
    if isinstance(data, (bytes, bytearray)):
        return bytes(data)
    try:
        return memoryview(data).cast('B').tobytes()
    except (TypeError, ValueError):
        return bytes(x & 0xff for x in data)


def _plain(value):
    """JSON-safe copy: numpy scalars to Python, non-finite floats to None."""
    if isinstance(value, dict):
        return {str(k): _plain(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_plain(v) for v in value]
    if isinstance(value, np.ndarray):
        return _plain(value.tolist())
    if isinstance(value, np.generic):
        value = value.item()
    if isinstance(value, float) and not math.isfinite(value):
        return None
    return value


def init(geometry_path, profile):
    """Fresh estimator, like Session.record_beacon() after a mode/generation change."""
    global _estimator, _geometry_path, _profile
    if profile not in PROFILES:
        raise ValueError('Unknown beacon profile: ' + str(profile))
    _geometry_path = str(geometry_path)
    _profile = str(profile)
    _estimator = BeaconEstimator(_geometry_path, _profile)
    return json.dumps({'profile': _profile, 'center_hz': PROFILES[_profile]['center'],
                       'band': [PROFILES[_profile]['low'], PROFILES[_profile]['high']]})


def reset():
    """Desktop sets beacon_estimator=None after a packet error; same effect here."""
    global _estimator
    if _geometry_path and _profile:
        _estimator = BeaconEstimator(_geometry_path, _profile)


def center_frequency(profile):
    return int(PROFILES[str(profile)]['center'])


def estimate(data, seq, dropped, rx_stall, process_us, now, timing_json=None):
    if _estimator is None:
        raise RuntimeError('init() must be called first')
    raw = _bytes(data)
    if len(raw) != PAYLOAD_BYTES:
        raise ValueError('Unexpected payload length %d' % len(raw))
    samples = np.frombuffer(raw, dtype='<i2').reshape(SIZE, len(CHANNELS)).copy()
    # Same keys and order as Session.record_beacon().
    health = {'frames': SIZE, 'fs': 48000, 'seq': int(seq), 'dropped': int(dropped),
              'rx_stall': int(rx_stall), 'process_us': int(process_us)}
    started = time.perf_counter()
    result, _tones = _estimator.estimate(samples, health, float(now))
    dsp_ms = round((time.perf_counter() - started) * 1000, 3)
    timing = json.loads(timing_json) if timing_json else {}
    timing['seq'] = int(seq)
    timing['dsp_ms'] = dsp_ms
    result['pipeline_timing'] = timing
    trial_state = None
    if _trial is not None:
        trial_state = _trial.add(samples, health, result)
    compact = {key: result.get(key) for key in (
        'valid', 'reason', 'angle_deg', 'raw_angle_deg', 'confidence', 'code_channels',
        'code_pnr_db', 'band_level_dbfs', 'method', 'direction_source', 'processing_ms',
        'received_at', 'heading_calibrated')}
    compact['dsp_ms'] = dsp_ms
    compact['trial'] = trial_state
    return json.dumps(_plain(compact))


class _Trial:
    """Bounded raw capture, same files as tests/capture_rx4_phone_trial.py."""

    def __init__(self, folder, seconds):
        if not 20 <= seconds <= 120:
            raise ValueError('Trial duration must be 20-120 seconds')
        self.folder = folder
        self.seconds = float(seconds)
        self.limit = math.ceil(self.seconds * 12)
        self.audio = []
        self.events = []
        self.start = None
        self.done = False

    def add(self, samples, health, result):
        if not self.done and result.get('profile') == _profile:
            if self.start is None:
                self.start = result['received_at']
            self.audio.append(samples.copy())
            self.events.append({'sequence': health['seq'], 'health': dict(health),
                                'received_at': result['received_at'],
                                'wall_time': datetime.now().astimezone().isoformat(),
                                'estimate': _plain(result)})
            if len(self.audio) >= self.limit or result['received_at'] - self.start >= self.seconds:
                self.done = True
        return self.state()

    def state(self):
        return {'recording': not self.done, 'done': self.done, 'windows': len(self.events),
                'valid': sum(1 for e in self.events if e['estimate'].get('valid')),
                'elapsed_s': round(self.events[-1]['received_at'] - self.start, 1) if self.events else 0.0}

    def finish(self, completion):
        os.makedirs(self.folder, exist_ok=False)
        events = self.events
        raw_name = None
        raw_sha = None
        if self.audio:
            raw_name = 'raw-seven-channel.npz'
            raw_path = os.path.join(self.folder, raw_name)
            np.savez(raw_path, audio=np.stack(self.audio),
                     sequence=np.array([e['sequence'] for e in events]),
                     received_at=np.array([e['received_at'] for e in events]))
            with open(raw_path, 'rb') as f:
                raw_sha = hashlib.sha256(f.read()).hexdigest()
        with open(_geometry_path, 'r', encoding='utf-8-sig') as f:
            geometry = json.load(f)
        report = {'checkpoint': CHECKPOINT, 'receiver': RECEIVER, 'profile': _profile,
                  'requested_seconds': self.seconds, 'completion': completion,
                  'windows': len(events), 'events': events,
                  'start_wall_time': events[0]['wall_time'] if events else None,
                  'end_wall_time': events[-1]['wall_time'] if events else None,
                  'duration_s': round(events[-1]['received_at'] - events[0]['received_at'], 3) if events else 0,
                  'raw_file': raw_name, 'raw_sha256': raw_sha, 'geometry': geometry,
                  'clock': 'Android SystemClock.elapsedRealtimeNanos at estimate call, seconds',
                  'protocol': 'Phone receiver trial. Playback transitions and true bearing are not synchronized.',
                  'audio_output': 'receive-only; no playback on the receiving phone'}
        path = os.path.join(self.folder, 'trial.json')
        with open(path, 'w', encoding='utf-8') as f:
            json.dump(report, f, ensure_ascii=False, indent=2)
        self.audio = []
        self.events = []
        return path


def trial_start(base_folder, seconds):
    global _trial
    folder = os.path.join(str(base_folder), datetime.now().strftime('phone-trial-%Y%m%d-%H%M%S'))
    _trial = _Trial(folder, float(seconds))
    return json.dumps(_trial.state())


def trial_finish(completion):
    """Returns the trial.json path, or '' when no trial was active."""
    global _trial
    trial, _trial = _trial, None
    if trial is None:
        return ''
    return trial.finish(str(completion))
