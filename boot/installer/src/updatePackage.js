'use strict';

// The installer's only device payload is the same `tekit-update` archive the App uses for self
// updates: `tekit/current/{tekit.apk,tekrootd,teksystemd,version.json}`. The archive lives at
// `<data>/installer/update.tar.zst`; the data root is derived from the config file exactly like
// the catalog derives `<data>/catalog` from `<data>/config/catalog.json`.

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const UPDATE_ARCHIVE_RELATIVE = path.join('installer', 'update.tar.zst');
const PACKAGE_ROOT = 'tekit';
const CURRENT_DIR = path.join(PACKAGE_ROOT, 'current');
const REQUIRED_FILES = ['tekit.apk', 'tekrootd', 'teksystemd', 'version.json'];
const MANIFEST_FIELDS = new Set(['versionCode', 'versionName', 'apkMd5', 'signature']);
const HEX_MD5 = /^[0-9a-f]{32}$/;
const ELF_MACHINES = new Map([
    [0xb7, 'arm64-v8a'],
    [0x3e, 'x86_64'],
]);

/** Absolute path of the update archive for a deployment data root. */
function archivePathFor(dataRoot) {
    if (typeof dataRoot !== 'string' || dataRoot === '') {
        throw new Error('数据根目录缺失，无法定位 installer/update.tar.zst');
    }
    return path.join(path.resolve(dataRoot), UPDATE_ARCHIVE_RELATIVE);
}

/** False only when nothing is there; an unreadable path is an error worth seeing. */
function isFile(candidate) {
    try {
        return fs.statSync(candidate).isFile();
    } catch (error) {
        if (error.code === 'ENOENT' || error.code === 'ENOTDIR') return false;
        throw error;
    }
}

function readText(file, field) {
    let text;
    try {
        text = fs.readFileSync(file, 'utf8');
    } catch (error) {
        throw new Error(`读取 ${field} 失败 ${file}: ${error.message}`);
    }
    return text.replace(/^\uFEFF/, '');
}

function parseManifest(file) {
    let raw;
    try {
        raw = JSON.parse(readText(file, 'current/version.json'));
    } catch (error) {
        if (error instanceof SyntaxError) {
            throw new Error(`current/version.json 不是合法 JSON: ${error.message}`);
        }
        throw error;
    }
    if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
        throw new Error('current/version.json 顶层必须是 JSON 对象');
    }
    for (const key of Object.keys(raw)) {
        if (!MANIFEST_FIELDS.has(key)) {
            throw new Error(`current/version.json 含未知字段: ${key}`);
        }
    }
    for (const key of MANIFEST_FIELDS) {
        if (!(key in raw)) {
            throw new Error(`current/version.json 缺少字段: ${key}`);
        }
    }
    if (!Number.isSafeInteger(raw.versionCode) || raw.versionCode <= 0) {
        throw new Error('current/version.json 的 versionCode 必须是正整数');
    }
    if (typeof raw.versionName !== 'string' || raw.versionName === '') {
        throw new Error('current/version.json 的 versionName 必须是非空字符串');
    }
    if (typeof raw.apkMd5 !== 'string' || !HEX_MD5.test(raw.apkMd5)) {
        throw new Error('current/version.json 的 apkMd5 必须是 32 位小写十六进制');
    }
    if (typeof raw.signature !== 'string' || !HEX_MD5.test(raw.signature)) {
        throw new Error('current/version.json 的 signature 必须是 32 位小写十六进制');
    }
    return {
        versionCode: raw.versionCode,
        versionName: raw.versionName,
        apkMd5: raw.apkMd5,
        signature: raw.signature,
    };
}

/** `ELF64`, little endian; returns the ABI name of the static tekrootd executable. */
function detectRootdAbi(file) {
    const buffer = fs.readFileSync(file);
    if (buffer.length < 64 || buffer[0] !== 0x7f || buffer[1] !== 0x45 || buffer[2] !== 0x4c || buffer[3] !== 0x46) {
        throw new Error('current/tekrootd 不是 ELF 可执行文件');
    }
    if (buffer[4] !== 2) {
        throw new Error('current/tekrootd 不是 ELF64 可执行文件');
    }
    const machine = buffer[5] === 2 ? buffer.readUInt16BE(18) : buffer.readUInt16LE(18);
    const abi = ELF_MACHINES.get(machine);
    if (abi === undefined) {
        throw new Error(`current/tekrootd 的 ELF 架构不受支持（e_machine=0x${machine.toString(16)}）`);
    }
    return abi;
}

function validateLayout(workDir) {
    const rootEntries = fs.readdirSync(workDir).sort();
    if (rootEntries.length !== 1 || rootEntries[0] !== PACKAGE_ROOT) {
        throw new Error(`更新包顶层必须只有 ${PACKAGE_ROOT}/，实际为: ${rootEntries.join(', ') || '（空）'}`);
    }
    const rootDir = path.join(workDir, PACKAGE_ROOT);
    if (!fs.statSync(rootDir).isDirectory()) {
        throw new Error(`更新包顶层 ${PACKAGE_ROOT} 必须是目录`);
    }
    const packageEntries = fs.readdirSync(rootDir).sort();
    if (packageEntries.length !== 1 || packageEntries[0] !== 'current') {
        throw new Error(`更新包必须只有 ${CURRENT_DIR}/，实际为: ${packageEntries.join(', ') || '（空）'}`);
    }
    const currentDir = path.join(workDir, CURRENT_DIR);
    if (!fs.statSync(currentDir).isDirectory()) {
        throw new Error(`更新包 ${CURRENT_DIR} 必须是目录`);
    }
    const entries = fs.readdirSync(currentDir).sort();
    const expected = [...REQUIRED_FILES].sort();
    if (entries.join('\n') !== expected.join('\n')) {
        throw new Error(
            `更新包 ${CURRENT_DIR}/ 必须恰好包含 ${REQUIRED_FILES.join(', ')}，实际为: ` +
            `${entries.join(', ') || '（空）'}`,
        );
    }
    for (const name of REQUIRED_FILES) {
        const file = path.join(currentDir, name);
        if (!fs.statSync(file).isFile()) {
            throw new Error(`更新包 ${CURRENT_DIR}/${name} 必须是普通文件`);
        }
        if (fs.statSync(file).size === 0) {
            throw new Error(`更新包 ${CURRENT_DIR}/${name} 不能为空`);
        }
    }
    return currentDir;
}

function validateTeksystemd(file) {
    const script = readText(file, 'current/teksystemd');
    if (!script.startsWith('#!/system/bin/sh')) {
        throw new Error('current/teksystemd 缺少 #!/system/bin/sh');
    }
    for (const required of ['app_process', 'TekbootMain', 'TekdaemonMain', '--nice-name=teksystemd']) {
        if (!script.includes(required)) {
            throw new Error(`current/teksystemd 不是预期的启动脚本（缺少 ${required}）`);
        }
    }
}

/** MD5 of a file, streamed so the 150 MB APK does not need a second full copy in memory. */
function md5File(file) {
    const hash = crypto.createHash('md5');
    const descriptor = fs.openSync(file, 'r');
    try {
        const buffer = Buffer.allocUnsafe(1024 * 1024);
        let read;
        while ((read = fs.readSync(descriptor, buffer, 0, buffer.length, null)) > 0) {
            hash.update(buffer.subarray(0, read));
        }
    } finally {
        fs.closeSync(descriptor);
    }
    return hash.digest('hex');
}

function extractArchive(archive, workDir) {
    const result = spawnSync('tar', ['--zstd', '-xf', archive, '-C', workDir], {
        encoding: 'utf8',
        maxBuffer: 16 * 1024 * 1024,
    });
    if (result.error) {
        throw new Error(`解压更新包失败（需要 tar 支持 zstd）: ${result.error.message}`);
    }
    if (result.status !== 0) {
        throw new Error(`解压更新包失败（tar exit ${result.status}）: ${(result.stderr || '').trim()}`);
    }
}

/**
 * Extracts and validates one `tekit-update` archive. The returned object owns a temporary
 * directory; call `dispose()` after the files have been pushed.
 */
function loadUpdatePackage({ archivePath, workRoot = os.tmpdir() } = {}) {
    if (typeof archivePath !== 'string' || archivePath === '') {
        throw new Error('更新包路径缺失');
    }
    const resolved = path.resolve(archivePath);
    if (!isFile(resolved)) {
        throw new Error(
            `找不到更新包 ${resolved}；它应是 tekit-update 格式（tekit/current/...），` +
            '由 node build.js update 生成并放在 <deploy>/data/installer/update.tar.zst',
        );
    }
    const workDir = fs.mkdtempSync(path.join(workRoot, 'tekit-update-'));
    const dispose = () => fs.rmSync(workDir, { recursive: true, force: true });
    try {
        extractArchive(resolved, workDir);
        const currentDir = validateLayout(workDir);
        const manifest = parseManifest(path.join(currentDir, 'version.json'));
        const files = {
            apk: path.join(currentDir, 'tekit.apk'),
            rootd: path.join(currentDir, 'tekrootd'),
            systemd: path.join(currentDir, 'teksystemd'),
            version: path.join(currentDir, 'version.json'),
        };
        const apkMd5 = md5File(files.apk);
        if (apkMd5 !== manifest.apkMd5) {
            throw new Error(`tekit.apk 的 md5 是 ${apkMd5}，version.json 写的是 ${manifest.apkMd5}`);
        }
        validateTeksystemd(files.systemd);
        const abi = detectRootdAbi(files.rootd);
        return { archivePath: resolved, workDir, currentDir, manifest, files, abi, dispose };
    } catch (error) {
        dispose();
        throw error;
    }
}

module.exports = {
    CURRENT_DIR,
    REQUIRED_FILES,
    UPDATE_ARCHIVE_RELATIVE,
    archivePathFor,
    detectRootdAbi,
    loadUpdatePackage,
    parseManifest,
    validateLayout,
    validateTeksystemd,
};
