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

function appConfig(catalogs) {
    return { appConfig: { catalogs } };
}

test('loads appConfig from the working directory', (t) => {
    const root = tempDir(t);
    writeConfig(root, appConfig(['http://192.168.110.42:8080/api/v1/manifest']));
    assert.deepEqual(loadConfig({ cwd: root, moduleDir: path.join(root, 'unused') }), {
        appConfig: { catalogs: ['http://192.168.110.42:8080/api/v1/manifest'] },
    });
});

test('falls back to the module-relative layout', (t) => {
    const root = tempDir(t);
    writeConfig(root, appConfig(['https://catalog.example/manifest']));
    const config = loadConfig({
        cwd: path.join(root, 'elsewhere'),
        moduleDir: path.join(root, 'boot', 'installer', 'src'),
    });
    assert.deepEqual(config, { appConfig: { catalogs: ['https://catalog.example/manifest'] } });
});

test('findConfigPath returns the first existing candidate', (t) => {
    const root = tempDir(t);
    const expected = writeConfig(root, appConfig(['https://catalog.example/manifest']));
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
        /找不到配置文件/,
    );
});

test('tolerates a UTF-8 BOM written by Windows PowerShell', (t) => {
    const root = tempDir(t);
    writeConfig(root, `\uFEFF${JSON.stringify(appConfig(['https://catalog.example/manifest']))}`);
    assert.deepEqual(loadConfig({ cwd: root }), {
        appConfig: { catalogs: ['https://catalog.example/manifest'] },
    });
});

test('rejects invalid JSON and non-object configs', (t) => {
    const root = tempDir(t);
    writeConfig(root, '{ not json');
    assert.throws(() => loadConfig({ cwd: root }), /不是合法 JSON/);
    assert.throws(() => normalizeConfig([]), /顶层必须是 JSON 对象/);
});

test('rejects unknown top-level and appConfig fields', () => {
    assert.throws(() => normalizeConfig({ ...appConfig(['https://a.example/m']), server: 'x' }), /未知字段/);
    assert.throws(
        () => normalizeConfig({ appConfig: { catalogs: ['https://a.example/m'], server: 'x' } }),
        /未知字段/,
    );
});

test('requires at least one valid catalog', () => {
    for (const catalogs of [undefined, [], [''], ['ftp://a.example/m'], ['https://a.example/m?x=1']]) {
        assert.throws(
            () => normalizeConfig({ appConfig: { catalogs } }),
            /catalogs/,
            String(catalogs),
        );
    }
});

test('accepts optional download and mitm config', () => {
    assert.deepEqual(
        normalizeConfig({
            appConfig: {
                catalogs: ['https://catalog.example/manifest'],
                download: { scheme: 'https', host: 'dl.example', pathPrefix: '/apk/' },
                mitm: { certs: [{ hostPattern: '*.example', pem: 'PEM' }] },
            },
        }),
        {
            appConfig: {
                catalogs: ['https://catalog.example/manifest'],
                download: { scheme: 'https', host: 'dl.example', pathPrefix: '/apk/' },
                mitm: { certs: [{ hostPattern: '*.example', pem: 'PEM' }] },
            },
        },
    );
});

test('config.example.json contains appConfig.catalogs', () => {
    const examplePath = path.join(__dirname, '..', 'config.example.json');
    const raw = JSON.parse(fs.readFileSync(examplePath, 'utf8'));
    assert.deepEqual(normalizeConfig(raw), {
        appConfig: { catalogs: ['http://127.0.0.1:8080/api/v1/manifest'] },
    });
});
