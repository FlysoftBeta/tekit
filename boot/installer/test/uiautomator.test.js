'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');

const { ENGINEER_ACTIVITY } = require('../src/pipeline');
const { REMOTE_JAR, UI_COMMAND_CLASS, runBootstrap } = require('../src/uiautomator');

const BOOTSTRAP_COMMAND = 'sh /data/local/tmp/tekit/bootstrap.sh';

function fakeAdb({ runCode = 0, output = 'OK (1 test)', shellCode = 0 } = {}) {
    const adb = {
        runs: [],
        commands: [],
        async run(args) {
            adb.runs.push(args);
            return { code: runCode, stdout: runCode === 0 ? '' : 'boom', stderr: '' };
        },
        async shell(command) {
            adb.commands.push(command);
            return { code: shellCode, stdout: output, stderr: '' };
        },
    };
    return adb;
}

test('runBootstrap opens engineer mode and runs the helper with the bootstrap command', async () => {
    const adb = fakeAdb();
    const logs = [];
    await runBootstrap(adb, ENGINEER_ACTIVITY, BOOTSTRAP_COMMAND, (message) => logs.push(message));

    assert.deepEqual(adb.runs, [['shell', 'am', 'start', '-W', '-n', ENGINEER_ACTIVITY]]);
    assert.equal(adb.commands.length, 1);
    assert.match(adb.commands[0], /^uiautomator runtest \/data\/local\/tmp\/tekit\/ui\.jar /);
    assert.ok(adb.commands[0].includes(`-c ${UI_COMMAND_CLASS}`));
    assert.ok(adb.commands[0].includes(`-e command 'sh /data/local/tmp/tekit/bootstrap.sh'`));
    assert.equal(REMOTE_JAR, '/data/local/tmp/tekit/ui.jar');
});

test('runBootstrap fails when engineer mode cannot be opened', async () => {
    const adb = fakeAdb({ runCode: 1 });
    await assert.rejects(
        runBootstrap(adb, ENGINEER_ACTIVITY, BOOTSTRAP_COMMAND, () => {}),
        /无法打开工程模式/,
    );
    assert.equal(adb.commands.length, 0);
});

test('runBootstrap fails when the uiautomator test reports failures', async () => {
    await assert.rejects(
        runBootstrap(fakeAdb({ output: 'FAILURES!!!' }), ENGINEER_ACTIVITY, BOOTSTRAP_COMMAND, () => {}),
        /uiautomator failed/,
    );
    await assert.rejects(
        runBootstrap(fakeAdb({ output: 'INSTRUMENTATION_RESULT: shortMsg=x' }), ENGINEER_ACTIVITY, BOOTSTRAP_COMMAND, () => {}),
        /uiautomator failed/,
    );
});

test('runBootstrap fails on a non-zero uiautomator exit', async () => {
    await assert.rejects(
        runBootstrap(fakeAdb({ shellCode: 1 }), ENGINEER_ACTIVITY, BOOTSTRAP_COMMAND, () => {}),
        /uiautomator failed \(exit 1\)/,
    );
});
