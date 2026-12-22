// SPDX-License-Identifier: MPL-2.0
// Synthetic inputs only. Never open a device connection or start instrumentation.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, symlinkSync, writeFileSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';

const workflow = readFileSync(new URL('../../../.github/workflows/browser-device.yml', import.meta.url), 'utf8');
function block(name) {
  const step = workflow.split(/^      - /m).filter(s => s.startsWith('name: ' + name + '\n'));
  assert.equal(step.length, 1);
  return step[0].split('        run: |\n')[1].replace(/^          /gm, '');
}
const launcher = block('Start the emulator');
const tests = block("Run the browser host's device tests");
const collect = block('Collect device evidence even after an interrupted step');
const observer = launcher.split("<<'PYHEALTH' >/dev/null 2>&1 &\n")[1].split('\nPYHEALTH')[0];
const snapshot = collect.slice(collect.indexOf('# A missing, partial'));
const extraction = observer.split("\nif __name__ == '__main__':")[0];
const models = String.raw`
def evidence():
    out = []
    def emit(line):
        out.append(line)
        return len(line)
    return Evidence(emit), out

def frame(b):
    return b'%04x' % len(b) + b

def guest(tag, body):
    return b'  123.456 111 222 I am_' + tag + b': [' + body + b']\r\n'

def start(pid, suffix=b''):
    return guest(b'proc_start', b'0,' + pid + b',10123,' + PACKAGE + suffix + b',hidden,never-print')

def died(pid, suffix=b''):
    return guest(b'proc_died', b'0,' + pid + b',' + PACKAGE + suffix + b',ignored')

def throws(exc, fn):
    try:
        fn()
    except exc:
        return
    raise AssertionError('expected exception')

def lifecycle():
    ev, out = evidence()
    stream = Stream(ev, 1)
    stream.accept(b'--------- beginning of events\n' + start(b'3') + start(b'8', b':content'))
    stream.accept(guest(b'crash', b'0,8,' + PACKAGE + b':content,untrusted') + died(b'8', b':content'))
    assert stream.guest.last == (1, 1, 8, 2, 123456) and 3 in stream.guest.live
    assert not ev.incomplete
    stream.accept(guest(b'anr', b'0,3,' + PACKAGE + b',ANR detail') + guest(b'kill', b'0,3,' + PACKAGE + b',reason'))
    assert stream.guest.last == (2, 0, 3, 1, 123456) and 3 in stream.guest.live
    stream.accept(died(b'3') + start(b'3'))
    assert stream.guest.last == (0, 0, 3, 3, 123456)
    stream.accept(start(b'3', b'.other') + died(b'3'))
    assert stream.guest.last == (1, 0, 3, -1, 123456) and ev.incomplete
    assert not any(t in b''.join(out) for t in [b'untrusted', b'reason', b'ANR', b'other', PACKAGE, b'content'])

def bounds():
    ev, out = evidence()
    for name in list(ev.left):
        if name != 'summary':
            for i in range(600):
                ev.row(name, 'process', i)
    ev.row('summary', 'end', 1, int(ev.incomplete), ev.drops)
    assert ev.drops and ev.incomplete and len(out) <= 512 and len(b''.join(out)) <= 49152
    assert max(map(len, out)) <= 96 and out[-1].startswith(b'end\t')
    throws(OSError, lambda: Evidence(lambda line: 0))
    throws(OSError, lambda: Evidence(lambda line: (_ for _ in ()).throw(OSError())))
    stream = Stream(ev, 1)
    stream.accept(b'bad\n')
    for i in range(70):
        stream.accept(start(str(i+1).encode()))
    assert len(stream.guest.live) == 64
    for limit in ('bytes','records','frame'):
        s = Stream(ev, 1)
        if limit == 'bytes': s.bytes = 4194304
        if limit == 'records': s.records = 32768
        throws(OverflowError, lambda: s.accept(b'x'*4096 if limit == 'frame' else b'x\n'))
    t = Stream(ev, 0)
    throws(OverflowError, lambda: t.accept(b'ffff'))
    throws(ValueError, lambda: Stream(ev, 0).accept(b'nope'))
    throws(ValueError, lambda: Stream(ev, 0).accept(frame(b'emulator-5554\tdevice\nemulator-5554\toffline\n')))
    ev.drops = 65535
    ev.row('gap', 'unknown', 0)
    assert ev.drops == 65535

def inventory():
    ev, out = evidence()
    stream = Stream(ev, 0)
    packet = frame(b'other-serial\tdevice\nemulator-5554\tdevice\n')
    for b in packet:
        stream.accept(bytes([b]))
    assert stream.state == 1 and not stream.interrupted
    stream.accept(frame(b'emulator-5554\toffline\n') + frame(b''))
    assert stream.state == 0 and stream.interrupted
    stream.accept(frame(b'emulator-5554\tunauthorized\n'))
    assert stream.state == 3 and len(out) == 5 and not any(b'serial' in x for x in out)

def transport():
    class Server:
        def __init__(self, ack):
            self.ack, self.sent, self.closed = ack, [], False
        def connect(self, addr):
            assert addr == ('127.0.0.1', 5037)
        def sendall(self, p):
            self.sent.append(p)
        def recv(self, n):
            reply, self.ack = self.ack[:1], self.ack[1:]
            return reply
        def settimeout(self, n):
            assert 0 <= n <= 2
        def setblocking(self, state):
            assert state is False
        def close(self):
            self.closed = True
    for events, ack in [(0, b'OKAY'), (1, b'OKAYOKAY'), (1, b'FAIL'), (1, b'OKAY')]:
        s = Server(ack)
        socket.socket = lambda: s
        if ack == b'FAIL' or events and ack == b'OKAY':
            throws(ValueError if ack == b'FAIL' else EOFError, lambda: subscribe(events, clock()+2))
            assert s.closed and len(s.sent) <= 2
        else:
            assert subscribe(events, clock()+2) is s
            assert s.sent == ([frame(b'host:transport:emulator-5554'), frame(EVENTS)] if events else [frame(b'host:track-devices')])
    assert EVENTS == b'shell:logcat -b events -T 1 -v threadtime -v monotonic -s am_proc_start:I am_proc_died:I am_kill:I am_crash:I am_anr:I'

def fakehost():
    global identity, group, read, size, qemu
    from types import SimpleNamespace
    fake = SimpleNamespace(proc={10:(1,50),11:(1,51)}, child=False, q={10}, k=0, v=0, i=1)
    class Group:
        def stat(self):
            return SimpleNamespace(st_dev=3, st_ino=fake.i)
        def __truediv__(self, item):
            return item
    def data(path, n):
        if str(path).endswith('/children'):
            return b'11' if fake.child else b''
        if str(path).endswith('/status'): return b'VmRSS: 100'
        if str(path).endswith('/meminfo'): return b'MemAvailable: 1'
        if str(path).endswith('/vmstat'): return b'oom_kill %d' % fake.v
        if path == 'memory.events': return b'oom 2\noom_kill %d' % fake.k
        return b''
    read = data
    size = lambda path: -2 if path == 'memory.max' else 100
    group = lambda pid: Group()
    identity = lambda pid: fake.proc[pid]
    qemu = lambda pid: pid in fake.q
    return fake

def host():
    fake = fakehost()
    ev, out = evidence()
    h = Host(ev, 10)
    h.sample()
    assert h.guest == 10 and h.states[1] == 1 and h.counts == (0, 2, 0)
    assert h.low == 1 and h.rss == h.peak == 100 and not ev.incomplete
    fake.proc[10] = (2,50)
    fake.k = 1
    h.sample()
    assert h.states[1] == 2 and h.counts == (0, 2, 1)
    fake.proc[10] = (1, 55)
    fake.k = 0
    h.sample()
    assert h.states[1] == 3 and ev.incomplete
    fake.proc[10] = (0, -1)
    h.sample()
    assert h.states[1] == 0
    fake = fakehost()
    ev, out = evidence()
    h = Host(ev, 10)
    fake.q = {11}
    h.sample()
    assert h.guest is None
    fake.child = True
    h.sample()
    assert h.guest == 11
    fake.proc[10] = (0, -1)
    fake.i = 7
    h.sample()
    assert h.states[1] == 1 and ev.incomplete
    fake.proc[11] = (-1, -1)
    h.sample()
    assert h.states[1] == -1
    # Same PID survives an exec from the launcher into QEMU.
    fake = fakehost()
    fake.q = set()
    ev, out = evidence()
    h = Host(ev, 10)
    h.sample()
    fake.q = {10}
    h.sample()
    assert h.guest == 10 and h.states == {0:1, 1:1}
    fake = fakehost()
    fake.q = set()
    ev, out = evidence()
    h = Host(ev, 10)
    h.sample()
    fake.proc[10] = (0, -1)
    h.sample()
    h.summary()
    assert h.guest is None and ev.incomplete
    globals()['read'] = lambda *args: b''
    missing, _ = evidence()
    h = Host(missing, 10)
    h.sample()
    assert h.counts == (-1,-1,-1) and missing.incomplete

def loop():
    global subscribe, clock, BOUND
    fakehost()
    BOUND = 12
    for case in ('normal','stop-first','refused','offline','eof','event-eof','expiry','garbage','no-guest'):
        now, calls, made = [0.], [], []
        clock = lambda: now[0]
        class Folder:
            def __truediv__(self, key):
                from types import SimpleNamespace
                return SimpleNamespace(is_dir=lambda: now[0] >= (3 if key == 'ready' else 1 if case=='stop-first' else 20 if case=='expiry' else 8))
        class Channel:
            def __init__(self, payload):
                self.data, self.closed = payload, False
                made.append(self)
            def recv(self, n):
                return self.data.pop(0)
            def close(self):
                self.closed = True
        def open_one(events, deadline):
            calls.append((clock(), events))
            assert clock() >= 3 and deadline == clock()+2
            if case == 'refused':
                raise ConnectionRefusedError
            if not events:
                if case == 'garbage':
                    return Channel([b'oo??'])
                return Channel([frame(b'emulator-5554\tdevice\n')] + ([frame(b'emulator-5554\toffline\n')] if case=='offline' else [b''] if case=='eof' else []))
            return Channel([] if case=='no-guest' else [start(b'20')] + ([b''] if case=='event-eof' else []))
        def tick(watch, *args):
            now[0] += 0.5
            return ([c for c in watch if c.data], [], [])
        subscribe, select.select = open_one, tick
        out = []
        def write(data):
            out.append(data)
            return len(data)
        observe(Folder(), 10, write)
        assert all(c.closed for c in made)
        assert [k for _,k in calls] == ([] if case=='stop-first' else [0] if case in ('garbage','refused') else [0,1])
        assert out[-1].startswith(b'end\t') and int(out[-1].split()[3]) == int(case!='normal'), (case,out)
        assert int(out[-1].split()[2]) == int(case!='expiry')
        if case=='eof':
            assert any(row.startswith(b'unknown\t') and row.endswith(b'\t22\n') for row in out)
        if case=='offline':
            assert any(row.startswith(b'transport\t') and row.endswith(b'\t2\n') for row in out)
`;

for (const group of ['lifecycle', 'bounds', 'inventory', 'transport', 'host', 'loop']) {
  test('browser device health — ' + group, () => {
    const r = spawnSync('python3', ['-I','-'], {input: extraction + '\n' + models + '\n' + group + '()\n', encoding:'utf8', timeout:10_000});
    assert.equal(r.status, 0, r.stderr);
  });
}

function local(t) {
  const cwd = mkdtempSync(join(tmpdir(),'device-health-'));
  t.after(() => rmSync(cwd, {recursive:true, force:true}));
  const path = name => join(cwd,name);
  const get = name => readFileSync(path(name),'utf8');
  function run(input, more = {}) {
    return spawnSync('bash', ['-eo','pipefail','-c',input], {cwd, timeout:3000,
      env:{ PATH:process.env.PATH, RUNNER_TEMP:cwd, GITHUB_OUTPUT:path('step'), ...more }, encoding:'utf8'});
  }
  return { path, get, run };
}

test('only the original PR 82 bot focus slots reach the launcher', t => {
  const {run} = local(t);
  const normal = {
    GITHUB_EVENT_NAME:'workflow_dispatch', GITHUB_RUN_ATTEMPT:'1', GITHUB_ACTOR:'github-actions[bot]',
    GITHUB_REPOSITORY:'Mymayankyadav/lemma-android', GITHUB_REF:'refs/heads/main',
    HEALTH_PR:'82', HEALTH_CHAIN:'p1.421', HEALTH_SHAPE:'both/both/none/none/true/0',
    HEALTH_TESTS:'BrowserEntryInstrumentation#linksPreservePersonalTabs,A37ProfilesInstrumentation,MiniKitInstrumentation,A35MiniV12Instrumentation',
  };
  // Only the real Bash condition and output creation. Replace the single observer invocation.
  const guard = launcher.slice(launcher.indexOf('emulator_pid=$!'), launcher.indexOf('  nohup timeout'));
  const output = patch => {
    const r = run(': &\n' + guard + '  echo enabled\nfi', {...normal,...patch});
    assert.equal(r.status, 0, r.stderr);
    return r.stdout.trim();
  };
  for (const n of [1,2,3]) assert.equal(output({HEALTH_CHAIN:'p'+n+'.421'}), 'enabled');
  for (const patch of [
    {GITHUB_EVENT_NAME:'push'}, {GITHUB_RUN_ATTEMPT:'2'}, {GITHUB_REF:'refs/heads/other'},
    {GITHUB_REPOSITORY:'other/android'}, {GITHUB_ACTOR:'someone'}, {HEALTH_PR:'83'},
    {HEALTH_TESTS:''}, {HEALTH_TESTS:'MiniKitInstrumentation'}, {HEALTH_CHAIN:'p2.421.x'},
    {HEALTH_CHAIN:'p4.421'}, {HEALTH_CHAIN:'p2.0'}, {HEALTH_CHAIN:'1 again'}, {HEALTH_CHAIN:''},
    {HEALTH_SHAPE:'both/both/all/none/true/0'}, {HEALTH_SHAPE:'both/both/none/siteaccess/true/0'},
    {HEALTH_SHAPE:'both/both/none/none/false/0'}, {HEALTH_SHAPE:'both/both/none/none/true/1'},
    {HEALTH_SHAPE:'phone/night/none/none/true/0'}, {RUNNER_TEMP:'/proc/no-such-folder'},
  ]) assert.equal(output(patch),'',JSON.stringify(patch));
});

test('the original runner, fallback and capture exit are independent of observer failure', t => {
  const {path,run} = local(t);
  for (const part of [launcher, tests, collect]) {
    const r = spawnSync('bash', ['-n'], {input:part, encoding:'utf8'});
    assert.equal(r.status, 0, r.stderr);
  }
  assert.ok(launcher.includes('nohup timeout --kill-after=1s 3900s python3 -I -'));
  assert.doesNotMatch(observer, /subprocess|os\.system|start-server|kill-server|reconnect\(|force-stop/);
  assert.ok(tests.indexOf('logcat_pid=$!') < tests.indexOf('$DEVICE_HEALTH/ready'));
  assert.ok(tests.indexOf('$DEVICE_HEALTH/ready') < tests.indexOf('connectedCanaryDebugAndroidTest'));
  assert.match(tests,/connectedCanaryDebugAndroidTest \|\| suite_status=\$\?\n\s+status=\$suite_status/);
  assert.match(tests,/exit "\$status"\s*$/);
  assert.ok(collect.indexOf('12s "$adb"') < collect.indexOf('PYSNAPSHOT'));
  assert.ok(collect.includes('> build/instrument/logcat-tail.txt 2>&1 || true'));
  const trap = tests.slice(tests.indexOf('logcat_pid=\n'), tests.indexOf('# An empty selector'));
  assert.doesNotMatch(trap, /\bwait\b/);
  mkdirSync(path('build/instrument'),{recursive:true});
  writeFileSync(path('invalid'), 'not a directory');
  for (const rc of [0,1,23,130,143]) {
    const r = run('root=$PWD\n'+trap+(rc===130?'kill -INT $$':rc===143?'kill -TERM $$':'exit '+rc), {DEVICE_HEALTH:path('invalid')});
    assert.equal(r.status, rc, r.stderr);
  }
});

test('collector is bounded, refuses links and unrecognised records, and never overwrites', t => {
  const {run,path,get} = local(t);
  const location = 'build/instrument/device-health.tsv';
  const name = 'evidence/health';
  const capture = () => {
    const r = run(snapshot, {DEVICE_HEALTH:path('evidence')});
    assert.equal(r.status,0,r.stderr);
    assert.equal(r.stdout,'');
  };
  assert.ok(snapshot.startsWith('# A missing'));
  mkdirSync(path('evidence'));
  mkdirSync(path('build/instrument'),{recursive:true});
  capture();
  for (const bad of ['not-a-channel\t1\t1\n','guest\t1\tprivate\n','process\t0\t2\n'.repeat(513)]) {
    writeFileSync(path(name),bad);
    capture();
    assert.ok(!existsSync(path(location)));
  }
  const allowed = 'version\t0\t1\ntransport\t42\t2\nend\t43\t1\t1\t0\n';
  writeFileSync(path('keep'),allowed);
  rmSync(path(name)); symlinkSync(path('keep'),path(name));
  capture(); assert.ok(!existsSync(path(location)));
  rmSync(path(name)); writeFileSync(path(name),allowed);
  symlinkSync(path('keep'),path(location));
  capture(); assert.equal(get('keep'), allowed);
  rmSync(path(location)); capture();
  assert.equal(get(location),allowed);
  writeFileSync(path(name),'version\t0\t1\n');
  capture(); assert.equal(get(location),allowed);
  rmSync(path('build/instrument'),{recursive:true});
  symlinkSync(path('evidence'),path('build/instrument'));
  capture(); assert.ok(!existsSync(path('evidence/device-health.tsv')));
});

test('the fingerprint watcher gets the emulator time as one value', () => {
  const lines = tests.split('\n').filter(l => l.trim().startsWith('since='));
  assert.equal(lines.length, 1);
  const root = mkdtempSync(join(tmpdir(), 'since-'));
  try {
    // adb joins its arguments with spaces and the device's shell splits them again.
    writeFileSync(join(root, 'adb'), '#!/bin/sh\n[ "$1 $2 $3" = "-s emulator-5554 shell" ] || exit 9\nshift 3\nexec sh -c "$*"\n', { mode: 0o755 });
    const run = spawnSync('bash', ['-c', `set -euo pipefail\nadb=${join(root, 'adb')}\n${lines[0].trim()}\nprintf %s "$since"`], { encoding: 'utf8' });
    assert.equal(run.status, 0, run.stderr);
    assert.match(run.stdout, /^\d\d-\d\d \d\d:\d\d:\d\d\.000$/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
