'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');

const { collectDiagnostics, isTekadbdRunning } = require('../src/diagnostics');

/** adb stand-in that answers the diagnostic commands from a table. */
function fakeAdb(answers) {
    return {
        async shell(command) {
            const answer = answers[command];
            if (answer === undefined) {
                return { code: 1, stdout: '', stderr: 'unknown command' };
            }
            return { code: 0, stdout: answer, stderr: '' };
        },
    };
}

test('isTekadbdRunning reads the process name table', async () => {
    const alive = fakeAdb({ 'ps -A -o NAME': 'NAME\ninit\ntekadbd\nteksystemd' });
    assert.equal(await isTekadbdRunning(alive), true);

    const dead = fakeAdb({ 'ps -A -o NAME': 'NAME\ninit\nteksystemd' });
    assert.equal(await isTekadbdRunning(dead), false);

    const unknown = fakeAdb({ 'ps -A -o NAME': '' });
    assert.equal(await isTekadbdRunning(unknown), true);
});

test('collectDiagnostics keeps the deploy record, tekit processes and matching log lines', async () => {
    const adb = fakeAdb({
        'cat /data/local/tmp/tekit/state/deploy.json 2>/dev/null':
            '{"version":1,"deploy":null,"status":{"phase":"failed","detail":"x"}}',
        'ps -A -o USER,PID,PPID,NAME':
            'USER PID PPID NAME\nsystem 1 0 init\nroot 999 1 tekrootd\nsystem 1000 1 teksystemd',
        'logcat -d -v threadtime -t 1500':
            '11-28 19:54:21.452 10943 10943 D : cmd_services:main: created\n' +
            '11-28 19:54:21.500 1 1 I unrelated: noise\n' +
            '11-28 19:54:21.552 10943 10944 D : cmd_services:exec_cmd: tid[0] exist',
    });
    const snapshot = await collectDiagnostics(adb);
    assert.match(snapshot, /deploy\.json: \{"version":1/);
    assert.match(snapshot, /tekrootd/);
    assert.match(snapshot, /teksystemd/);
    assert.doesNotMatch(snapshot, /init\b/);
    assert.match(snapshot, /cmd_services:main: created/);
    assert.doesNotMatch(snapshot, /unrelated: noise/);
});

test('collectDiagnostics shows a seed that was not adopted', async () => {
    const adb = fakeAdb({
        'cat /data/local/tmp/tekit/state/deploy-seed.json 2>/dev/null': '{"version":4,"deployId":"x"}',
    });
    assert.match(await collectDiagnostics(adb), /deploy-seed\.json（tekadbd 尚未采纳）: \{"version":4/);
});

test('collectDiagnostics omits empty sections', async () => {
    const adb = fakeAdb({
        'cat /data/local/tmp/tekit/state/deploy.json 2>/dev/null': '',
        'ps -A -o USER,PID,PPID,NAME': 'USER PID PPID NAME\nsystem 1 0 init',
        'logcat -d -v threadtime -t 1500': '11-28 19:54:21.500 1 1 I unrelated: noise',
    });
    assert.equal(await collectDiagnostics(adb), '');
});
