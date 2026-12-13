'use strict';

const assert = require('node:assert/strict');
const path = require('node:path');
const test = require('node:test');

const {
    AdbError,
    createAdb,
    describeResult,
    deviceCommand,
    parseDevices,
    quoteShellArg,
    resolveAdb,
} = require('../adb');

function fakeSpawn(handler) {
    const calls = [];
    const spawn = (file, args, options) => {
        const call = { file, args, options };
        calls.push(call);
        return handler(call);
    };
    spawn.calls = calls;
    return spawn;
}

function spawnResult(overrides = {}) {
    return {
        status: 0,
        stdout: '',
        stderr: '',
        error: undefined,
        ...overrides,
    };
}

test('quotes only the words a POSIX shell would split', () => {
    assert.equal(quoteShellArg('getprop'), 'getprop');
    assert.equal(quoteShellArg('ro.product.model'), 'ro.product.model');
    assert.equal(quoteShellArg('CLASSPATH=/data/local/tmp/x.apk'), 'CLASSPATH=/data/local/tmp/x.apk');
    assert.equal(quoteShellArg('a b'), "'a b'");
    assert.equal(quoteShellArg('a;b'), "'a;b'");
    assert.equal(quoteShellArg(''), "''");
    assert.equal(quoteShellArg("it's"), "'it'\\''s'");
});

test('builds one device command without host interpolation', () => {
    assert.equal(
        deviceCommand(['rm', '-f', '/data/local/tmp/a b.apk']),
        "rm -f '/data/local/tmp/a b.apk'",
    );
});

test('parses adb devices -l', () => {
    const devices = parseDevices([
        'List of devices attached',
        'SER1\tdevice product:foo model:X',
        '',
        'SER2\tunauthorized',
        '* daemon not running',
    ].join('\n'));
    assert.deepEqual(devices, [
        { serial: 'SER1', state: 'device', details: ['product:foo', 'model:X'] },
        { serial: 'SER2', state: 'unauthorized', details: [] },
    ]);
});

test('resolves adb from ANDROID_HOME', () => {
    const expected = path.join('/sdk', 'platform-tools', 'adb');
    const resolved = resolveAdb({
        env: { ANDROID_HOME: '/sdk' },
        platform: 'linux',
        existsSync: (candidate) => candidate === expected,
    });
    assert.equal(resolved, expected);
});

test('resolves adb from LOCALAPPDATA on Windows', () => {
    const local = path.join('C:\\Users\\u\\AppData\\Local', 'Android', 'Sdk', 'platform-tools', 'adb.exe');
    const resolved = resolveAdb({
        env: { LOCALAPPDATA: 'C:\\Users\\u\\AppData\\Local' },
        platform: 'win32',
        existsSync: (candidate) => candidate === local,
    });
    assert.equal(resolved, local);
});

test('resolves adb from PATH', () => {
    const directory = path.join('C:\\tools');
    const expected = path.join(directory, 'adb.exe');
    const resolved = resolveAdb({
        env: { PATH: directory },
        platform: 'win32',
        existsSync: (candidate) => candidate === expected,
    });
    assert.equal(resolved, expected);
});

test('fails clearly when adb is not found', () => {
    assert.throws(
        () => resolveAdb({ env: {}, platform: 'linux', existsSync: () => false }),
        AdbError,
    );
});

test('binds the serial and quotes shell arguments', () => {
    const spawn = fakeSpawn(() => spawnResult());
    const adb = createAdb({ adbPath: 'adb', serial: 'SER1', spawn });
    const result = adb.shell(['echo', 'a b']);
    assert.equal(result.ok, true);
    assert.deepEqual(spawn.calls[0].args, ['-s', 'SER1', 'shell', "echo 'a b'"]);
    assert.equal(spawn.calls[0].file, 'adb');
});

test('devices and exec stay unquoted argv', () => {
    const spawn = fakeSpawn(() => spawnResult());
    const adb = createAdb({ adbPath: 'adb', spawn });
    adb.devices();
    adb.exec(['logcat', '-d']);
    assert.deepEqual(spawn.calls[0].args, ['devices', '-l']);
    assert.deepEqual(spawn.calls[1].args, ['logcat', '-d']);
});

test('push passes both paths as single argv entries', () => {
    const spawn = fakeSpawn(() => spawnResult());
    const adb = createAdb({ adbPath: 'adb', serial: 'SER1', spawn });
    adb.push('C:\\a b.apk', '/data/local/tmp/x.apk');
    assert.deepEqual(spawn.calls[0].args, [
        '-s', 'SER1', 'push', 'C:\\a b.apk', '/data/local/tmp/x.apk',
    ]);
});

test('pull passes the remote path first and the local path second', () => {
    const spawn = fakeSpawn(() => spawnResult());
    const adb = createAdb({ adbPath: 'adb', serial: 'SER1', spawn });
    adb.pull('/sdcard/tekit/row.status', 'scene\\row.status');
    assert.deepEqual(spawn.calls[0].args, [
        '-s', 'SER1', 'pull', '/sdcard/tekit/row.status', 'scene\\row.status',
    ]);
});

test('getprop uses the shell command', () => {
    const spawn = fakeSpawn(() => spawnResult({ stdout: 'Pixel\n' }));
    const adb = createAdb({ adbPath: 'adb', serial: 'SER1', spawn });
    const result = adb.getprop('ro.product.model');
    assert.equal(result.stdout, 'Pixel\n');
    assert.deepEqual(spawn.calls[0].args, ['-s', 'SER1', 'shell', 'getprop ro.product.model']);
});

test('normalizes a non-zero exit', () => {
    const spawn = fakeSpawn(() => spawnResult({ status: 1, stdout: 'out', stderr: 'err' }));
    const adb = createAdb({ adbPath: 'adb', spawn });
    const result = adb.shell(['false']);
    assert.equal(result.ok, false);
    assert.equal(result.code, 1);
    assert.match(describeResult(result), /exited with 1/);
    assert.match(describeResult(result), /stderr: err/);
});

test('marks a spawn timeout', () => {
    const error = Object.assign(new Error('timed out'), { code: 'ETIMEDOUT' });
    const spawn = fakeSpawn(() => spawnResult({ status: null, error }));
    const adb = createAdb({ adbPath: 'adb', spawn });
    const result = adb.shell(['sleep'], 50);
    assert.equal(result.timedOut, true);
    assert.equal(result.ok, false);
    assert.match(describeResult(result), /timed out after 50 ms/);
});

test('withSerial rebinds the same executable', () => {
    const spawn = fakeSpawn(() => spawnResult());
    const root = createAdb({ adbPath: 'adb', spawn });
    const bound = root.withSerial('SER2');
    bound.shell(['true']);
    assert.deepEqual(spawn.calls[0].args, ['-s', 'SER2', 'shell', 'true']);
});

test('refuses an empty adb argv', () => {
    const adb = createAdb({ adbPath: 'adb', spawn: fakeSpawn(() => spawnResult()) });
    assert.throws(() => adb.exec([]), AdbError);
});
