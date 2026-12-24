import {existsSync} from 'node:fs';
import {join} from 'node:path';

/** The SDK's own adb, as in phone-walk.mjs. A runner's PATH does not have to contain platform-tools. */
export function adbPath(env = process.env) {
  return [env.ANDROID_HOME, env.ANDROID_SDK_ROOT].filter(Boolean)
    .map(sdk => join(sdk, 'platform-tools', 'adb')).find(path => existsSync(path)) ?? 'adb';
}

/** Why a call failed, for example "spawnSync adb ENOENT". It never repeats the arguments or the device's output. */
export function adbFailure(call) {
  return call.error?.message ?? `adb ended with ${call.signal ?? call.status}`;
}
