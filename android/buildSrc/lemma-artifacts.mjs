import {execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {createReadStream, existsSync} from 'node:fs';
import {copyFile, mkdir, mkdtemp, readFile, rename, rm, stat, writeFile} from 'node:fs/promises';
import {dirname, join, resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {gunzipSync} from 'node:zlib';

const repository = 'Mymayankyadav/lemma';
const signerIdentity = `https://github.com/${repository}/.github/workflows/publish-artifacts.yml@refs/heads/main`;
const artifactNames = ['lemma-web.tar.gz', 'contracts.tar.gz', 'LemmaTokens.kt'];
const provenanceName = 'provenance.json';
const releaseAssetNames = [...artifactNames, provenanceName];
const maxArtifactBytes = 512 * 1024 * 1024;
const maxBundleBytes = 4 * 1024 * 1024;
const revisionPattern = /^[a-f0-9]{40}$/;
const sha256Pattern = /^[a-f0-9]{64}$/;
const tarBlockSize = 512;

const hasKeys = (value, keys) => value && typeof value === 'object' && !Array.isArray(value) &&
    Object.keys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key));

export function readLock(text) {
    const lock = JSON.parse(text);
    if (!hasKeys(lock, ['schemaVersion', 'sourceRevision', 'release']) || lock.schemaVersion !== 1 ||
        typeof lock.sourceRevision !== 'string' || !revisionPattern.test(lock.sourceRevision)) {
        throw new Error('Invalid artifacts.lock schema or source revision');
    }
    const release = lock.release;
    if (release === null) return lock;
    if (!hasKeys(release, ['tag', 'bridgeVersion', 'sha256']) || typeof release.tag !== 'string' ||
        !/^web-\d{4}\.\d{2}\.\d{2}(?:\.(?:[2-9]|[1-9]\d+))?$/.test(release.tag) ||
        !Number.isSafeInteger(release.bridgeVersion) || release.bridgeVersion < 1 ||
        !hasKeys(release.sha256, releaseAssetNames) ||
        releaseAssetNames.some(name => typeof release.sha256[name] !== 'string' || !sha256Pattern.test(release.sha256[name]))) {
        throw new Error('Invalid release tag, bridgeVersion, or asset hashes in artifacts.lock');
    }
    return lock;
}

function download(url, destination, limit, extraArgs = []) {
    if (url.protocol !== 'https:' || url.username || url.password) throw new Error('Expected a public HTTPS download');
    try {
        execFileSync('curl', ['--disable', '--fail', '--silent', '--show-error', '--location', '--max-redirs', '5',
            '--proto', '=https', '--proto-redir', '=https', '--retry', '3', '--max-time', '180', '--max-filesize', String(limit),
            ...extraArgs, '--output', destination, '--', url.href], {stdio: ['ignore', 'ignore', 'pipe']});
    } catch (error) {
        // GitHub supplies expiring URLs for attestation bundles. Keep the signed URL out of diagnostics.
        const details = error.code === 'ENOENT' ? 'curl is required' : `curl exited with ${error.status ?? error.code}`;
        throw new Error(`Download failed from ${url.origin} (${details})`);
    }
}

// GitHub's bundle_url points to a raw Snappy block, as decoded by the GitHub CLI's attestation client.
export function decodeAttestationBundle(compressed) {
    let input = 0;
    let length = 0;
    for (let shift = 0; ; shift += 7) {
        if (shift > 28 || input >= compressed.length) throw new Error('Invalid Snappy length');
        const byte = compressed[input++];
        length += (byte & 127) * 2 ** shift;
        if (byte < 128) break;
    }
    if (length > maxBundleBytes) throw new Error('Attestation bundle exceeds the decompression limit');

    const output = Buffer.alloc(length);
    let written = 0;
    const read = bytes => {
        if (input + bytes > compressed.length) throw new Error('Truncated Snappy block');
        const value = compressed.readUIntLE(input, bytes);
        input += bytes;
        return value;
    };
    while (written < length) {
        const tag = read(1);
        const type = tag & 3;
        if (type === 0) {
            const field = tag >> 2;
            const size = 1 + (field < 60 ? field : read(field - 59));
            if (input + size > compressed.length || written + size > length) throw new Error('Invalid Snappy literal');
            compressed.copy(output, written, input, input + size);
            input += size;
            written += size;
        } else {
            const size = type === 1 ? 4 + ((tag >> 2) & 7) : 1 + (tag >> 2);
            const offset = type === 1 ? ((tag & 224) << 3) + read(1) : read(type === 2 ? 2 : 4);
            if (offset < 1 || offset > written || written + size > length) throw new Error('Invalid Snappy copy');
            for (let end = written + size; written < end; written++) output[written] = output[written - offset];
        }
    }
    if (input !== compressed.length) throw new Error('Trailing data in Snappy block');
    return output.toString('utf8');
}

export function coversPinnedRelease(verifiedAttestations, hashes) {
    return Array.isArray(verifiedAttestations) && verifiedAttestations.some(attestation => {
        const subjects = attestation?.verificationResult?.statement?.subject;
        return Array.isArray(subjects) && releaseAssetNames.every(name =>
            subjects.some(subject => subject?.name === name && subject.digest?.sha256 === hashes[name]));
    });
}

// A release's signed record never changes, so the record of the pinned release is kept beside the lock and builds do not
// ask GitHub's API for it. Its place in the repository earns no trust: it passes the same check as a downloaded one.
export function savedRecord(lockFile, release) {
    const path = release && join(dirname(lockFile), 'attestations', `${release.tag}.jsonl`);
    return path && existsSync(path) ? path : null;
}

function verifyBundle(path, bundleFile, hashes) {
    const verified = execFileSync('gh', ['attestation', 'verify', path, '--bundle', bundleFile, '--hostname', 'github.com',
        '--repo', repository, '--cert-identity', signerIdentity, '--source-ref', 'refs/heads/main',
        '--deny-self-hosted-runners', '--predicate-type', 'https://slsa.dev/provenance/v1', '--format', 'json'],
    {stdio: ['ignore', 'pipe', 'pipe'], encoding: 'utf8', maxBuffer: maxBundleBytes, timeout: 180_000});
    if (!coversPinnedRelease(JSON.parse(verified), hashes)) {
        throw new Error('No verified SLSA statement covers every pinned release asset');
    }
}

const verifyFailure = error => new Error(error.code === 'ENOENT'
    ? 'GitHub CLI with gh attestation verify is required' : String(error.stderr ?? '').trim() || error.message);

export async function verifyProvenance(path, hashes, directory, saved = null) {
    if (saved) {
        try {
            return verifyBundle(path, saved, hashes);
        } catch (error) {
            throw verifyFailure(error);
        }
    }
    const url = new URL(`https://api.github.com/repos/${repository}/attestations/sha256:${hashes[provenanceName]}`);
    url.search = 'predicate_type=provenance&per_page=100';
    const responseFile = join(directory, 'attestations.json');
    const headersFile = join(directory, 'attestations.headers');
    const bundleFile = join(directory, 'attestations.jsonl');
    const objectFile = join(directory, 'attestation.json');
    let page = url;
    const seen = new Set();
    while (page && !seen.has(page.href)) {
        seen.add(page.href);
        download(page, responseFile, maxBundleBytes, ['--header', 'Accept: application/vnd.github+json',
            '--dump-header', headersFile]);
        const {attestations} = JSON.parse(await readFile(responseFile, 'utf8'));
        if (!Array.isArray(attestations)) throw new Error('Invalid GitHub attestations response');
        if (attestations.length) {
            const bundles = [];
            for (const entry of attestations) {
                if (entry.bundle) {
                    bundles.push(JSON.stringify(entry.bundle));
                } else if (entry.bundle_url) {
                    download(new URL(entry.bundle_url), objectFile, maxBundleBytes);
                    bundles.push(JSON.stringify(JSON.parse(decodeAttestationBundle(await readFile(objectFile)))));
                } else {
                    throw new Error('GitHub returned no attestation bundle or bundle URL');
                }
            }
            await writeFile(bundleFile, bundles.join('\n') + '\n');
            try {
                verifyBundle(path, bundleFile, hashes);
                return;
            } catch (error) {
                const next = (await readFile(headersFile, 'utf8')).match(/^link:.*?<([^>]+)>;\s*rel="next"/im);
                const cursor = error.code !== 'ENOENT' && next && new URL(next[1]).searchParams.get('after');
                if (!cursor) throw verifyFailure(error);
                page = new URL(url);
                page.searchParams.set('after', cursor);
                continue;
            }
        }
        break;
    }
    throw new Error('No matching GitHub build provenance attestation');
}

async function hash(path) {
    const digest = createHash('sha256');
    for await (const data of createReadStream(path)) digest.update(data);
    return digest.digest('hex');
}

function tarText(header, offset, length) {
    return header.subarray(offset, offset + length).toString('latin1').split('\0', 1)[0];
}

function tarNumber(header, offset, length) {
    const value = tarText(header, offset, length).trim();
    if (!/^[0-7]+$/.test(value)) throw new Error('Invalid tar number');
    return Number.parseInt(value, 8);
}

async function unpack(path, directory, root) {
    const tar = gunzipSync(await readFile(path), {maxOutputLength: maxArtifactBytes});
    const trailer = tar.length - 2 * tarBlockSize;
    if (trailer < tarBlockSize || tar.length % tarBlockSize || tar.subarray(trailer).some(byte => byte !== 0)) {
        throw new Error('Invalid tar trailer');
    }
    let offset = 0;
    while (offset < trailer) {
        const header = tar.subarray(offset, offset + tarBlockSize);
        const prefix = tarText(header, 345, 155);
        const name = [prefix, tarText(header, 0, 100)].filter(Boolean).join('/');
        const checksum = header.reduce((sum, byte, index) => sum + (index >= 148 && index < 156 ? 32 : byte), 0);
        if (tarText(header, 257, 6) !== 'ustar' || header[156] !== 48 ||
            tarNumber(header, 148, 8) !== checksum || !name.startsWith(`${root}/`) ||
            /[^\x20-\x7e]|[\\:*?"<>|]/.test(name) || name.split('/').some(part => !part || part === '.git' || /[. ]$/.test(part))) {
            throw new Error(`Invalid regular file in ${root} archive`);
        }
        const size = tarNumber(header, 124, 12);
        const start = offset + tarBlockSize;
        offset = start + Math.ceil(size / tarBlockSize) * tarBlockSize;
        if (offset > trailer) throw new Error('Truncated tar entry');
        const destination = join(directory, name);
        await mkdir(dirname(destination), {recursive: true});
        await writeFile(destination, tar.subarray(start, start + size), {flag: 'wx'});
    }
}

export async function prepareArtifacts({lock, output, capacitorAssets, saved = null, fetch = download, verify = verifyProvenance}) {
    const {release, sourceRevision} = lock;
    if (!release) throw new Error('artifacts.lock is awaiting the first attested web release from OS-L2w');
    const parent = dirname(output);
    await mkdir(parent, {recursive: true});
    const temporary = await mkdtemp(join(parent, '.lemma-artifacts-'));
    const staged = join(temporary, 'verified');
    try {
        for (const name of releaseAssetNames) {
            const path = join(temporary, name);
            const url = new URL(`https://github.com/${repository}/releases/download/${release.tag}/${name}`);
            const limit = name === provenanceName ? maxBundleBytes : maxArtifactBytes;
            await fetch(url, path, limit);
            const size = (await stat(path)).size;
            if (!size || size > limit || await hash(path) !== release.sha256[name]) {
                throw new Error(`SHA-256 mismatch for ${name} in ${release.tag}`);
            }
        }
        const recordPath = join(temporary, provenanceName);
        try {
            await verify(recordPath, release.sha256, temporary, saved);
            // A manual OS-L2w run can check out an older commit than the workflow invocation.
            const record = JSON.parse(await readFile(recordPath, 'utf8'));
            if (record?.schemaVersion !== 1 || record.kind !== 'lemma-local-build' || record.source?.revision !== sourceRevision) {
                throw new Error('Build record does not describe the pinned Core source revision');
            }
            if (!hasKeys(record.artifacts, artifactNames) ||
                artifactNames.some(name => record.artifacts[name]?.sha256 !== release.sha256[name])) {
                throw new Error('Build record does not describe the pinned artifact hashes');
            }
        } catch (error) {
            throw new Error(`Provenance verification failed for ${release.tag}: ${error.message}`, {cause: error});
        }

        const assets = join(staged, 'assets');
        const web = join(assets, 'public');
        await unpack(join(temporary, 'lemma-web.tar.gz'), web, 'lemma');
        await unpack(join(temporary, 'contracts.tar.gz'), staged, 'contracts');
        const startPage = join(web, 'lemma', 'index.html');
        if (!(await stat(startPage)).size || !(await stat(join(staged, 'contracts', 'manifest.json'))).size) {
            throw new Error('The verified release is missing the web start page or contracts manifest');
        }
        await copyFile(startPage, join(web, 'index.html'));
        // Retain the existing Android packaging exclusion for Play listing screenshots.
        await rm(join(web, 'lemma', 'screenshots'), {recursive: true, force: true});
        await copyFile(join(temporary, 'LemmaTokens.kt'), join(staged, 'LemmaTokens.kt'));
        for (const name of ['capacitor.config.json', 'capacitor.plugins.json', 'public/cordova.js', 'public/cordova_plugins.js']) {
            await copyFile(join(capacitorAssets, name), join(assets, name));
        }
        const bridgeConfig = `Object.defineProperty(window, "LemmaRequiredBridgeVersion", { value: ${release.bridgeVersion} });\n`;
        await writeFile(join(web, 'lemma-bridge-requirement.js'), bridgeConfig);
        await rm(output, {recursive: true, force: true});
        await rename(staged, output);
        console.log(`Verified ${release.tag} from ${sourceRevision}`);
    } finally {
        await rm(temporary, {recursive: true, force: true});
    }
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
    const [file, output, capacitorAssets] = process.argv.slice(2);
    try {
        const lock = readLock(await readFile(file, 'utf8'));
        await prepareArtifacts({lock, output, capacitorAssets, saved: savedRecord(file, lock.release)});
    } catch (error) {
        console.error(`Lemma artifacts: ${error.message}`);
        process.exitCode = 1;
    }
}
