'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { DEFAULT_ENGINEER, DEFAULT_TIMEOUT_SEC, loadConfig } = require('../src/config');

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-config-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

function writeConfig(dir, value) {
    fs.writeFileSync(path.join(dir, 'config.json'), typeof value === 'string' ? value : JSON.stringify(value));
}

function validConfig(overrides = {}) {
    return {
        server: 'http://192.168.110.42:8080',
        apk: 'tekit.apk',
        serial: null,
        engineer: DEFAULT_ENGINEER,
        timeoutSec: DEFAULT_TIMEOUT_SEC,
        adb: null,
        ...overrides,
    };
}

function prepare(t, config = validConfig()) {
    const dir = tempDir(t);
    fs.writeFileSync(path.join(dir, 'tekit.apk'), 'apk');
    writeConfig(dir, config);
    return dir;
}

function loadFrom(t, config) {
    const dir = prepare(t, config);
    return loadConfig({ configPath: path.join(dir, 'config.json') });
}

test('loads the example shape and resolves apk against the config directory', (t) => {
    const dir = prepare(t);
    const config = loadConfig({ configPath: path.join(dir, 'config.json') });
    assert.deepEqual(config, {
        server: 'http://192.168.110.42:8080',
        apk: path.join(dir, 'tekit.apk'),
        serial: null,
        engineer: DEFAULT_ENGINEER,
        timeoutSec: DEFAULT_TIMEOUT_SEC,
        adb: null,
    });
});

test('applies defaults and strips trailing slashes from server', (t) => {
    const config = loadFrom(t, {
        server: 'http://192.168.110.42:8080///',
        apk: 'tekit.apk',
    });
    assert.equal(config.server, 'http://192.168.110.42:8080');
    assert.equal(config.engineer, DEFAULT_ENGINEER);
    assert.equal(config.timeoutSec, DEFAULT_TIMEOUT_SEC);
    assert.equal(config.serial, null);
    assert.equal(config.adb, null);
});

test('resolves adb relative to the config directory', (t) => {
    const dir = tempDir(t);
    fs.writeFileSync(path.join(dir, 'tekit.apk'), 'apk');
    writeConfig(dir, validConfig({ adb: 'platform-tools/adb.exe' }));
    const config = loadConfig({ configPath: path.join(dir, 'config.json') });
    assert.equal(config.adb, path.join(dir, 'platform-tools', 'adb.exe'));
});

test('keeps an explicit serial', (t) => {
    const config = loadFrom(t, validConfig({ serial: 'R58M1234ABC' }));
    assert.equal(config.serial, 'R58M1234ABC');
});

test('rejects a missing config file', (t) => {
    const dir = tempDir(t);
    assert.throws(
        () => loadConfig({ configPath: path.join(dir, 'config.json') }),
        /找不到配置文件/,
    );
});

test('rejects invalid JSON', (t) => {
    const dir = prepare(t, '{ not json');
    assert.throws(
        () => loadConfig({ configPath: path.join(dir, 'config.json') }),
        /不是合法 JSON/,
    );
});

test('rejects a non-object config', (t) => {
    const dir = prepare(t, '[]');
    assert.throws(
        () => loadConfig({ configPath: path.join(dir, 'config.json') }),
        /顶层必须是 JSON 对象/,
    );
});

test('rejects unknown fields', (t) => {
    assert.throws(() => loadFrom(t, validConfig({ bootNetwork: {} })), /未知字段: bootNetwork/);
});

test('rejects an invalid server', (t) => {
    for (const server of ['', 'ftp://192.168.110.42', 'http://192.168.110.42:8080/?x=1', 'not a url']) {
        assert.throws(() => loadFrom(t, validConfig({ server })), /config\.server/, String(server));
    }
});

test('rejects a missing server field', (t) => {
    const raw = validConfig();
    delete raw.server;
    assert.throws(() => loadFrom(t, raw), /config\.server/);
});

test('rejects an apk file that does not exist', (t) => {
    assert.throws(
        () => loadFrom(t, validConfig({ apk: 'missing.apk' })),
        /config\.apk 指定的文件不存在/,
    );
});

test('rejects an invalid engineer activity', (t) => {
    for (const engineer of ['com.sprd.engineermode', 'com.sprd/.Engineer Mode']) {
        assert.throws(() => loadFrom(t, validConfig({ engineer })), /config\.engineer/, String(engineer));
    }
});

test('rejects an invalid timeoutSec', (t) => {
    for (const timeoutSec of [0, -1, 1.5, '1800']) {
        assert.throws(() => loadFrom(t, validConfig({ timeoutSec })), /config\.timeoutSec/, String(timeoutSec));
    }
});
