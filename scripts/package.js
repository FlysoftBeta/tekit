'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const root = path.join(__dirname, '..');
const bootRelease = path.join(root, 'boot', 'release');
const apk = path.join(root, 'android', 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk');
const metadata = path.join(root, 'data', 'server', 'apps', 'app.tekit', 'metadata.json');
const outputDir = path.join(root, 'release');
const archive = path.join(outputDir, 'tekit.tar.zst');
const staging = path.join(outputDir, '.staging');
const payload = path.join(staging, 'tekit');

for (const entry of ['server/index.cjs', 'network/index.cjs', 'installer/index.cjs']) {
    if (!fs.existsSync(path.join(bootRelease, entry))) {
        throw new Error(`boot release is incomplete: missing ${entry}; run: node build.js boot`);
    }
}
if (!fs.existsSync(path.join(bootRelease, 'chunks'))) {
    throw new Error('boot release is incomplete: missing chunks; run: node build.js boot');
}
if (!fs.existsSync(apk)) {
    throw new Error(`APK is missing: ${apk}; run: node build.js android`);
}

fs.rmSync(staging, { recursive: true, force: true });
fs.mkdirSync(path.join(payload, 'boot'), { recursive: true });
fs.mkdirSync(path.join(payload, 'apk'), { recursive: true });

for (const entry of ['server', 'network', 'installer', 'chunks']) {
    fs.cpSync(path.join(bootRelease, entry), path.join(payload, 'boot', entry), { recursive: true });
}
fs.copyFileSync(path.join(root, 'boot', 'README.md'), path.join(payload, 'boot', 'README.md'));
fs.copyFileSync(apk, path.join(payload, 'apk', 'tekit.apk'));
if (fs.existsSync(metadata)) {
    fs.copyFileSync(metadata, path.join(payload, 'apk', 'metadata.json'));
}
fs.copyFileSync(path.join(root, 'docs', 'server.md'), path.join(payload, 'README-server.md'));
fs.copyFileSync(path.join(root, 'docs', 'bootstrap.md'), path.join(payload, 'README-bootstrap.md'));

fs.writeFileSync(
    path.join(payload, 'package.json'),
    `${JSON.stringify({
        name: 'tekit',
        private: true,
        version: '0.1.0',
        engines: { node: '>=18' },
        scripts: {
            server: 'node boot/server/index.cjs',
            network: 'node boot/network/index.cjs',
            installer: 'node boot/installer/index.cjs',
        },
    }, null, 2)}\n`,
);
fs.writeFileSync(
    path.join(payload, 'README.md'),
    `# tekit release

\`\`\`
boot/      server, network, installer bundles
apk/       tekit APK 与 server 的 metadata.json
\`\`\`

部署时把本目录放在部署根，运行时数据放在同级的 \`data/\`：

\`\`\`
<deploy>/
  boot/
  apk/
  data/
    config/server.json
    config/network.json
    config/installer.json
    server/apps/app.tekit/metadata.json
    server/apps/app.tekit/1.apk
\`\`\`

把 \`apk/tekit.apk\` 与 \`apk/metadata.json\` 放进 \`data/server/apps/app.tekit/\`（APK 重命名为版本号，如 \`1.apk\`）。

\`\`\`bash
cd <deploy>
node boot/server/index.cjs
node boot/network/index.cjs
node boot/installer/index.cjs
\`\`\`
`,
);

fs.rmSync(archive, { force: true });
const result = spawnSync('tar', ['--zstd', '-cf', archive, '-C', staging, 'tekit'], {
    cwd: root,
    stdio: 'inherit',
});
if (result.error) throw result.error;
if (result.status !== 0) throw new Error(`tar exited with ${result.status}`);
fs.rmSync(staging, { recursive: true, force: true });
console.log(`release package: ${archive}`);
