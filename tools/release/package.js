'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const root = path.join(__dirname, '..', '..');
const bootRelease = path.join(root, 'boot', 'release');
const apk = path.join(root, 'android', 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk');
const examples = [
    ['catalog.json', path.join(root, 'data', 'config.examples', 'catalog.json')],
    ['network.json', path.join(root, 'data', 'config.examples', 'network.json')],
    ['installer.json', path.join(root, 'data', 'config.examples', 'installer.json')],
];
const outputDir = path.join(root, 'develop', 'release', 'out');
const archive = path.join(outputDir, 'tekit.tar.zst');
const staging = path.join(outputDir, '.staging');
const payload = path.join(staging, 'tekit');

for (const entry of ['catalog/index.cjs', 'network/index.cjs', 'installer/index.cjs']) {
    if (!fs.existsSync(path.join(bootRelease, entry))) {
        throw new Error(`boot release is incomplete: missing ${entry}; run: node build.js boot`);
    }
}
if (!fs.existsSync(path.join(bootRelease, 'installer', 'tekit-uiautomator.jar'))) {
    throw new Error('boot release is incomplete: missing installer uiautomator helper; run: node build.js boot');
}
if (!fs.existsSync(path.join(bootRelease, 'chunks'))) {
    throw new Error('boot release is incomplete: missing chunks; run: node build.js boot');
}
if (!fs.existsSync(apk)) {
    throw new Error(`APK is missing: ${apk}; run: node build.js android`);
}
for (const [name, file] of examples) {
    if (!fs.existsSync(file)) {
        throw new Error(`config example is missing: ${file}`);
    }
}

fs.rmSync(staging, { recursive: true, force: true });
fs.mkdirSync(path.join(payload, 'boot'), { recursive: true });
fs.mkdirSync(path.join(payload, 'apk'), { recursive: true });
fs.mkdirSync(path.join(payload, 'data', 'config.examples'), { recursive: true });
fs.mkdirSync(path.join(payload, 'data', 'catalog', 'apps'), { recursive: true });

for (const entry of ['catalog', 'network', 'installer', 'chunks']) {
    fs.cpSync(path.join(bootRelease, entry), path.join(payload, 'boot', entry), { recursive: true });
}
fs.copyFileSync(path.join(root, 'boot', 'README.md'), path.join(payload, 'boot', 'README.md'));
fs.copyFileSync(apk, path.join(payload, 'apk', 'tekit.apk'));
for (const [name, file] of examples) {
    fs.copyFileSync(file, path.join(payload, 'data', 'config.examples', name));
}
fs.copyFileSync(path.join(root, 'docs', 'catalog.md'), path.join(payload, 'README-catalog.md'));
fs.copyFileSync(path.join(root, 'docs', 'bootstrap.md'), path.join(payload, 'README-bootstrap.md'));

fs.writeFileSync(
    path.join(payload, 'package.json'),
    `${JSON.stringify({
        name: 'tekit',
        private: true,
        version: '0.1.0',
        engines: { node: '>=18' },
        scripts: {
            catalog: 'node boot/catalog/index.cjs',
            network: 'node boot/network/index.cjs',
            installer: 'node boot/installer/index.cjs',
        },
    }, null, 2)}\n`,
);
fs.writeFileSync(
    path.join(payload, 'README.md'),
    `# tekit release

\`\`\`
boot/                  catalog, network, installer bundles
apk/tekit.apk          installer 使用的 tekit 版本
data/catalog/apps/     catalog 的第三方应用 APK
data/config.examples/  三个模块的配置示例
\`\`\`

部署时把本目录放在部署根：

\`\`\`text
<deploy>/
  boot/
  apk/tekit.apk
  data/
    config/catalog.json
    config/network.json
    config/installer.json
    config.examples/
    catalog/apps/
\`\`\`

解包：

\`\`\`bash
mkdir -p <deploy>
tar --zstd -xf tekit.tar.zst -C <deploy> --strip-components=1
\`\`\`

APK 已经在 \`apk/tekit.apk\`，不需要再复制。把 \`data/config.examples/*.json\`
复制为 \`data/config/*.json\` 并修改地址：

\`\`\`bash
mkdir -p data/config
cp data/config.examples/catalog.json data/config/catalog.json
cp data/config.examples/network.json data/config/network.json
cp data/config.examples/installer.json data/config/installer.json
\`\`\`

然后启动：

\`\`\`bash
cd <deploy>
node boot/catalog/index.cjs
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
