'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const { adbLines, emulatorArguments, instrumentationCount, parseOptions } = require('./run');

test('parses Windows emulator console replies without changing the AVD name', () => {
    for (const newline of ['\n', '\r\n', '\r\r\n']) {
        assert.deepEqual(adbLines('tekit28_test' + newline + 'OK'), ['tekit28_test', 'OK']);
    }
});

const api28 = ['--avd', 'tekit28_test'];
const runner = 'app.tekit.daemon.test/androidx.test.runner.AndroidJUnitRunner';
const instrumentation = ['--test-apk', 'daemon-debug-androidTest.apk', '--runner', runner];

test('requires an explicitly selected test AVD and mode', () => {
    assert.throws(() => parseOptions(['--smoke']), /--avd/);
    assert.throws(() => parseOptions(['--avd', 'other', '--smoke']), /--avd/);
    assert.throws(() => parseOptions(api28), /--test-apk and --runner/);
    assert.throws(() => parseOptions([...api28, '--smoke', ...instrumentation]), /cannot be combined/);
    assert.equal(parseOptions([...api28, '--smoke']).api, '28');
    assert.equal(parseOptions(['--avd', 'tekit36', '--smoke']).api, '36');
});

test('accepts self-targeting instrumentation and an optional separate target', () => {
    assert.equal(parseOptions([...api28, ...instrumentation]).targetApk, undefined);
    const options = parseOptions([...api28, ...instrumentation, '--target-apk', 'target APK.apk']);
    assert.equal(options.targetApk, 'target APK.apk');
    assert.equal(options.testApk, 'daemon-debug-androidTest.apk');
    assert.equal(options.runner, runner);
    assert.throws(() => parseOptions([...api28, '--test-apk', 'test.apk', '--runner', 'x/y;id']), /component/);
    assert.throws(() => parseOptions([...api28, ...instrumentation, '--target-apk=']), /nonempty/);
});

test('accepts only bounded positive integer deadlines', () => {
    for (const value of ['0', '-2', '0.5', 'Infinity', '1801']) {
        assert.throws(() => parseOptions([...api28, '--smoke', `--boot-timeout=${value}`]), /1 to 1800/);
    }
    assert.equal(parseOptions([...api28, '--smoke', '--boot-timeout', '1']).bootTimeout, 1000);
    assert.equal(parseOptions([...api28, ...instrumentation, '--test-timeout', '2']).testTimeout, 2000);
});

test('launches a headless disposable instance at the reserved port', () => {
    assert.deepEqual(emulatorArguments('tekit36', 5562, 36124), [
        '-avd', 'tekit36', '-port', '5562', '-report-console', 'tcp:36124,max=5',
        '-read-only', '-no-snapshot', '-no-window', '-no-audio', '-no-boot-anim', '-gpu', 'software',
    ]);
});

test('boots Android 9 with its own temporary userdata image', () => {
    assert.deepEqual(emulatorArguments('tekit28_test', 5564, 36124, 'temporary data/userdata-qemu.img'), [
        '-avd', 'tekit28_test', '-port', '5564', '-report-console', 'tcp:36124,max=5',
        '-read-only', '-no-snapshot', '-no-window', '-no-audio', '-no-boot-anim', '-gpu', 'software',
        '-data', 'temporary data/userdata-qemu.img',
    ]);
});

function status(code, name = 'executes') {
    return [
        'INSTRUMENTATION_STATUS: class=app.tekit.daemon.SomeTest',
        `INSTRUMENTATION_STATUS: test=${name}`,
        `INSTRUMENTATION_STATUS_CODE: ${code}`,
    ].join('\r\n');
}

const summary = 'INSTRUMENTATION_RESULT: stream=\r\n\r\nTime: 0.02\r\n\r\nOK (1 test)\r\n\r\nINSTRUMENTATION_CODE: -1';

test('counts actual passing test completions alongside ignored tests', () => {
    assert.equal(instrumentationCount([
        status(1), status(0), status(-3, 'ignored'), status(-4, 'assumptionFailed'), summary,
    ].join('\r\n')), 1);
});

test('rejects no tests, ignored-only tests, an aborted runner, and an incomplete run', () => {
    assert.throws(() => instrumentationCount(summary.replace('1 test', '0 tests')), /at least one/);
    assert.throws(() => instrumentationCount(`${status(-3)}\r\n${summary}`), /at least one/);
    assert.throws(() => instrumentationCount(`${status(0)}\r\nINSTRUMENTATION_ABORTED: Process crashed`), /runner/);
    assert.throws(() => instrumentationCount(`${status(0)}\r\n${summary.replace('CODE: -1', 'CODE: 0')}`), /did not finish/);
    assert.throws(() => instrumentationCount(`${status(0)}\r\nINSTRUMENTATION_CODE: -1`), /did not finish/);
});

test('rejects failed test statuses despite a successful host process and final code', () => {
    assert.throws(() => instrumentationCount(`${status(-2)}\r\n${summary}`), /failed test/);
    assert.throws(() => instrumentationCount(`${status(-1)}\r\n${summary}`), /failed test/);
    assert.throws(() => instrumentationCount(`${status(0)}\r\nINSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\n${summary}`), /runner/);
});
