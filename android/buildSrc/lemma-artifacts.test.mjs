import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir, mkdtemp, readFile, readdir, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {basename, dirname, join} from 'node:path';
import {test} from 'node:test';
import {gzipSync} from 'node:zlib';
import {coversPinnedRelease, decodeAttestationBundle, prepareArtifacts, readLock} from './lemma-artifacts.mjs';

const digest = data => createHash('sha256').update(data).digest('hex');
const revision = 'a'.repeat(40);
const releaseTag = 'web-2026.12.05.2';

function archive(files) {
    const entries = Object.entries(files).flatMap(([name, text]) => {
        const data = Buffer.from(text);
        const header = Buffer.alloc(512);
        const octal = (number, width) => number.toString(8).padStart(width - 1, '0') + '\0';
        header.write(name, 0);
        header.write(octal(0o644, 8), 100);
        header.write(octal(data.length, 12), 124);
        header.fill(32, 148, 156);
        header.write('0', 156);
        header.write('ustar\0' + '00', 257);
        header.write(octal(header.reduce((sum, byte) => sum + byte, 0), 7), 148);
        return [header, data, Buffer.alloc((512 - data.length % 512) % 512)];
    });
    return gzipSync(Buffer.concat([...entries, Buffer.alloc(1024)]));
}

async function fixture(t, {extraWebFiles = {}, recordHashes = {}} = {}) {
    const directory = await mkdtemp(join(tmpdir(), 'lemma-artifact-test-'));
    t.after(() => rm(directory, {recursive: true, force: true}));
    const capacitorAssets = join(directory, 'capacitor');
    const output = join(directory, 'output');
    for (const name of ['capacitor.config.json', 'capacitor.plugins.json', 'public/cordova.js', 'public/cordova_plugins.js', 'public/unverified.js']) {
        const file = join(capacitorAssets, name);
        await mkdir(dirname(file), {recursive: true});
        await writeFile(file, name);
    }
    const files = {
        'lemma-web.tar.gz': archive({'lemma/index.html': '<title>Fixture</title>',
            'lemma/assets/start.js': 'export {};', 'lemma/screenshots/store.png': 'store', ...extraWebFiles}),
        'contracts.tar.gz': archive({'contracts/manifest.json': '{}', 'contracts/v1/fixture.json': '[]'}),
        'LemmaTokens.kt': Buffer.from('object LemmaTokens {}'),
    };
    const sha256 = Object.fromEntries(Object.entries(files).map(([name, data]) => [name, digest(data)]));
    files['provenance.json'] = Buffer.from(JSON.stringify({schemaVersion: 1, kind: 'lemma-local-build', source: {revision},
        artifacts: Object.fromEntries(Object.entries({...sha256, ...recordHashes}).map(([name, hash]) => [name, {sha256: hash}]))}));
    sha256['provenance.json'] = digest(files['provenance.json']);
    const release = {tag: releaseTag, bridgeVersion: 2, sha256};
    const lock = readLock(JSON.stringify({schemaVersion: 1, sourceRevision: revision, release}));
    const verified = [];
    return {
        lock, output, capacitorAssets, verified,
        async fetch(url, path) {
            const name = basename(path);
            assert.equal(url.href, `https://github.com/Mymayankyadav/lemma/releases/download/${releaseTag}/${name}`);
            await writeFile(path, files[name]);
        },
        async verify(path, hashes) {
            assert.equal(basename(path), 'provenance.json');
            assert.deepEqual(hashes, Object.fromEntries(Object.entries(files).map(([name, data]) => [name, digest(data)])));
            verified.push(basename(path));
        },
    };
}

test('a wrong pinned SHA-256 fails before any verification or output', async t => {
    const input = await fixture(t);
    input.lock.release.sha256['LemmaTokens.kt'] = 'b'.repeat(64);
    await assert.rejects(prepareArtifacts(input), /SHA-256 mismatch for LemmaTokens.kt/);
    assert.deepEqual(input.verified, []);
    assert.deepEqual(await readdir(dirname(input.output)), ['capacitor']);
});

test('a failed attestation fails before publishing any assets', async t => {
    const input = await fixture(t);
    const verify = async (...args) => {
        await input.verify(...args);
        throw new Error('untrusted signer');
    };
    await assert.rejects(prepareArtifacts({...input, verify}), /Provenance verification failed.*untrusted signer/);
    assert.deepEqual(await readdir(dirname(input.output)), ['capacitor']);
});

test('a signed record must match the pinned checkout and hashes', async t => {
    const wrongRevision = await fixture(t);
    wrongRevision.lock.sourceRevision = 'b'.repeat(40);
    await assert.rejects(prepareArtifacts(wrongRevision), /Build record does not describe the pinned Core source revision/);
    assert.deepEqual(wrongRevision.verified, ['provenance.json']);
    assert.deepEqual(await readdir(dirname(wrongRevision.output)), ['capacitor']);

    const wrongHash = await fixture(t, {recordHashes: {'contracts.tar.gz': '0'.repeat(64)}});
    await assert.rejects(prepareArtifacts(wrongHash), /Build record does not describe the pinned artifact hashes/);
    assert.deepEqual(wrongHash.verified, ['provenance.json']);
    assert.deepEqual(await readdir(dirname(wrongHash.output)), ['capacitor']);
});

test('one verified SLSA statement must cover all four named release assets', async t => {
    const {lock} = await fixture(t);
    const {sha256} = lock.release;
    const attestation = fields => ({verificationResult: {statement: {subject: fields}}});
    const subjects = Object.entries(sha256).map(([name, digest]) => ({name, digest: {sha256: digest}}));
    assert.equal(coversPinnedRelease([attestation(subjects)], sha256), true);
    assert.equal(coversPinnedRelease([attestation(subjects.slice(0, 3)), attestation(subjects.slice(3))], sha256), false);
    subjects[0].digest.sha256 = 'b'.repeat(64);
    assert.equal(coversPinnedRelease([attestation(subjects)], sha256), false);
});

test('a verified release provides the Capacitor start page, bridge requirement, contracts and tokens', async t => {
    const input = await fixture(t);
    await prepareArtifacts(input);
    assert.deepEqual(input.verified, ['provenance.json']);
    const read = relative => readFile(join(input.output, relative), 'utf8');
    assert.equal(await read('assets/public/index.html'), await read('assets/public/lemma/index.html'));
    assert.equal(await read('assets/public/lemma/assets/start.js'), 'export {};');
    assert.match(await read('assets/public/lemma-bridge-requirement.js'), /value: 2/);
    assert.deepEqual(await readdir(join(input.output, 'assets/public/lemma')), ['assets', 'index.html']);
    assert.equal(await read('assets/capacitor.config.json'), 'capacitor.config.json');
    await assert.rejects(read('assets/public/unverified.js'), {code: 'ENOENT'});
    assert.equal(await read('contracts/v1/fixture.json'), '[]');
    assert.equal(await read('LemmaTokens.kt'), 'object LemmaTokens {}');
});

test('a traversal entry fails even after digest and provenance checks', async t => {
    const input = await fixture(t, {extraWebFiles: {'lemma/../outside.txt': 'outside'}});
    await assert.rejects(prepareArtifacts(input), /Invalid regular file in lemma archive/);
    assert.deepEqual(input.verified, ['provenance.json']);
    assert.deepEqual(await readdir(dirname(input.output)), ['capacitor']);
});

test('a partially pinned release cannot fall back to a source build', async t => {
    const {lock} = await fixture(t);
    delete lock.release.sha256['contracts.tar.gz'];
    assert.throws(() => readLock(JSON.stringify(lock)), /Invalid release/);
});

test('the GitHub bundle transport decodes raw Snappy literals and overlapping copies', () => {
    const literal = Buffer.from('a'.repeat(61));
    const encoded = Buffer.concat([Buffer.from([79, 240, 60]), literal,
        Buffer.from([13, 1, 26, 1, 0, 15, 1, 0, 0, 0])]);
    assert.equal(decodeAttestationBundle(encoded), 'a'.repeat(79));
    assert.throws(() => decodeAttestationBundle(encoded.subarray(0, -1)), /Truncated Snappy block/);
    assert.throws(() => decodeAttestationBundle(Buffer.from([4, 1, 0])), /Invalid Snappy copy/);
    assert.throws(() => decodeAttestationBundle(Buffer.from([128, 128, 128, 4])), /decompression limit/);
});
