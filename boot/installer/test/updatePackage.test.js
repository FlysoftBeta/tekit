'use strict';

const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const { spawnSync } = require('node:child_process');

const {
    UPDATE_ARCHIVE_RELATIVE,
    archivePathFor,
    detectRootdAbi,
    loadUpdatePackage,
    parseManifest,
    validateTeksystemd,
} = require('../src/updatePackage');

const SYSTEMD_SCRIPT =
    '#!/system/bin/sh\n' +
    'release=${0%/*}\n' +
    'main=app.tekit.daemon.daemon.TekdaemonMain\n' +
    '[ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }\n' +
    'exec /system/bin/app_process -Djava.class.path="$release/tekit.apk" ' +
    '/system/bin --nice-name=teksystemd "$main" "$@"\n';

function tempDir(t, prefix = 'tekit-update-test-') {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

/** Minimal ELF64 header; only the fields the installer inspects are set. */
function elf64(machine) {
    const buffer = Buffer.alloc(64);
    buffer[0] = 0x7f;
    buffer[1] = 0x45;
    buffer[2] = 0x4c;
    buffer[3] = 0x46;
    buffer[4] = 2;
    buffer[5] = 1;
    buffer.writeUInt16LE(machine, 18);
    return buffer;
}

function packageFixture(t, options = {}) {
    const root = tempDir(t);
    const current = path.join(root, 'tekit', 'current');
    fs.mkdirSync(current, { recursive: true });
    const apk = options.apk ?? Buffer.from('apk-bytes');
    const manifest = {
        versionCode: 18,
        versionName: '0.16.2',
        apkMd5: crypto.createHash('md5').update(apk).digest('hex'),
        signature: 'b'.repeat(32),
        ...options.manifest,
    };
    const files = {
        'tekit.apk': apk,
        'tekrootd': options.rootd ?? elf64(0xb7),
        'teksystemd': options.teksystemd ?? Buffer.from(SYSTEMD_SCRIPT),
        'version.json': options.versionJson ?? Buffer.from(`${JSON.stringify(manifest)}\n`),
    };
    for (const [name, content] of Object.entries(files)) {
        fs.writeFileSync(path.join(current, name), content);
    }
    for (const extra of options.extra ?? []) {
        const target = path.join(root, extra);
        fs.mkdirSync(path.dirname(target), { recursive: true });
        fs.writeFileSync(target, 'extra');
    }
    for (const missing of options.missing ?? []) {
        fs.rmSync(path.join(current, missing), { force: true });
    }
    return { root, current, manifest };
}

function archiveFixture(t, fixture, entries = ['tekit']) {
    const archive = path.join(tempDir(t, 'tekit-update-archive-'), 'update.tar.zst');
    const result = spawnSync('tar', ['--zstd', '-cf', archive, '-C', fixture.root, ...entries], {
        encoding: 'utf8',
    });
    if (result.error) throw result.error;
    if (result.status !== 0) throw new Error(`tar failed: ${result.stderr}`);
    return archive;
}

test('the update archive is <data>/installer/update.tar.zst', () => {
    const dataRoot = path.join('deploy', 'data');
    assert.equal(archivePathFor(dataRoot), path.join(path.resolve(dataRoot), UPDATE_ARCHIVE_RELATIVE));
    assert.throws(() => archivePathFor(''), /数据根目录/);
});

test('loadUpdatePackage validates and exposes the four device files', (t) => {
    const fixture = packageFixture(t);
    const archive = archiveFixture(t, fixture);
    const loaded = loadUpdatePackage({ archivePath: archive });
    try {
        assert.deepEqual(loaded.manifest, fixture.manifest);
        assert.equal(loaded.abi, 'arm64-v8a');
        assert.equal(loaded.archivePath, path.resolve(archive));
        assert.equal(fs.readFileSync(loaded.files.apk, 'utf8'), 'apk-bytes');
        assert.ok(loaded.files.rootd.endsWith('tekrootd'));
        assert.ok(fs.existsSync(loaded.workDir));
    } finally {
        const workDir = loaded.workDir;
        loaded.dispose();
        assert.equal(fs.existsSync(workDir), false);
    }
});

test('loadUpdatePackage detects the x86_64 tekrootd', (t) => {
    const fixture = packageFixture(t, { rootd: elf64(0x3e) });
    const loaded = loadUpdatePackage({ archivePath: archiveFixture(t, fixture) });
    try {
        assert.equal(loaded.abi, 'x86_64');
    } finally {
        loaded.dispose();
    }
});

test('loadUpdatePackage explains where the archive belongs', () => {
    assert.throws(
        () => loadUpdatePackage({ archivePath: path.join(os.tmpdir(), 'missing-update.tar.zst') }),
        /data\/installer\/update\.tar\.zst/,
    );
});

test('the package layout must contain exactly the four current/ files', (t) => {
    for (const options of [
        { missing: ['version.json'] },
        { extra: [path.join('tekit', 'current', 'extra.bin')] },
        { extra: [path.join('tekit', 'other', 'file')] },
    ]) {
        const fixture = packageFixture(t, options);
        assert.throws(() => loadUpdatePackage({ archivePath: archiveFixture(t, fixture) }), /更新包/);
    }
    const topLevel = packageFixture(t, { extra: [path.join('unexpected', 'file')] });
    assert.throws(
        () => loadUpdatePackage({ archivePath: archiveFixture(t, topLevel, ['tekit', 'unexpected']) }),
        /更新包/,
    );
});

test('version.json is strict', (t) => {
    const base = parseManifest(writeJson(t, {
        versionCode: 18,
        versionName: '0.16.2',
        apkMd5: 'a'.repeat(32),
        signature: 'b'.repeat(32),
    }));
    assert.equal(base.versionCode, 18);

    for (const broken of [
        { ...base, versionCode: 0 },
        { ...base, versionName: '' },
        { ...base, apkMd5: 'xyz' },
        { ...base, signature: 'B'.repeat(32) },
        { ...base, unexpected: 1 },
    ]) {
        assert.throws(() => parseManifest(writeJson(t, broken)), /version\.json/);
    }
    const { versionName: _removed, ...missing } = base;
    assert.throws(() => parseManifest(writeJson(t, missing)), /version\.json/);
});

test('the packaged APK must match version.json apkMd5', (t) => {
    const fixture = packageFixture(t, {
        apk: Buffer.from('apk-bytes'),
        manifest: { apkMd5: 'c'.repeat(32) },
    });
    assert.throws(() => loadUpdatePackage({ archivePath: archiveFixture(t, fixture) }), /md5/);
});

test('tekrootd must be a supported ELF64 executable', (t) => {
    const cases = [
        Buffer.from('not-an-elf'),
        elf64(0x03),
    ];
    for (const rootd of cases) {
        const fixture = packageFixture(t, { rootd });
        assert.throws(() => loadUpdatePackage({ archivePath: archiveFixture(t, fixture) }), /ELF/);
    }
});

test('detectRootdAbi reads the ELF machine', (t) => {
    const file = path.join(tempDir(t), 'rootd');
    fs.writeFileSync(file, elf64(0xb7));
    assert.equal(detectRootdAbi(file), 'arm64-v8a');
    fs.writeFileSync(file, elf64(0x3e));
    assert.equal(detectRootdAbi(file), 'x86_64');
    fs.writeFileSync(file, Buffer.from('nope'));
    assert.throws(() => detectRootdAbi(file), /ELF/);
});

test('teksystemd must be the expected launcher script', (t) => {
    const file = path.join(tempDir(t), 'teksystemd');
    fs.writeFileSync(file, SYSTEMD_SCRIPT);
    validateTeksystemd(file);
    fs.writeFileSync(file, '#!/system/bin/sh\nexec something\n');
    assert.throws(() => validateTeksystemd(file), /启动脚本/);
    fs.writeFileSync(file, 'not a script');
    assert.throws(() => validateTeksystemd(file), /#!\/system\/bin\/sh/);
});

function writeJson(t, value) {
    const file = path.join(tempDir(t), 'version.json');
    fs.writeFileSync(file, JSON.stringify(value));
    return file;
}
