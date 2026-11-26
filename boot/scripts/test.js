'use strict';

const { spawnSync } = require('node:child_process');
const path = require('node:path');

const root = path.join(__dirname, '..');

function generate(script) {
    const result = spawnSync(process.execPath, [path.join(__dirname, script)], {
        cwd: root,
        stdio: 'inherit',
    });
    if (result.error) throw result.error;
    if (result.status !== 0) process.exit(result.status ?? 1);
}

generate('generate-mocks.js');
generate('generate-cert.js');

for (const project of ['catalog', 'network', 'installer']) {
    const result = spawnSync(process.execPath, ['--test'], {
        cwd: path.join(root, project),
        stdio: 'inherit',
    });
    if (result.error) throw result.error;
    if (result.status !== 0) process.exit(result.status ?? 1);
}
