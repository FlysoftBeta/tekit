'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const { main, printFailure, printSuccess } = require('../index');

function capture(stream, callback) {
    const chunks = [];
    const original = console[stream];
    console[stream] = (...args) => chunks.push(args.join(' '));
    try {
        callback();
    } finally {
        console[stream] = original;
    }
    return chunks.join('\n');
}

test('prints the failure report to stderr without a diagnostics directory', () => {
    const run = {
        failedPhase: 'daemon',
        error: 'tekit-daemon is not running after 120s.',
        errorStack: undefined,
        bootstrapLog: null,
        logcat: {
            ok: true,
            total: 2,
            lines: [
                '01-01 00:00:01.000  100  200 I ActivityManager: Start proc 4242:tekit-daemon',
                '01-01 00:00:01.010  100  200 E AndroidRuntime: FATAL EXCEPTION: main',
            ],
        },
    };

    const text = capture('error', () => printFailure({ run }));

    assert.match(text, /installer: failed at daemon/);
    assert.match(text, /tekit-daemon is not running after 120s\./);
    assert.match(text, /installer: logcat \(last 2 of 2 matching lines, logcat -d -v threadtime -t 4000\):/);
    assert.match(text, /ActivityManager: Start proc 4242:tekit-daemon/);
    assert.match(text, /AndroidRuntime: FATAL EXCEPTION: main/);
    assert.doesNotMatch(text, /diagnostics|summary\.json|\.png|\.xml|\.txt/);
});

test('prints the helper output and an unavailable logcat notice on failure', () => {
    const run = {
        failedPhase: 'bootstrap',
        error: 'the bootstrap helper failed (exit 1).',
        errorStack: undefined,
        bootstrapLog: '$ adb -s SER1 shell ...\nexit: 1\n\n--- stderr ---\nbootstrap exploded',
        logcat: { ok: false, lines: [], total: 0, note: 'adb shell timed out' },
    };

    const text = capture('error', () => printFailure({ run }));

    assert.match(text, /installer: failed at bootstrap/);
    assert.match(text, /installer: helper output:/);
    assert.match(text, /bootstrap exploded/);
    assert.match(text, /installer: logcat unavailable: adb shell timed out/);
});

test('prints the success summary without a diagnostics path', () => {
    const run = {
        serial: 'SER1',
        versionName: 'tekit',
        versionCode: 110,
        productVersion: '3.0.0',
        profileUserId: 10,
        daemonPid: 4242,
    };

    const text = capture('log', () => printSuccess(run));

    assert.match(text, /installer: Primary deployed on SER1/);
    assert.match(text, /^  app\.tekit 3\.0\.0 \(versionCode 110\)$/m);
    assert.match(text, /managed profile user 10/);
    assert.match(text, /tekit-daemon pid 4242 observed by name; daemon session status unknown/);
    assert.doesNotMatch(text, /summary|diagnostics/);
});

test('prints the deployed product version and daemon assistance failure', () => {
    const run = {
        serial: 'SER1',
        versionName: 'tekit',
        versionCode: 110,
        productVersion: '3.1.4',
        profileUserId: 10,
        daemonPid: null,
        daemonAssist: 'failed',
    };

    const text = capture('log', () => printSuccess(run));

    assert.match(text, /installer: Primary deployed on SER1/);
    assert.match(text, /^  app\.tekit 3\.1\.4 \(versionCode 110\)$/m);
    assert.match(text, /daemon assistance failed; daemon session status unknown/);
});

test('main reports an interrupted run without adding a process signal listener', async (t) => {
    const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-cli-test-'));
    t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
    const config = path.join(directory, 'installer.json');
    fs.writeFileSync(config, JSON.stringify({ apk: path.join(directory, 'unused.apk') }));
    const controller = new AbortController();
    controller.abort();
    const signals = process.listenerCount('SIGINT');
    const errors = [];
    t.mock.method(console, 'log', () => {});
    t.mock.method(console, 'error', (line) => errors.push(line));

    assert.equal(await main(['--config', config], controller.signal), 130);
    assert.match(errors.join('\n'), /installer: interrupted at device/);
    assert.equal(process.listenerCount('SIGINT'), signals);
});
