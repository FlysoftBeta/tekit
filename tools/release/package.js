'use strict';

// Builds the host deployment package: boot bundles, config examples and the device update archive
// at data/installer/update.tar.zst. The device payload exists exactly once
// (no separate apk/ directory, no native binaries outside the update archive).

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { createTarZst } = require('./tar');

const root = path.join(__dirname, '..', '..');
const bootRelease = path.join(root, 'boot', 'release');
const examples = [
    ['network.json', path.join(root, 'data', 'config.examples', 'network.json')],
    ['installer.json', path.join(root, 'data', 'config.examples', 'installer.json')],
];
const outputDir = path.join(root, 'develop', 'release', 'out');
const updateArchive = path.join(outputDir, 'tekit-update.tar.zst');
const archive = path.join(outputDir, 'tekit.tar.zst');
const staging = path.join(outputDir, '.staging');
const checksums = path.join(outputDir, 'SHA256SUMS');
const payload = path.join(staging, 'tekit');
const volumeDir = path.join(outputDir, 'volumes');
const VOLUME_BYTES = 90 * 1024 * 1024;

for (const entry of ['network/index.cjs', 'installer/index.cjs']) {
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

for (const entry of ['network', 'installer', 'chunks']) {
    fs.cpSync(path.join(bootRelease, entry), path.join(payload, 'boot', entry), { recursive: true });
}
fs.copyFileSync(path.join(root, 'boot', 'README.md'), path.join(payload, 'boot', 'README.md'));
fs.copyFileSync(updateArchive, path.join(payload, 'data', 'installer', 'update.tar.zst'));
for (const [name, file] of examples) {
    fs.copyFileSync(file, path.join(payload, 'data', 'config.examples', name));
}
fs.copyFileSync(path.join(root, 'docs', 'bootstrap.md'), path.join(payload, 'README-bootstrap.md'));

fs.writeFileSync(
    path.join(payload, 'package.json'),
    `${JSON.stringify({
        name: 'tekit',
        private: true,
        version: '0.1.0',
        engines: { node: '>=18' },
        scripts: {
            network: 'node boot/network/index.cjs',
            installer: 'node boot/installer/index.cjs',
        },
    }, null, 2)}\n`,
);
fs.writeFileSync(
    path.join(payload, 'README.md'),
    `# tekit release

\`\`\`
boot/                           network, installer bundles
data/installer/update.tar.zst   设备更新包（tekit-update 格式，tekit/current/ 四个文件）
data/config.examples/           两个模块的配置示例
\`\`\`

部署时把本目录放在部署根：

\`\`\`text
<deploy>/
  boot/
  data/
    installer/update.tar.zst
    config/network.json
    config/installer.json
    config.examples/
\`\`\`

解包（从 Gitee 下载的是分卷 \`tekit.tar.zst.001\`、\`.002\`…，先按序合并成
\`tekit.tar.zst\`：\`cat tekit.tar.zst.0* > tekit.tar.zst\`）：

\`\`\`bash
mkdir -p <deploy>
tar --zstd -xf tekit.tar.zst -C <deploy> --strip-components=1
\`\`\`

installer 只读取 \`data/installer/update.tar.zst\`（与 release 里的
\`tekit-update.tar.zst\` 相同），不再从 APK 里取 tekrootd，也不需要单独放 APK。
把 \`data/config.examples/*.json\` 复制为 \`data/config/*.json\` 并修改地址：

\`\`\`bash
mkdir -p data/config
cp data/config.examples/network.json data/config/network.json
cp data/config.examples/installer.json data/config/installer.json
\`\`\`

然后启动：

\`\`\`bash
cd <deploy>
node boot/network/index.cjs
node boot/installer/index.cjs
\`\`\`

设备已安装 tekit 时，App 的自更新直接使用 release 里的独立
\`tekit-update.tar.zst\`（与 host 包内嵌的是同一个文件）；分卷不用合并，选第一卷
\`tekit-update.tar.zst.001\`，App 读到卷尾时会再弹出文件选择器要下一卷。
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

// Gitee caps release attachments at 100 MB, so its assets are fixed-size volumes of both archives
// (`<archive>.001`, `.002`, ...) next to the same SHA256SUMS of the whole archives.
fs.rmSync(volumeDir, { recursive: true, force: true });
fs.mkdirSync(volumeDir);
for (const file of [updateArchive, archive]) {
    const input = fs.openSync(file, 'r');
    const buffer = Buffer.alloc(VOLUME_BYTES);
    try {
        for (let index = 1; ; index += 1) {
            const length = fs.readSync(input, buffer, 0, VOLUME_BYTES, null);
            if (length === 0) break;
            const volume = path.join(volumeDir, `${path.basename(file)}.${String(index).padStart(3, '0')}`);
            fs.writeFileSync(volume, buffer.subarray(0, length));
        }
    } finally {
        fs.closeSync(input);
    }
}
fs.copyFileSync(checksums, path.join(volumeDir, 'SHA256SUMS'));
console.log(`volumes: ${volumeDir}`);
