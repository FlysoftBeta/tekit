'use strict';

const { spawnSync } = require('node:child_process');
const path = require('node:path');

const root = path.join(__dirname, '..');
const generate = spawnSync(process.execPath, [path.join(__dirname, 'generate-cert.js')], {
    cwd: root,
    stdio: 'inherit',
});
if (generate.error) throw generate.error;
if (generate.status !== 0) process.exit(generate.status ?? 1);

for (const project of ['catalog', 'network', 'installer']) {
    const result = spawnSync(process.execPath, ['--test'], {
        cwd: path.join(root, project),
        stdio: 'inherit',
    });
    if (result.error) throw result.error;
    if (result.status !== 0) process.exit(result.status ?? 1);
}
