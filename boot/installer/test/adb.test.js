'use strict';

const assert = require('node:assert/strict');
const path = require('node:path');
const test = require('node:test');

const { parseDevices, resolveAdb, selectDevice, shellQuote } = require('../src/adb');

test('parseDevices reads serial and state from adb devices output', () => {
    const output = [
        'List of devices attached',
        'R58M1234ABC\tdevice',
        'emulator-5556\toffline',
        '',
    ].join('\r\n');
    assert.deepEqual(parseDevices(output), [
        { serial: 'R58M1234ABC', state: 'device' },
        { serial: 'emulator-5556', state: 'offline' },
    ]);
});

test('selectDevice picks the only online device', () => {
    const devices = [
        { serial: 'R58M1234ABC', state: 'device' },
        { serial: 'emulator-5556', state: 'offline' },
    ];
    assert.deepEqual(selectDevice(devices), { serial: 'R58M1234ABC', state: 'device' });
});

test('selectDevice rejects when no device is online', () => {
    assert.throws(
        () => selectDevice([{ serial: 'R58M1234ABC', state: 'unauthorized' }]),
        /没有在线的 adb 设备/,
    );
    assert.throws(() => selectDevice([]), /没有在线的 adb 设备/);
});

test('selectDevice rejects multiple online devices', () => {
    assert.throws(
        () => selectDevice([
            { serial: 'R58M1234ABC', state: 'device' },
            { serial: 'R58M5678DEF', state: 'device' },
        ]),
        (error) => {
            assert.match(error.message, /有多个在线 adb 设备/);
            assert.match(error.message, /R58M1234ABC/);
            assert.match(error.message, /R58M5678DEF/);
            return true;
        },
    );
});

test('resolveAdb searches the Android SDK before PATH', () => {
    const sdkAdb = path.join('C:\\sdk', 'platform-tools', 'adb.exe');
    const pathAdb = path.join('C:\\tools', 'adb.exe');
    const resolved = resolveAdb({
        env: { ANDROID_HOME: 'C:\\sdk', PATH: 'C:\\tools' },
        platform: 'win32',
        homeDir: 'C:\\Users\\test',
        fileExists: (candidate) => candidate === sdkAdb || candidate === pathAdb,
    });
    assert.equal(resolved, sdkAdb);
});

test('resolveAdb falls back to PATH entries', () => {
    const pathAdb = path.join('C:\\two', 'adb.exe');
    const resolved = resolveAdb({
        env: { PATH: ['C:\\one', 'C:\\two'].join(path.delimiter) },
        platform: 'win32',
        homeDir: 'C:\\Users\\test',
        fileExists: (candidate) => candidate === pathAdb,
    });
    assert.equal(resolved, pathAdb);
});

test('resolveAdb reports how to install adb when nothing is found', () => {
    assert.throws(
        () => resolveAdb({
            env: {},
            platform: 'linux',
            homeDir: '/home/test',
            fileExists: () => false,
        }),
        (error) => {
            assert.match(error.message, /找不到 adb/);
            assert.match(error.message, /ANDROID_HOME/);
            return true;
        },
    );
});

test('shellQuote keeps the device shell word literal', () => {
    assert.equal(shellQuote('plain/path-1.0'), 'plain/path-1.0');
    assert.equal(shellQuote('a b'), "'a b'");
    assert.equal(shellQuote("it's"), "'it'\\''s'");
    assert.equal(shellQuote(''), "''");
});
