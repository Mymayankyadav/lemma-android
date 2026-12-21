// SPDX-License-Identifier: MPL-2.0
// Run 50493757020 exceeded the kernel trace capacity in both primary Profiles arms.
// Keep the exact same red PR, gate, test order, clock boundary and paired controls.
// The protected workflow requires this file to be newly added on the original main push.
import { plan } from './a37-draw.mjs';

if (process.argv.length !== 3 || process.argv[2] !== 'plan') throw new Error('Expected plan');
await plan();
