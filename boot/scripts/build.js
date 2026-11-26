'use strict';

const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');

const root = path.join(__dirname, '..');

function run(command, args) {
    const result = spawnSync(command, args, { cwd: root, stdio: 'inherit' });
    if (result.error) throw result.error;
    if (result.status !== 0) throw new Error(`${command} exited with ${result.status}`);
}

run(process.execPath, [path.join(root, 'scripts', 'generate-mocks.js')]);
run(process.execPath, [path.join(root, 'scripts', 'generate-cert.js')]);
run(process.execPath, [path.join(root, 'installer', 'scripts', 'build-uiautomator.js')]);
run(process.execPath, [path.join(root, 'node_modules', 'vite', 'bin', 'vite.js'), 'build']);

fs.copyFileSync(
    path.join(root, 'installer', 'uiautomator', 'out', 'tekit-uiautomator.jar'),
    path.join(root, 'release', 'installer', 'tekit-uiautomator.jar'),
);
