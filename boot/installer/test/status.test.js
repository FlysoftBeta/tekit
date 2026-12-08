'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');

const {
    DEFAULT_POLL_INTERVAL_MS,
    DEPLOY_PATH,
    PHASE_COMPLETE,
    PHASE_FAILED,
    PHASE_STARTING,
    RUNNING_PHASES,
    parseDeployStatus,
    readDeployStatus,
    waitForDeployStatus,
} = require('../src/status');

const ID = 'a'.repeat(32);

function deploy(status) {
    return JSON.stringify({
        version: 4,
        deployId: status.deployId ?? ID,
        deploy: null,
        status: { phase: status.phase, detail: status.detail ?? null, updatedAt: 1 },
    });
}

function fakeAdb({ outputs = [], code = 0 } = {}) {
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

test('the deploy record lives at state/deploy.json and is polled every second', () => {
    assert.equal(DEPLOY_PATH, '/data/local/tmp/tekit/state/deploy.json');
    assert.equal(DEFAULT_POLL_INTERVAL_MS, 1000);
});

test('the running phase set matches protocol.DeployPhase', () => {
    assert.deepEqual([...RUNNING_PHASES].sort(), [
        'app_installed',
        'booting',
        'installing',
        'launching',
        'mdm_written',
        'network_checked',
        'starting',
    ]);
    assert.equal(PHASE_STARTING, 'starting');
    assert.equal(PHASE_COMPLETE, 'complete');
    assert.equal(PHASE_FAILED, 'failed');
});

test('readDeployStatus parses the status and tolerates transient states', async () => {
    const valid = fakeAdb({ outputs: [deploy({ phase: 'app_installed' })] });
    assert.deepEqual(await readDeployStatus(valid, ID), {
        deployId: ID,
        phase: 'app_installed',
        detail: null,
        updatedAt: 1,
    });

    assert.equal(await readDeployStatus(fakeAdb({ outputs: [''] }), ID), null);
    assert.equal(await readDeployStatus(fakeAdb({ outputs: ['not json'] }), ID), null);
    assert.equal(await readDeployStatus(fakeAdb({ outputs: ['{"deploy":null}'] }), ID), null);
    assert.equal(await readDeployStatus(fakeAdb({ outputs: ['{"status":{}}'] }), ID), null);
    assert.equal(await readDeployStatus(fakeAdb({ outputs: ['[]'] }), ID), null);
    assert.equal(await readDeployStatus(fakeAdb({ outputs: [deploy({ phase: 'complete' })], code: 1 }), ID), null);
    assert.equal(valid.commands[0], 'cat /data/local/tmp/tekit/state/deploy.json 2>/dev/null');
});

test('parseDeployStatus defaults a missing detail and updatedAt to null', () => {
    assert.deepEqual(parseDeployStatus('{"deployId":"x","status":{"phase":"launching"}}'), {
        deployId: 'x',
        phase: 'launching',
        detail: null,
        updatedAt: null,
    });
    assert.deepEqual(parseDeployStatus('{"deployId":"x","status":{"phase":"failed","detail":"boom","updatedAt":7}}'), {
        deployId: 'x',
        phase: 'failed',
        detail: 'boom',
        updatedAt: 7,
    });
    assert.equal(parseDeployStatus('null'), null);
});

test('waitForDeployStatus reports every change once and returns complete', async () => {
    const adb = fakeAdb({
        outputs: [
            deploy({ phase: 'starting' }),
            deploy({ phase: 'starting' }),
            deploy({ phase: 'installing' }),
            deploy({ phase: 'complete' }),
        ],
    });
    const seen = [];
    const status = await waitForDeployStatus(adb, {
        deployId: ID,
        timeoutMs: 100,
        pollIntervalMs: 1,
        onStatus: (value) => seen.push(value.phase),
    });
    assert.equal(status.phase, 'complete');
    assert.deepEqual(seen, ['starting', 'installing', 'complete']);
});

test('waitForDeployStatus keeps waiting through every running phase', async () => {
    const running = ['starting', 'launching', 'booting', 'network_checked', 'mdm_written', 'installing', 'app_installed'];
    const adb = fakeAdb({ outputs: [...running.map((phase) => deploy({ phase })), deploy({ phase: 'complete' })] });
    const seen = [];
    const status = await waitForDeployStatus(adb, {
        deployId: ID,
        timeoutMs: 100,
        pollIntervalMs: 1,
        onStatus: (value) => seen.push(value.phase),
    });
    assert.equal(status.phase, 'complete');
    assert.deepEqual(seen, [...running, 'complete']);
});

test('waitForDeployStatus throws the failed detail', async () => {
    const adb = fakeAdb({
        outputs: [deploy({ phase: 'starting' }), deploy({ phase: 'failed', detail: 'silentInstall returned -1' })],
    });
    await assert.rejects(waitForDeployStatus(adb, { deployId: ID, timeoutMs: 100, pollIntervalMs: 1 }), /silentInstall returned -1/);
});

test('waitForDeployStatus rejects an unknown phase', async () => {
    const adb = fakeAdb({ outputs: [deploy({ phase: 'bogus', detail: 'from another version' })] });
    await assert.rejects(
        waitForDeployStatus(adb, { deployId: ID, timeoutMs: 100, pollIntervalMs: 1 }),
        /未知部署阶段 bogus：from another version/,
    );
});

test('waitForDeployStatus awaits an async onStatus before accepting', async () => {
    const adb = fakeAdb({ outputs: [deploy({ phase: 'complete' })] });
    const order = [];
    const status = await waitForDeployStatus(adb, {
        deployId: ID,
        timeoutMs: 100,
        pollIntervalMs: 1,
        onStatus: async () => {
            await new Promise((resolve) => setTimeout(resolve, 5));
            order.push('status-handled');
        },
    });
    order.push('returned');
    assert.equal(status.phase, 'complete');
    assert.deepEqual(order, ['status-handled', 'returned']);
});

test('waitForDeployStatus reports the last phase on timeout', async () => {
    const adb = fakeAdb({ outputs: [deploy({ phase: 'network_checked', detail: 'x' })] });
    await assert.rejects(
        waitForDeployStatus(adb, { deployId: ID, timeoutMs: 20, pollIntervalMs: 1 }),
        /超时.*network_checked：x/,
    );
});

test('waitForDeployStatus reports a record that never appears', async () => {
    await assert.rejects(
        waitForDeployStatus(fakeAdb({ outputs: [''] }), { deployId: ID, timeoutMs: 10, pollIntervalMs: 1 }),
        /deploy\.json/,
    );
});

test('waitForDeployStatus requires a positive timeout', async () => {
    await assert.rejects(waitForDeployStatus(fakeAdb(), { deployId: ID, timeoutMs: 0 }), /timeoutMs/);
});

test('readDeployStatus only returns the record of the asked run', async () => {
    const other = fakeAdb({ outputs: [deploy({ phase: 'failed', detail: 'old', deployId: 'b'.repeat(32) })] });
    assert.equal(await readDeployStatus(other, ID), null);
    assert.equal(await readDeployStatus(fakeAdb({ outputs: ['{"status":{"phase":"complete"}}'] }), ID), null);
});
