'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const root = path.join(__dirname, '..');
const release = path.join(root, 'release');
const archive = path.join(release, 'tekit-boot.tar.zst');
const staging = path.join(root, '.release-tar');

for (const entry of ['server/index.cjs', 'network/index.cjs', 'installer/index.cjs']) {
    if (!fs.existsSync(path.join(release, entry))) {
        throw new Error(`release is incomplete: missing ${entry}`);
    }
}

fs.rmSync(staging, { recursive: true, force: true });
fs.mkdirSync(staging, { recursive: true });
for (const entry of fs.readdirSync(release)) {
    if (entry === 'tekit-boot.tar.zst') continue;
    fs.cpSync(path.join(release, entry), path.join(staging, entry), { recursive: true });
}
fs.copyFileSync(path.join(root, 'README.md'), path.join(staging, 'README.md'));
fs.writeFileSync(
    path.join(staging, 'package.json'),
    `${JSON.stringify({
        name: 'tekit-boot',
        private: true,
        version: '0.1.0',
        engines: { node: '>=18' },
        scripts: {
            server: 'node server/index.cjs',
            network: 'node network/index.cjs',
            installer: 'node installer/index.cjs',
        },
    }, null, 2)}\n`,
);

fs.rmSync(archive, { force: true });
const result = spawnSync('tar', ['--zstd', '-cf', archive, '-C', staging, '.'], {
    cwd: root,
    stdio: 'inherit',
});
if (result.error) throw result.error;
if (result.status !== 0) throw new Error(`tar exited with ${result.status}`);
fs.rmSync(staging, { recursive: true, force: true });
console.log(`release package: ${archive}`);
