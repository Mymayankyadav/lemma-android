# SPDX-License-Identifier: MPL-2.0
"""Read only the throwaway emulator. Keep numeric evidence, never a system trace or process dump."""
import collections
import hashlib
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

HEAD = 'ff4ccbb75be9f15251aa462d988627f9224562c1'
PACKAGE = 'io.github.mymayankyadav.lemma.browser.test'
NS = 1_000_000_000
OUT = Path('build/instrument')
LOG = Path('build/logcat.txt')
BEGIN = re.compile(r' LemmaDraw: begin pid=(\d+) bootNs=(\d+) monoNs=(\d+)')
# Native trace timestamps use the boot clock on API 35. Cross-check our app trace marker in that clock.
EVENT = re.compile(rb'^\s*(.*?)-(\d+)\s+(?:\([^)]*\)\s+)?\[(\d+)\].*?\s(\d+)\.(\d+):\s+(?:tracing_mark_write|0):\s+([BE])(?:\|(\d+)(?:\|(.*))?)?\s*$')
PROC = re.compile(r'^\s*(\d+)\s+' + re.escape(PACKAGE) + r'(?::([\w.-]+))?(?:\s|$)')
GUARD = '                Log.w("LemmaEntry", "start index=" + logIndex() + " step=" + step.name());\n'
OBSERVE = ('                if ("MiniKitInstrumentation".equals(step.name())) '
           'A37DrawObserver.start(getTargetContext());\n')


def stage(root):
    folder = Path('app/browser/src/androidTest/java/io/github/mymayankyadav/lemma/browser')
    name = folder / 'BrowserEntryInstrumentation.java'
    source = subprocess.check_output(['git', 'show', HEAD + ':' + str(name)])
    target = root / name
    timer = b'                long started = SystemClock.uptimeMillis();\n'
    checked = source.replace(timer, GUARD.encode() + timer)
    if (source.count(timer) != 1 or checked.count(GUARD.encode()) != 1 or name.read_bytes() != source
            or target.resolve() != target or target.samefile(name) or target.read_bytes() != checked):
        raise ValueError('unexpected staged BrowserEntry')
    observer = Path(__file__).with_name('A37DrawObserver.java').read_bytes()
    with (target.parent / 'A37DrawObserver.java').open('xb') as out:
        out.write(observer)
    measured = checked.replace(GUARD.encode(), (GUARD + OBSERVE).encode())
    target.write_bytes(measured)
    if target.read_bytes() != measured or name.read_bytes() != source:
        raise ValueError('unexpected draw staging')
    (OUT / 'a37-stage.txt').write_text(OBSERVE + 'Observer SHA256 ' + hashlib.sha256(observer).hexdigest()
                                       + '\nMeasured BrowserEntry SHA256 ' + hashlib.sha256(measured).hexdigest() + '\n')


def adb(*args, timeout=8):
    return subprocess.check_output([os.environ['ANDROID_HOME'] + '/platform-tools/adb', '-s', 'emulator-5554', *args],
                                   stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=timeout)


def census():
    # The entire, untruncated first argument must equal the known fixture package or a child.
    raw = adb('shell', 'cat /proc/uptime; ps -A -w -o PID,NAME:128 && cat /proc/uptime').decode(errors='replace').splitlines()
    if len(raw) < 3 or 'PID' not in raw[1] or 'NAME' not in raw[1]:
        raise ValueError('no ps header')
    first, last = (round(float(raw[i].split()[0]) * NS) for i in (0, -1))
    pids = {int(m[1]): m[2] or 'main' for line in raw[1:-1] if (m := PROC.match(line))}
    return first, last, pids


def native(trace, start, main, pids):
    """Completed outer producer queueBuffer slices. Binder-side calls and nested wrappers are not new frames."""
    stacks = collections.defaultdict(list)
    submits = {pid: [0] * 60 for pid in pids}
    threads = {pid: collections.Counter() for pid in pids}
    locations, first_by_cpu, last_by_cpu = {}, {}, {}
    markers, parsed, malformed, first, last = [], 0, 0, None, None
    counts = re.search(rb'entries-in-buffer/entries-written:\s*(\d+)/(\d+)', trace)
    for raw in trace.splitlines():
        m = EVENT.match(raw)
        if not m:
            if b'tracing_mark_write: B|' in raw or b'tracing_mark_write: E' in raw:
                malformed += 1
            continue
        parsed += 1
        thread, tid, cpu, sec, frac, kind, process, name = m.groups()
        ts = int(sec) * NS + int(frac[:9].ljust(9, b'0'))
        core = int(cpu)
        first_by_cpu[core] = min(ts, first_by_cpu.get(core, ts))
        last_by_cpu[core] = max(ts, last_by_cpu.get(core, ts))
        first = ts if first is None else min(first, ts)
        last = ts if last is None else max(last, ts)
        if kind == b'B':
            pid = int(process or 0)
            if pid not in pids:
                continue
            name = (name or b'').strip()
            if pid == main and name == b'A37DrawingStart':
                markers.append(ts - start)
            stack = stacks[tid]
            if name == b'queueBuffer' and not any(t[1] for t in stack) and b'binder' not in thread.lower():
                group = ('renderThread' if b'RenderThread' in thread else
                         'renderer' if b'Renderer' in thread else
                         'compositor' if b'Compositor' in thread else 'other')
            else:
                group = None
            stack.append((pid, group, ts))
        elif stacks.get(tid):
            pid, group, opened = stacks[tid].pop()
            if group and ts >= opened and start <= ts < start + 60 * NS:
                submits[pid][(ts - start) // NS] += 1
                threads[pid][group] += 1
                locations.setdefault(pid, []).append((ts - start) // 1000)
    cpus = re.search(rb'entries-in-buffer/entries-written:[^\n]*#P:(\d+)', trace)
    total = int(cpus[1]) if cpus else 0
    # A global first timestamp can hide a truncated ring on another CPU. Require the
    # trace from every reported CPU to bracket this window, even when counts agree.
    bracketed = (0 < total <= 256 and set(first_by_cpu) == set(range(total))
                 and all(first_by_cpu[cpu] <= start and last_by_cpu[cpu] >= start + 60 * NS
                         for cpu in first_by_cpu))
    coverage = {
        'traceSha256': hashlib.sha256(trace).hexdigest(), 'parsed': parsed, 'malformed': malformed,
        'markerOffsetNs': markers, 'firstNs': first, 'lastNs': last,
        'cpuCount': total, 'allCpusBracketWindow': bracketed,
        'firstByCpuNs': first_by_cpu, 'lastByCpuNs': last_by_cpu,
        'bufferCounts': [int(i) for i in counts.groups()] if counts else None,
        'overflow': (not counts or counts[1] != counts[2] or b'LOST ' in trace),
        'pendingProducerCalls': sum(bool(g and t < start + 60 * NS) for stack in stacks.values() for _, g, t in stack)
    }
    # Do not turn a failed trace, bad alignment or a missing positive control into zero Gecko FPS.
    valid = (bracketed and not coverage['overflow'] and not malformed and not coverage['pendingProducerCalls']
             and len(markers) == 1 and abs(markers[0]) < 100_000_000
             and sum(submits[main]) > 0)
    return coverage, valid, submits, threads, locations


def lifecycle(events, mono):
    # Short-lived Android services can fit between two ps snapshots. Supplement those snapshots
    # with ActivityManager's process events when present, never infer death from an empty log.
    names = re.compile(r'([0-9]+)\.([0-9]+)\s+.*?am_proc_(start|died)\s*:\s*\[(\d+),(\d+),(.*)')
    accepted = re.compile(re.escape(PACKAGE) + r'(?::([\w.-]+))?(?:,|\])')
    for event in events.splitlines():
        m = names.search(event)
        if not m:
            continue
        tail = m[6].partition(',')[2] if m[3] == 'start' else m[6]
        matched = accepted.match(tail)
        if matched:
            age = int(m[1]) * NS + int(m[2][:9].ljust(9, '0')) - mono
            if -240 * NS <= age < 60 * NS:
                yield [age, m[3], int(m[5]), matched[1] or 'main']


def summarize(log, samples, trace, errors, events=''):
    starts = BEGIN.findall(log)
    if len(starts) != 1:
        raise ValueError('missing or duplicate observation boundary')
    main, start, mono = map(int, starts[0])
    origin = {main: 'main'}
    observations, before, times = [], [], []
    for first, last, pids in samples:
        a, b = first - start, last - start
        if b < 0:
            if 'lemma_private' in pids.values():
                before.append([a, [p for p, name in pids.items() if name == 'lemma_private']])
            continue
        observations.append([a, b, sorted(pids)])
        times.append(b)
        if a < 60 * NS:
            for pid, name in pids.items():
                if origin.setdefault(pid, name) != name:
                    errors.append('pid-reuse')
    lifetimes = list(lifecycle(events, mono))
    for delta, action, pid, name in lifetimes:
        if delta >= 0 and origin.setdefault(pid, name) != name:
            errors.append('pid-reuse')
    frames = [0] * 60
    drops = 0
    for stamp, missed in re.findall(r' LemmaDraw: frame ns=(\d+) drops=(\d+)', log):
        if int(stamp) < 60 * NS:
            frames[int(stamp) // NS] += 1
            drops += int(missed)
    idle = sorted({int(t) // NS for t in re.findall(r' LemmaDraw: idle ns=(\d+)', log) if int(t) < 60 * NS})
    unavailable = re.findall(r' LemmaDraw: (\w+-unavailable)', log)
    sizes = [b - a for a, b in zip([0] + times, times)]
    if not times or times[-1] < 60 * NS or max(sizes) > 3 * NS or not any(main in p for _, _, p in observations):
        errors.append('incomplete-census')
    coverage, valid, submits, threads, events = native(trace, start, main, origin)
    if not valid:
        errors.append('unverified-trace')
    if not sum(frames) or drops or unavailable:
        errors.append('incomplete-activity-frames')
    processes = [{'pid': pid, 'name': name, 'submits': submits[pid] if valid else None,
                  'observedCalls': submits[pid], 'completedUs': events.get(pid, []), 'threads': threads[pid]}
                 for pid, name in sorted(origin.items())]
    return {
        'sha': HEAD, 'mode': os.environ['MODE'], 'tests': os.environ['TESTS'], 'sample': os.environ['DRAW_SAMPLE'],
        'mainPid': main, 'originBootNs': start, 'originMonoNs': mono, 'seconds': 60,
        'frames': frames, 'droppedMetrics': drops, 'unavailable': unavailable, 'idleSeconds': idle,
        'mainSeenAtEnd': bool(observations and main in observations[-1][2]),
        'processEventsNs': lifetimes, 'censusNs': observations, 'privateBeforeNs': before, 'processes': processes,
        'trace': coverage, 'errors': sorted(set(errors)), 'complete': not errors,
        'units': '60 one-second bins from MiniKit start. frames = activity window FrameMetrics by VSYNC_TIMESTAMP. '
                 'submits = completed outer non-Binder queueBuffer calls per PID, NOT presentation or offscreen work. '
                 'censusNs = [sample start ns, end ns, live fixture PIDs]. Missing from a sample is not proof of never alive.'
    }


def capture():
    errors, samples = [], []
    raw = b''
    try:
        # Two CPU tablets. Earlier long legs wrote up to 1.84M events before collection, more
        # than the 1.49M retained. Double the kernel ring, keeping the same observer and clock.
        adb('shell', 'atrace', '--async_start', '-b', '65536', '-a', PACKAGE, 'gfx')
    except (subprocess.SubprocessError, OSError):
        errors.append('trace-start-error')
    # This host-side sampler runs alongside Gradle. It cannot control the test process.
    while True:
        log = LOG.read_text(errors='replace') if LOG.exists() else ''
        found = BEGIN.search(log)
        if (OUT / 'a37-suite-finished').exists() and not found:
            break
        if ' LemmaEntry: start ' in log or found:
            try:
                sample = census()
                samples.append(sample)
                if found and sample[0] >= int(found[2]) + 60 * NS:
                    break
            except (subprocess.SubprocessError, OSError, ValueError, IndexError):
                errors.append('census-error')
                if (OUT / 'a37-suite-finished').exists():
                    break
        time.sleep(0.65)
    try:
        raw = adb('exec-out', 'atrace', '--async_stop', timeout=40)
    except (subprocess.SubprocessError, OSError):
        errors.append('trace-stop-error')
    try:
        events = adb('logcat', '-b', 'events', '-d', '-v', 'threadtime', '-v', 'monotonic', '-s', 'am_proc_start:I',
                     'am_proc_died:I').decode(errors='replace')
    except (subprocess.SubprocessError, OSError):
        events = ''
    data = summarize(LOG.read_text(errors='replace'), samples, raw, errors, events)
    (OUT / 'a37.json').write_text(json.dumps(data, separators=(',', ':')) + '\n')
    print('A37 measurement', 'complete' if data['complete'] else 'incomplete', data['errors'], flush=True)


if __name__ == '__main__':
    if os.environ['SHA'] != HEAD or os.environ['GITHUB_EVENT_NAME'] != 'push':
        raise ValueError('wrong measurement head or event')
    if sys.argv[1:] == ['stage']:
        stage(Path(os.environ['STAGE']).resolve(strict=True))
    elif sys.argv[1:] == ['capture']:
        capture()
    else:
        raise ValueError('stage or capture expected')
