'use strict';

// Builds the host deployment package: boot bundles, config examples, the catalog data directory and
// the device update archive at data/installer/update.tar.zst. The device payload exists exactly once
// (no separate apk/ directory, no native binaries outside the update archive).

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { createTarZst } = require('./tar');

const root = path.join(__dirname, '..', '..');
const bootRelease = path.join(root, 'boot', 'release');
const examples = [
    ['catalog.json', path.join(root, 'data', 'config.examples', 'catalog.json')],
    ['network.json', path.join(root, 'data', 'config.examples', 'network.json')],
    ['installer.json', path.join(root, 'data', 'config.examples', 'installer.json')],
];
const outputDir = path.join(root, 'develop', 'release', 'out');
const updateArchive = path.join(outputDir, 'tekit-update.tar.zst');
const archive = path.join(outputDir, 'tekit.tar.zst');
const staging = path.join(outputDir, '.staging');
const checksums = path.join(outputDir, 'SHA256SUMS');
const payload = path.join(staging, 'tekit');

for (const entry of ['catalog/index.cjs', 'network/index.cjs', 'installer/index.cjs']) {
    if (!fs.existsSync(path.join(bootRelease, entry))) {
        throw new Error(`boot release is incomplete: missing ${entry}; run: node build.js boot`);
    }
}
if (!fs.existsSync(path.join(bootRelease, 'chunks'))) {
    throw new Error('boot release is incomplete: missing chunks; run: node build.js boot');
}
if (!fs.existsSync(updateArchive)) {
    throw new Error(`update package is missing: ${updateArchive}; run: node build.js update`);
}
if (fs.statSync(updateArchive).size === 0) {
    throw new Error(`update package is empty: ${updateArchive}`);
}
for (const [name, file] of examples) {
    if (!fs.existsSync(file)) {
        throw new Error(`config example is missing: ${file}`);
    }
}

fs.rmSync(staging, { recursive: true, force: true });
fs.mkdirSync(path.join(payload, 'boot'), { recursive: true });
fs.mkdirSync(path.join(payload, 'data', 'installer'), { recursive: true });
fs.mkdirSync(path.join(payload, 'data', 'config.examples'), { recursive: true });
fs.mkdirSync(path.join(payload, 'data', 'catalog', 'apps'), { recursive: true });

for (const entry of ['catalog', 'network', 'installer', 'chunks']) {
    fs.cpSync(path.join(bootRelease, entry), path.join(payload, 'boot', entry), { recursive: true });
}
fs.copyFileSync(path.join(root, 'boot', 'README.md'), path.join(payload, 'boot', 'README.md'));
fs.copyFileSync(updateArchive, path.join(payload, 'data', 'installer', 'update.tar.zst'));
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
boot/                           catalog, network, installer bundles
data/installer/update.tar.zst   设备更新包（tekit-update 格式，tekit/current/ 四个文件）
data/catalog/apps/              catalog 的第三方应用 APK
data/config.examples/           三个模块的配置示例
\`\`\`

部署时把本目录放在部署根：

\`\`\`text
<deploy>/
  boot/
  data/
    installer/update.tar.zst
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

installer 只读取 \`data/installer/update.tar.zst\`（与 release 里的
\`tekit-update.tar.zst\` 相同），不再从 APK 里取 tekrootd，也不需要单独放 APK。
把 \`data/config.examples/*.json\` 复制为 \`data/config/*.json\` 并修改地址：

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

设备已安装 tekit 时，App 的自更新直接使用 release 里的独立
\`tekit-update.tar.zst\`（与 host 包内嵌的是同一个文件）。
`,
);

fs.rmSync(archive, { force: true });
createTarZst(archive, staging, 'tekit');
fs.rmSync(staging, { recursive: true, force: true });
console.log(`release package: ${archive}`);

// The release assets are the two archives plus this file, in `sha256sum -c` text format.
fs.writeFileSync(
    checksums,
    [updateArchive, archive]
        .map((file) => {
            const digest = crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
            return `${digest}  ${path.basename(file)}\n`;
        })
        .join(''),
);
console.log(`checksums: ${checksums}`);
