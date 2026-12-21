'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const {
    DEFAULT_CONFIG_PATH,
    DEFAULT_TIMEOUTS,
    ConfigError,
    defaultApkPath,
    findPackageRoot,
    loadConfig,
    normalizeConfig,
    normalizeTimeouts,
    resolveApkPath,
} = require('../config');

function makeTempDir(t) {
    const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-config-test-'));
    t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
    return directory;
}

function writeConfig(t, text) {
    const directory = makeTempDir(t);
    const file = path.join(directory, 'installer.json');
    fs.writeFileSync(file, text);
    return { directory, file };
}

test('loads an object appConfig and keeps its exact source text', (t) => {
    const text = [
        '{',
        '  "apk": "app.apk",',
        '  "appConfig": {',
        '    "b": 1,',
        '    "a": [true, null]',
        '  }',
        '}',
        '',
    ].join('\n');
    const { file } = writeConfig(t, text);
    const config = loadConfig(file);
    assert.deepEqual(config.appConfig, { b: 1, a: [true, null] });
    assert.equal(config.appConfigRaw, '{\n    "b": 1,\n    "a": [true, null]\n  }');
    assert.equal(config.serial, null);
});

test('copies an array appConfig through without validating it', (t) => {
    const { file } = writeConfig(t, '{"apk":"app.apk","appConfig":[1,{"x":null}]}');
    const config = loadConfig(file);
    assert.deepEqual(config.appConfig, [1, { x: null }]);
    assert.equal(config.appConfigRaw, '[1,{"x":null}]');
});

test('copies a string appConfig through without validating it', (t) => {
    const { file } = writeConfig(t, '{"apk":"app.apk","appConfig":"not an object"}');
    const config = loadConfig(file);
    assert.equal(config.appConfig, 'not an object');
    assert.equal(config.appConfigRaw, '"not an object"');
});

test('accepts every JSON value for appConfig', (t) => {
    for (const [text, expected] of [
        ['null', null],
        ['false', false],
        ['0', 0],
        ['""', ''],
        ['[]', []],
        ['{}', {}],
    ]) {
        const { file } = writeConfig(t, `{"apk":"app.apk","appConfig":${text}}`);
        const config = loadConfig(file);
        assert.deepEqual(config.appConfig, expected, `appConfig ${text}`);
    }
});

test('leaves appConfig out when the key is absent', (t) => {
    const { file } = writeConfig(t, '{"apk":"app.apk"}');
    const config = loadConfig(file);
    assert.equal(Object.prototype.hasOwnProperty.call(config, 'appConfig'), false);
    assert.equal(Object.prototype.hasOwnProperty.call(config, 'appConfigRaw'), false);
});

test('reads the top-level installCompanion boolean and defaults to true', (t) => {
    for (const [text, expected] of [
        ['{"appConfig":{"installCompanion":false}}', true],
        ['{"installCompanion":true}', true],
        ['{"installCompanion":false}', false],
    ]) {
        const { file } = writeConfig(t, text);
        assert.equal(loadConfig(file).installCompanion, expected, text);
    }
});

test('rejects non-boolean installCompanion values', (t) => {
    for (const value of ['null', '"false"', '0', '[]', '{}']) {
        const { file } = writeConfig(t, `{"installCompanion":${value}}`);
        assert.throws(() => loadConfig(file), /"installCompanion" to be a boolean/);
    }
});

test('tolerates a UTF-8 BOM', (t) => {
    const directory = makeTempDir(t);
    const file = path.join(directory, 'installer.json');
    fs.writeFileSync(file, Buffer.concat([
        Buffer.from([0xef, 0xbb, 0xbf]),
        Buffer.from('{"apk":"app.apk","appConfig":{"x":1}}'),
    ]));
    const config = loadConfig(file);
    assert.deepEqual(config.appConfig, { x: 1 });
});

test('tolerates a UTF-16LE BOM', (t) => {
    const directory = makeTempDir(t);
    const file = path.join(directory, 'installer.json');
    fs.writeFileSync(file, Buffer.concat([
        Buffer.from([0xff, 0xfe]),
        Buffer.from('{"apk":"app.apk","serial":"S"}', 'utf16le'),
    ]));
    const config = loadConfig(file);
    assert.equal(config.serial, 'S');
});

test('preserves the exact appConfig text from UTF-16BE with a BOM', (t) => {
    const value = '{"logCollect": { "keywords": ["日志","🙂","\ufffd"] }}';
    const { file } = writeConfig(t, Buffer.from(`\ufeff{"appConfig":${value}}`, 'utf16le').swap16());
    assert.equal(loadConfig(file).appConfigRaw, value);
});

test('rejects malformed config bytes before JSON parsing or appConfig extraction', (t) => {
    const utf8 = Buffer.concat([
        Buffer.from('{"appConfig":{"logCollect":{"keywords":["sensitive-keyword'),
        Buffer.from([0xff]),
        Buffer.from('"]}}}'),
    ]);
    const utf16 = Buffer.from('\ufeff{"appConfig":"sensitive-keyword\ud800"}', 'utf16le');
    const truncated = Buffer.concat([Buffer.from('\ufeff{}', 'utf16le'), Buffer.of(0)]);
    for (const bytes of [
        utf8, Buffer.concat([Buffer.from('\ufeff'), utf8]),
        utf16, Buffer.from(utf16).swap16(), truncated,
    ]) {
        const { file } = writeConfig(t, bytes);
        assert.throws(() => loadConfig(file), (error) => {
            assert.ok(error instanceof ConfigError);
            assert.ok(error.message.includes(file));
            assert.match(error.message, /encoding/);
            assert.doesNotMatch(error.message, /sensitive-keyword/);
            return true;
        });
    }
});

test('defaults apk to <package root>/update/tekit.apk when the config omits it', (t) => {
    const { file } = writeConfig(t, '{"serial":null}');
    const config = loadConfig(file);
    assert.equal(path.isAbsolute(config.apk), true);
    assert.equal(config.apk, defaultApkPath());
    assert.equal(path.basename(config.apk), 'tekit.apk');
    assert.equal(path.basename(path.dirname(config.apk)), 'update');
});

test('normalizeConfig uses the injected default APK', () => {
    const config = normalizeConfig({}, {
        source: 'test',
        configDir: process.cwd(),
        repoRoot: process.cwd(),
        cwd: process.cwd(),
        defaultApk: path.join('package', 'update', 'tekit.apk'),
    });
    assert.equal(config.apk, path.join('package', 'update', 'tekit.apk'));
});

test('rejects a non-string apk when present', () => {
    assert.throws(
        () => normalizeConfig({ apk: 5 }, {
            source: 'test',
            configDir: process.cwd(),
            repoRoot: process.cwd(),
            cwd: process.cwd(),
            defaultApk: 'default.apk',
        }),
        /apk/,
    );
});

test('rejects invalid JSON with the file name', (t) => {
    const { file } = writeConfig(t, '{"apk":');
    assert.throws(() => loadConfig(file), /not valid JSON/);
});

test('rejects a top-level array', (t) => {
    const { file } = writeConfig(t, '[]');
    assert.throws(() => loadConfig(file), ConfigError);
    assert.throws(() => loadConfig(file), /must be a JSON object/);
});

test('rejects an empty serial', (t) => {
    const { file } = writeConfig(t, '{"apk":"app.apk","serial":"  "}');
    assert.throws(() => loadConfig(file), /serial/);
});

test('merges timeouts with the defaults', () => {
    assert.deepEqual(normalizeTimeouts(undefined), DEFAULT_TIMEOUTS);
    assert.deepEqual(normalizeTimeouts({ daemonSec: 5 }), {
        ...DEFAULT_TIMEOUTS,
        daemonSec: 5,
    });
    assert.throws(() => normalizeTimeouts({ daemonSec: 0 }), /positive/);
    assert.throws(() => normalizeTimeouts({ unknownSec: 1 }), /unknown field/);
});

test('defaults bootstrapSec to 300s for the profile setup and accepts an override', () => {
    assert.equal(DEFAULT_TIMEOUTS.bootstrapSec, 300);
    assert.equal(normalizeTimeouts({}).bootstrapSec, 300);
    assert.equal(normalizeTimeouts({ bootstrapSec: 90 }).bootstrapSec, 90);
});

test('resolveApkPath prefers the config directory, then the repo, then cwd', (t) => {
    const base = makeTempDir(t);
    const configDir = path.join(base, 'config');
    const repoRoot = path.join(base, 'repo');
    const cwd = path.join(base, 'cwd');
    for (const directory of [configDir, repoRoot, cwd]) {
        fs.mkdirSync(directory, { recursive: true });
    }
    const name = 'app.apk';

    fs.writeFileSync(path.join(cwd, name), 'c');
    assert.equal(resolveApkPath(name, { configDir, repoRoot, cwd }), path.join(cwd, name));

    fs.writeFileSync(path.join(repoRoot, name), 'r');
    assert.equal(resolveApkPath(name, { configDir, repoRoot, cwd }), path.join(repoRoot, name));

    fs.writeFileSync(path.join(configDir, name), 'x');
    assert.equal(resolveApkPath(name, { configDir, repoRoot, cwd }), path.join(configDir, name));

    fs.rmSync(path.join(configDir, name));
    fs.rmSync(path.join(repoRoot, name));
    fs.rmSync(path.join(cwd, name));
    assert.equal(resolveApkPath(name, { configDir, repoRoot, cwd }), path.join(configDir, name));
});

test('findPackageRoot walks up to update/tekit.apk', (t) => {
    const packageRoot = makeTempDir(t);
    const installerDir = path.join(packageRoot, 'boot', 'installer');
    fs.mkdirSync(installerDir, { recursive: true });
    fs.mkdirSync(path.join(packageRoot, 'update'), { recursive: true });
    fs.writeFileSync(path.join(packageRoot, 'update', 'tekit.apk'), 'apk');
    assert.equal(findPackageRoot(installerDir), packageRoot);
    assert.equal(defaultApkPath(installerDir), path.join(packageRoot, 'update', 'tekit.apk'));
});

test('the default config path is boot/config/installer.json', () => {
    assert.equal(path.basename(DEFAULT_CONFIG_PATH), 'installer.json');
    assert.equal(path.basename(path.dirname(DEFAULT_CONFIG_PATH)), 'config');
    assert.equal(path.basename(path.dirname(path.dirname(DEFAULT_CONFIG_PATH))), 'boot');
});
