'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');

const { STATUS_PATH, readStatus, waitForPhase } = require('../src/status');

function fakeAdb({ outputs = [], code = 0 }) {
    const adb = {
        commands: [],
        async shell(command) {
            adb.commands.push(command);
            const index = Math.min(adb.commands.length - 1, outputs.length - 1);
            const output = outputs.length === 0 ? '' : outputs[index];
            return { code, stdout: output, stderr: '' };
        },
    };
    return adb;
}

test('the status file lives in the state directory', () => {
    assert.equal(STATUS_PATH, '/data/local/tmp/tekit/state/state.json');
});

test('readStatus parses the bootstrap status and tolerates transient states', async () => {
    const valid = fakeAdb({ outputs: [JSON.stringify({ phase: 'app_installed', detail: null, updatedAt: 1 })] });
    assert.deepEqual(await readStatus(valid), { phase: 'app_installed', detail: null, updatedAt: 1 });

    assert.equal(await readStatus(fakeAdb({ outputs: [''] })), null);
    assert.equal(await readStatus(fakeAdb({ outputs: ['not json'] })), null);
    assert.equal(await readStatus(fakeAdb({ outputs: ['{"detail":null}'] })), null);
    assert.equal(await readStatus(fakeAdb({ outputs: ['{}'], code: 1 })), null);
    assert.equal(valid.commands[0], 'cat /data/local/tmp/tekit/state/state.json 2>/dev/null');
});

test('waitForPhase returns the accepted status and reports every change', async () => {
    const adb = fakeAdb({
        outputs: [
            '{"phase":"starting","detail":null,"updatedAt":1}',
            '{"phase":"starting","detail":null,"updatedAt":1}',
            '{"phase":"installing","detail":null,"updatedAt":2}',
            '{"phase":"complete","detail":null,"updatedAt":3}',
        ],
    });
    const seen = [];
    const status = await waitForPhase(adb, {
        accept: (value) => value.phase === 'complete',
        onStatus: (value) => seen.push(value.phase),
        timeoutMs: 100,
        pollIntervalMs: 1,
    });
    assert.equal(status.phase, 'complete');
    assert.deepEqual(seen, ['starting', 'installing', 'complete']);
});

test('waitForPhase awaits an async onStatus before accepting', async () => {
    const adb = fakeAdb({
        outputs: ['{"phase":"app_installed","detail":null,"updatedAt":1}'],
    });
    const order = [];
    const status = await waitForPhase(adb, {
        accept: (value) => value.phase === 'app_installed',
        onStatus: async () => {
            await new Promise((resolve) => setTimeout(resolve, 5));
            order.push('status-handled');
        },
        timeoutMs: 100,
        pollIntervalMs: 1,
    });
    order.push('returned');
    assert.equal(status.phase, 'app_installed');
    assert.deepEqual(order, ['status-handled', 'returned']);
});

test('waitForPhase returns the last observed status on timeout', async () => {
    const adb = fakeAdb({ outputs: ['{"phase":"network_checked","detail":"x","updatedAt":1}'] });
    const status = await waitForPhase(adb, {
        accept: () => false,
        timeoutMs: 20,
        pollIntervalMs: 1,
    });
    assert.equal(status.phase, 'network_checked');
    assert.equal(status.detail, 'x');
});

test('waitForPhase returns null when the file never appears', async () => {
    const status = await waitForPhase(fakeAdb({ outputs: [''] }), {
        accept: () => true,
        timeoutMs: 10,
        pollIntervalMs: 1,
    });
    assert.equal(status, null);
});
