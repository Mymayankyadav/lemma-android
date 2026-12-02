#!/usr/bin/env node
import {execFileSync} from 'node:child_process';
import {statSync} from 'node:fs';
import {join} from 'node:path';
import {forbiddenPermissions} from './forbidden-permissions.mjs';

const [apk] = process.argv.slice(2);
const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT;
if (process.argv.length !== 3 || !sdk) {
  console.error('Usage with ANDROID_HOME set: node android/scripts/check-community-apk.mjs <apk>');
  process.exit(2);
}

const maxBytes = 70 * 1024 * 1024;
const bytes = statSync(apk).size;
if (bytes > maxBytes) {
  console.error(`Community debug APK exceeds size budget: ${bytes} bytes (maximum ${maxBytes})`);
  process.exit(1);
}

const aapt = join(sdk, 'build-tools', '36.0.0', 'aapt');
const manifest = execFileSync(aapt, ['dump', 'permissions', apk], {encoding: 'utf8'});
const permissions = [...manifest.matchAll(/^uses-permission(?:-sdk-\d+)?: name='([^']+)'/gm)]
  .map(([, name]) => name).sort();
if (!permissions.includes('android.permission.INTERNET')) {
  console.error('Could not verify the packaged permission list: missing android.permission.INTERNET');
  process.exit(1);
}

const violations = permissions.filter(permission => forbiddenPermissions.has(permission));
if (violations.length) {
  console.error(`Forbidden permissions in community debug APK: ${violations.join(', ')}`);
  process.exit(1);
}

console.log(JSON.stringify({bytes, maxBytes, permissions}, null, 2));
