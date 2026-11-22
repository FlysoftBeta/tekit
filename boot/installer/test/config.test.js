'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const {
    CONFIG_RELATIVE_PATH,
    configCandidates,
    findConfigPath,
    loadConfig,
    normalizeConfig,
} = require('../src/config');

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-config-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

function writeConfig(root, value) {
    const configPath = path.join(root, CONFIG_RELATIVE_PATH);
    fs.mkdirSync(path.dirname(configPath), { recursive: true });
    fs.writeFileSync(configPath, typeof value === 'string' ? value : JSON.stringify(value));
    return configPath;
}

test('loads data/config/installer.json from the working directory', (t) => {
    const root = tempDir(t);
    writeConfig(root, { server: 'http://192.168.110.42:8080', publicUrl: 'http://device.example:8080' });
    assert.deepEqual(loadConfig({ cwd: root, moduleDir: path.join(root, 'unused') }), {
        server: 'http://192.168.110.42:8080',
        publicUrl: 'http://device.example:8080',
    });
});

test('finds the config relative to the module when the working directory has none', (t) => {
    const root = tempDir(t);
    writeConfig(root, { server: 'http://10.0.0.1:8080', publicUrl: 'http://device.example:8080' });
    const config = loadConfig({
        cwd: path.join(root, 'elsewhere'),
        moduleDir: path.join(root, 'boot', 'installer', 'src'),
    });
    assert.deepEqual(config, { server: 'http://10.0.0.1:8080', publicUrl: 'http://device.example:8080' });
});

test('falls back to the boot/data layout used by packaged releases', (t) => {
    const root = tempDir(t);
    writeConfig(path.join(root, 'boot'), { server: 'http://10.0.0.2:8080', publicUrl: 'http://device.example:8080' });
    const config = loadConfig({
        cwd: path.join(root, 'elsewhere'),
        moduleDir: path.join(root, 'boot', 'installer', 'src'),
    });
    assert.deepEqual(config, { server: 'http://10.0.0.2:8080', publicUrl: 'http://device.example:8080' });
});

test('the working directory wins over module-relative candidates', (t) => {
    const root = tempDir(t);
    const cwd = path.join(root, 'run');
    writeConfig(cwd, { server: 'http://10.0.0.3:8080', publicUrl: 'http://device.example:8080' });
    writeConfig(root, { server: 'http://10.0.0.4:8080', publicUrl: 'http://device.example:8080' });
    assert.deepEqual(
        loadConfig({ cwd, moduleDir: path.join(root, 'boot', 'installer', 'src') }),
        { server: 'http://10.0.0.3:8080', publicUrl: 'http://device.example:8080' },
    );
});

test('findConfigPath returns the first existing candidate', (t) => {
    const root = tempDir(t);
    const expected = writeConfig(root, { server: 'http://10.0.0.5:8080', publicUrl: 'http://device.example:8080' });
    assert.equal(findConfigPath({ cwd: root, moduleDir: path.join(root, 'unused') }), expected);
});

test('configCandidates checks the working directory first', (t) => {
    const root = tempDir(t);
    const candidates = configCandidates({ cwd: root, moduleDir: path.join(root, 'boot', 'installer', 'src') });
    assert.deepEqual(candidates, [
        path.join(root, CONFIG_RELATIVE_PATH),
        path.join(root, CONFIG_RELATIVE_PATH),
        path.join(root, 'boot', CONFIG_RELATIVE_PATH),
    ]);
});

test('rejects a missing config file and lists the checked locations', (t) => {
    const root = tempDir(t);
    assert.throws(
        () => loadConfig({ cwd: root, moduleDir: path.join(root, 'boot', 'installer', 'src') }),
        (error) => {
            assert.match(error.message, /找不到配置文件 data[\\/]config[\\/]installer\.json/);
            assert.match(error.message, new RegExp(root.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')));
            return true;
        },
    );
});

test('tolerates a UTF-8 BOM written by Windows PowerShell', (t) => {
    const root = tempDir(t);
    writeConfig(root, `\uFEFF${JSON.stringify({ server: 'http://10.0.0.6:8080', publicUrl: 'http://device.example:8080' })}`);
    assert.deepEqual(loadConfig({ cwd: root }), { server: 'http://10.0.0.6:8080', publicUrl: 'http://device.example:8080' });
});

test('rejects invalid JSON', (t) => {
    const root = tempDir(t);
    writeConfig(root, '{ not json');
    assert.throws(() => loadConfig({ cwd: root }), /不是合法 JSON/);
});

test('rejects a non-object config', () => {
    assert.throws(() => normalizeConfig([]), /顶层必须是 JSON 对象/);
});

test('rejects every removed config field as unknown', () => {
    for (const field of ['apk', 'serial', 'engineer', 'timeoutSec', 'adb', 'bootNetwork']) {
        assert.throws(
            () => normalizeConfig({ server: 'http://10.0.0.7:8080', publicUrl: 'http://device.example:8080', [field]: null }),
            /未知字段/,
            field,
        );
    }
});

test('rejects an invalid or missing server', () => {
    for (const server of ['', 'ftp://10.0.0.8', 'http://10.0.0.8:8080/?x=1', 'not a url', undefined]) {
        assert.throws(() => normalizeConfig({ server }), /config\.server/, String(server));
    }
    assert.throws(() => normalizeConfig({}), /config\.server/);
});

test('strips trailing slashes from both URLs', () => {
    assert.deepEqual(
        normalizeConfig({
            server: 'http://10.0.0.9:8080///',
            publicUrl: 'https://device.example///',
        }),
        {
            server: 'http://10.0.0.9:8080',
            publicUrl: 'https://device.example',
        },
    );
});

test('requires a valid device public URL', () => {
    for (const publicUrl of [undefined, '', 'ftp://device.example', 'https://device.example/?x=1']) {
        assert.throws(
            () => normalizeConfig({ server: 'http://10.0.0.9:8080', publicUrl }),
            /config\.publicUrl/,
            String(publicUrl),
        );
    }
});

test('config.example.json contains the control and device URLs', () => {
    const examplePath = path.join(__dirname, '..', 'config.example.json');
    const raw = JSON.parse(fs.readFileSync(examplePath, 'utf8'));
    assert.deepEqual(raw, { server: 'http://127.0.0.1:8080', publicUrl: 'http://127.0.0.1:8080' });
    assert.deepEqual(normalizeConfig(raw), { server: 'http://127.0.0.1:8080', publicUrl: 'http://127.0.0.1:8080' });
});
