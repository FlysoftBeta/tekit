'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const {
    ADB_WAIT_TIMEOUT_SEC,
    DEPLOY_POLL_INTERVAL_MS,
    DEPLOY_RECORD_VERSION,
    DEPLOY_STARTING_DETAIL,
    DEPLOY_STARTING_PHASE,
    DEPLOY_TIMEOUT_SEC,
    REMOTE_APK,
    REMOTE_BACKUP_DIR,
    REMOTE_CURRENT_DIR,
    REMOTE_DEPLOY,
    REMOTE_DIR,
    FIRST_ATOMIC_DEPLOY_VERSION_CODE,
    REMOTE_INCOMING_DIR,
    REMOTE_PREVIOUS_DIR,
    REMOTE_ROOTD,
    REMOTE_SEED,
    REMOTE_STAGING_DIR,
    REMOTE_STATE_DIR,
    REMOTE_SYSTEMD,
    REMOTE_TOKEN,
    REMOTE_VERSION,
    STOP_STALE_TEKADBD_COMMAND,
    TEKADBD_MAIN,
    createDeployId,
    createToken,
    deployRecord,
    deviceAbi,
    prepareRemoteDir,
    readDeviceInfo,
    run,
    tekadbdStartCommand,
    updateArchivePath,
    waitForSingleDevice,
} = require('../src/pipeline');

const MANIFEST = {
    versionCode: 18,
    versionName: '0.16.2',
    apkMd5: 'a'.repeat(32),
    signature: 'b'.repeat(32),
};

const SYSTEMD_SCRIPT =
    '#!/system/bin/sh\n' +
    'main=app.tekit.daemon.daemon.TekdaemonMain\n' +
    '[ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }\n' +
    'exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk ' +
    '/system/bin --nice-name=teksystemd "$main" "$@"\n';

const DEPLOY_ID = 'd'.repeat(32);

const APP_CONFIG = {
    autoActivation: false,
    mocks: { teaManage: false, userStrategy: true, devStrategy: true, wobSite: true, appSite: true },
};

const PROPS = {
    'ro.serialno': 'SERIAL1',
    'ro.product.model': 'P60',
    'ro.product.manufacturer': 'iflytek',
    'ro.build.version.sdk': '33',
    'ro.product.cpu.abi': 'arm64-v8a',
};

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-test-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

/** A stand-in for a loaded update package; content is opaque to the push pipeline. */
function fakePackage(t, { abi = 'arm64-v8a', manifest = MANIFEST } = {}) {
    const dir = tempDir(t);
    const files = {
        apk: path.join(dir, 'tekit.apk'),
        rootd: path.join(dir, 'tekrootd'),
        systemd: path.join(dir, 'teksystemd'),
        version: path.join(dir, 'version.json'),
    };
    fs.writeFileSync(files.apk, 'apk-bytes');
    fs.writeFileSync(files.rootd, 'rootd-bytes');
    fs.writeFileSync(files.systemd, SYSTEMD_SCRIPT);
    fs.writeFileSync(files.version, `${JSON.stringify(manifest)}\n`);
    const state = { disposed: false };
    return {
        manifest,
        abi,
        files,
        get disposed() {
            return state.disposed;
        },
        dispose() {
            state.disposed = true;
        },
    };
}

class FakeAdb {
    constructor({ phases = [], files = {}, psNames = null } = {}) {
        this.serial = 'SERIAL1';
        this.phases = phases;
        this.files = files;
        this.psNames = psNames;
        this.started = false;
        this.startCommand = null;
        this.stateReads = 0;
        this.commands = [];
        this.pushes = [];
    }

    async getprop(name) {
        return PROPS[name] ?? '';
    }

    async run(args) {
        this.commands.push(`run ${args.join(' ')}`);
        return { code: 0, stdout: '', stderr: '' };
    }

    async push(local, remote) {
        if (!fs.existsSync(local)) {
            throw new Error(`local file is missing: ${local}`);
        }
        this.pushes.push({ local, remote, content: fs.readFileSync(local) });
        return { code: 0, stdout: '', stderr: '' };
    }

    stateAt() {
        if (this.phases.length === 0) {
            return null;
        }
        const index = Math.min(this.stateReads, this.phases.length - 1);
        this.stateReads += 1;
        const value = this.phases[index];
        return typeof value === 'string' ? { phase: value, detail: null } : value;
    }

    async shell(command) {
        this.commands.push(command);
        if (command.startsWith('nohup app_process')) {
            this.started = true;
            this.startCommand = command;
            return { code: 0, stdout: '', stderr: '' };
        }
        if (command === 'ps -A -o NAME') {
            if (this.psNames === null) {
                return { code: 0, stdout: '', stderr: '' };
            }
            return { code: 0, stdout: ['NAME', ...this.psNames].join('\n'), stderr: '' };
        }
        if (command.startsWith('cat ')) {
            const remote = command.slice('cat '.length).replace(/ 2>\/dev\/null$/, '');
            if (remote === REMOTE_DEPLOY && this.started) {
                const status = this.stateAt();
                if (status === null) {
                    return { code: 0, stdout: '', stderr: '' };
                }
                return {
                    code: 0,
                    stdout: JSON.stringify({ version: 4, deployId: status.deployId ?? DEPLOY_ID, deploy: null, status: { phase: status.phase, detail: status.detail, updatedAt: 1 } }),
                    stderr: '',
                };
            }
            if (this.files[remote] !== undefined) {
                return { code: 0, stdout: this.files[remote], stderr: '' };
            }
            return { code: 0, stdout: '', stderr: '' };
        }
        return { code: 0, stdout: '', stderr: '' };
    }
}

function fakeDiscovery(devices = [{ serial: 'SERIAL1', state: 'device' }]) {
    return { devices: async () => devices };
}

function pushed(fake, remote) {
    const found = fake.pushes.filter((entry) => entry.remote === remote);
    assert.equal(found.length, 1, `expected exactly one push for ${remote}`);
    return found[0].content;
}

async function runFixture(t, options = {}) {
    const updatePackage = options.updatePackage ?? fakePackage(t, options.package);
    const fake = new FakeAdb(options.fake);
    const logs = [];
    const status = await run({ appConfig: options.appConfig ?? APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        updatePackage,
        log: (message) => logs.push(message),
        pollIntervalMs: 1,
        deployId: DEPLOY_ID,
        ...options.run,
    });
    return { fake, logs, status, updatePackage };
}

test('timeouts, poll interval and the starting status are fixed', () => {
    assert.equal(ADB_WAIT_TIMEOUT_SEC, 120);
    assert.equal(DEPLOY_TIMEOUT_SEC, 1800);
    assert.equal(DEPLOY_POLL_INTERVAL_MS, 1000);
    assert.equal(DEPLOY_RECORD_VERSION, 4);
    assert.equal(DEPLOY_STARTING_PHASE, 'starting');
    assert.equal(DEPLOY_STARTING_DETAIL, 'installer deployed');
});

test('the deployment layout is the plan-016 release layout', () => {
    assert.equal(REMOTE_DIR, '/data/local/tmp/tekit');
    assert.equal(REMOTE_CURRENT_DIR, '/data/local/tmp/tekit/current');
    assert.equal(REMOTE_STAGING_DIR, '/data/local/tmp/tekit/staging');
    assert.equal(REMOTE_STATE_DIR, '/data/local/tmp/tekit/state');
    assert.equal(REMOTE_PREVIOUS_DIR, '/data/local/tmp/tekit/previous');
    assert.equal(REMOTE_BACKUP_DIR, '/data/local/tmp/tekit/state/backup');
    assert.equal(REMOTE_APK, '/data/local/tmp/tekit/current/tekit.apk');
    assert.equal(REMOTE_ROOTD, '/data/local/tmp/tekit/current/tekrootd');
    assert.equal(REMOTE_SYSTEMD, '/data/local/tmp/tekit/current/teksystemd');
    assert.equal(REMOTE_VERSION, '/data/local/tmp/tekit/current/version.json');
    assert.equal(REMOTE_TOKEN, '/data/local/tmp/tekit/state/token');
    assert.equal(REMOTE_DEPLOY, '/data/local/tmp/tekit/state/deploy.json');
    assert.equal(REMOTE_SEED, '/data/local/tmp/tekit/state/deploy-seed.json');
    assert.equal(REMOTE_INCOMING_DIR, '/data/local/tmp/tekit/incoming');
});

test('the update archive lives at <data>/installer/update.tar.zst', () => {
    const dataRoot = path.join('somewhere', 'deploy', 'data');
    assert.equal(updateArchivePath({ dataRoot }), path.join(path.resolve(dataRoot), 'installer', 'update.tar.zst'));
    assert.throws(() => updateArchivePath({}), /dataRoot/);
});

test('tekadbd is started detached from the pushed APK', () => {
    assert.equal(TEKADBD_MAIN, 'app.tekit.daemon.adbd.TekAdbdMain');
    assert.equal(
        tekadbdStartCommand(REMOTE_INCOMING_DIR),
        'nohup app_process -Djava.class.path=/data/local/tmp/tekit/incoming/tekit.apk ' +
        '/system/bin --nice-name=tekadbd app.tekit.daemon.adbd.TekAdbdMain ' +
        '</dev/null >/dev/null 2>&1 &',
    );
});

test('deployRecord is protocol.DeployRecord with the run id, appConfig and release', () => {
    assert.deepEqual(deployRecord(APP_CONFIG, MANIFEST, DEPLOY_ID, 1234), {
        version: 4,
        deployId: DEPLOY_ID,
        deploy: { appConfig: APP_CONFIG, release: MANIFEST },
        status: { phase: 'starting', detail: 'installer deployed', updatedAt: 1234 },
    });
    assert.deepEqual(
        deployRecord({ usbDebugging: true }, MANIFEST, DEPLOY_ID, 0).deploy,
        { appConfig: { usbDebugging: true }, release: MANIFEST },
    );
});

test('createDeployId is 32 random lowercase hex characters', () => {
    assert.match(createDeployId(), /^[0-9a-f]{32}$/);
    assert.notEqual(createDeployId(), createDeployId());
});

test('createToken is 32 random lowercase hex characters', () => {
    const first = createToken();
    const second = createToken();
    assert.match(first, /^[0-9a-f]{32}$/);
    assert.match(second, /^[0-9a-f]{32}$/);
    assert.notEqual(first, second);
});

test('deviceAbi only accepts arm64-v8a and x86_64', async () => {
    assert.equal(await deviceAbi(new FakeAdb()), 'arm64-v8a');
    const original = PROPS['ro.product.cpu.abi'];
    PROPS['ro.product.cpu.abi'] = 'armeabi-v7a';
    try {
        await assert.rejects(deviceAbi(new FakeAdb()), /ABI/);
    } finally {
        PROPS['ro.product.cpu.abi'] = original;
    }
});

test('readDeviceInfo reads the protocol.DeviceInfo fields', async () => {
    assert.deepEqual(await readDeviceInfo(new FakeAdb()), {
        serial: 'SERIAL1',
        model: 'P60',
        manufacturer: 'iflytek',
        sdkInt: 33,
    });
});

test('waitForSingleDevice binds the only online device', async () => {
    const device = await waitForSingleDevice(fakeDiscovery(), 100);
    assert.deepEqual(device, { serial: 'SERIAL1', state: 'device' });
    await assert.rejects(
        waitForSingleDevice(fakeDiscovery([
            { serial: 'A', state: 'device' },
            { serial: 'B', state: 'device' },
        ]), 100),
        /adb/,
    );
});

test('prepareRemoteDir creates a fresh incoming directory next to a running release', async () => {
    const fake = new FakeAdb();
    await prepareRemoteDir(fake, { releaseDir: REMOTE_INCOMING_DIR });
    const command = fake.commands.find((value) => value.startsWith('rm -rf'));
    assert.ok(command, 'incoming is recreated');
    assert.match(command, /^rm -rf \/data\/local\/tmp\/tekit\/incoming && mkdir -p \/data\/local\/tmp\/tekit\/incoming /);
    assert.ok(!command.includes(REMOTE_CURRENT_DIR), 'current/ is not touched');
    assert.match(command, /chmod 0755 \/data\/local\/tmp\/tekit\/incoming &/);
});

test('prepareRemoteDir creates the four directories with the documented modes', async () => {
    const fake = new FakeAdb();
    await prepareRemoteDir(fake);
    const command = fake.commands.find((value) => value.startsWith('mkdir -p'));
    assert.ok(command, 'mkdir command was issued');
    for (const directory of [REMOTE_CURRENT_DIR, REMOTE_STAGING_DIR, REMOTE_STATE_DIR, REMOTE_PREVIOUS_DIR]) {
        assert.ok(command.includes(directory), `mkdir includes ${directory}`);
    }
    assert.match(command, /chmod 0777 \/data\/local\/tmp\/tekit &/);
    assert.match(command, /chmod 0755 \/data\/local\/tmp\/tekit\/current &/);
    assert.match(command, /chmod 0777 \/data\/local\/tmp\/tekit\/staging \/data\/local\/tmp\/tekit\/state \/data\/local\/tmp\/tekit\/previous/);
    assert.deepEqual(fake.commands.filter((value) => value.startsWith('rm ')), []);
});

const PHASES = ['starting', 'launching', 'booting', 'network_checked', 'mdm_written', 'installing', 'app_installed', 'complete'];

const MODES = (releaseDir) => [
    [`${releaseDir}/tekit.apk`, '644'],
    [`${releaseDir}/tekrootd`, '755'],
    [`${releaseDir}/teksystemd`, '755'],
    [`${releaseDir}/version.json`, '644'],
    [REMOTE_TOKEN, '644'],
    [REMOTE_SEED, '644'],
];

function assertReplaced(fake, remote, mode) {
    assert.ok(fake.commands.includes(`chmod ${mode} ${remote}`), `chmod ${mode} ${remote}`);
    const removed = fake.commands.indexOf(`rm -f ${remote}`);
    assert.ok(removed >= 0, `rm -f ${remote}`);
    assert.ok(removed < fake.commands.indexOf(`chmod ${mode} ${remote}`), `${remote} is removed before the push`);
}

test('the first deployment pushes straight into current/ and seeds the record', async (t) => {
    const { fake, logs, status, updatePackage } = await runFixture(t, {
        fake: { phases: PHASES },
        run: { now: 777 },
    });

    assert.equal(status.phase, 'complete');
    assert.equal(pushed(fake, REMOTE_APK).toString(), 'apk-bytes');
    assert.equal(pushed(fake, REMOTE_ROOTD).toString(), 'rootd-bytes');
    assert.equal(pushed(fake, REMOTE_SYSTEMD).toString(), SYSTEMD_SCRIPT);
    assert.deepEqual(JSON.parse(pushed(fake, REMOTE_VERSION).toString('utf8')), MANIFEST);
    assert.match(pushed(fake, REMOTE_TOKEN).toString('utf8'), /^[0-9a-f]{32}$/);
    assert.deepEqual(
        JSON.parse(pushed(fake, REMOTE_SEED).toString('utf8')),
        deployRecord(APP_CONFIG, MANIFEST, DEPLOY_ID, 777),
    );
    assert.equal(updatePackage.disposed, true);

    // The seed appears last, after the payload (version.json closes it) and the token.
    assert.deepEqual(fake.pushes.map((entry) => entry.remote), [
        REMOTE_APK,
        REMOTE_ROOTD,
        REMOTE_SYSTEMD,
        REMOTE_VERSION,
        REMOTE_TOKEN,
        REMOTE_SEED,
    ]);
    for (const [remote, mode] of MODES(REMOTE_CURRENT_DIR)) {
        assertReplaced(fake, remote, mode);
    }
    assert.ok(fake.pushes.every((entry) => entry.remote !== REMOTE_DEPLOY), 'the installer never writes deploy.json');
    assert.ok(fake.commands.every((value) => !value.includes(REMOTE_INCOMING_DIR)));

    assert.equal(fake.startCommand, tekadbdStartCommand(REMOTE_CURRENT_DIR));
    assert.equal(fake.commands.filter((value) => value.startsWith('nohup app_process')).length, 1);
    assert.equal(fake.commands.filter((value) => value === STOP_STALE_TEKADBD_COMMAND).length, 1);
    assert.ok(fake.commands.every((value) => !value.includes('am start')));
    assert.ok(fake.commands.every((value) => !value.includes('uiautomator')));
    assert.deepEqual(fake.commands.filter((value) => value.includes(REMOTE_BACKUP_DIR)), []);

    assert.ok(logs.some((value) => value.includes('0.16.2')));
    for (const phase of PHASES.slice(1)) {
        assert.ok(logs.some((value) => value.includes(phase)), `phase ${phase} was logged`);
    }
});

test('a device with a release gets the new one in incoming/ and never has current/ rewritten', async (t) => {
    const { fake } = await runFixture(t, {
        fake: {
            phases: PHASES,
            files: {
                [REMOTE_VERSION]: JSON.stringify({ ...MANIFEST, versionCode: FIRST_ATOMIC_DEPLOY_VERSION_CODE }),
                [REMOTE_TOKEN]: 'e'.repeat(32),
            },
        },
        run: { now: 5 },
    });

    const incoming = (name) => `${REMOTE_INCOMING_DIR}/${name}`;
    assert.deepEqual(fake.pushes.map((entry) => entry.remote), [
        incoming('tekit.apk'),
        incoming('tekrootd'),
        incoming('teksystemd'),
        incoming('version.json'),
        REMOTE_SEED,
    ]);
    for (const [remote, mode] of MODES(REMOTE_INCOMING_DIR).filter(([remote]) => remote !== REMOTE_TOKEN)) {
        assertReplaced(fake, remote, mode);
    }
    assert.ok(
        fake.commands.every((value) => !value.includes(`${REMOTE_CURRENT_DIR}/`) || value.startsWith('cat ')),
        'only reads touch current/',
    );
    assert.ok(fake.commands.every((value) => !value.includes(REMOTE_TOKEN) || value.startsWith('cat ')), 'the token is kept');
    assert.deepEqual(
        JSON.parse(pushed(fake, REMOTE_SEED).toString('utf8')),
        deployRecord(APP_CONFIG, MANIFEST, DEPLOY_ID, 5),
    );
    assert.equal(fake.startCommand, tekadbdStartCommand(REMOTE_INCOMING_DIR));
    assert.ok(fake.commands.some((value) => value.startsWith(`rm -rf ${REMOTE_INCOMING_DIR} && mkdir -p`)));
});

async function deployOver(t, versionJson) {
    return runFixture(t, {
        fake: { phases: PHASES, files: { [REMOTE_VERSION]: versionJson } },
        run: { now: 5 },
    });
}

test('the first atomic deployment versionCode is 49', () => {
    assert.equal(FIRST_ATOMIC_DEPLOY_VERSION_CODE, 49);
});

for (const [name, versionCode] of [
    ['just below the first atomic release', FIRST_ATOMIC_DEPLOY_VERSION_CODE - 1],
    ['an old release', 17],
]) {
    test(`a device release ${name} is overwritten in current/ and tekadbd starts from it`, async (t) => {
        const { fake } = await deployOver(t, JSON.stringify({ ...MANIFEST, versionCode }));

        assert.equal(fake.pushes.at(-1).remote, REMOTE_SEED);
        assert.equal(fake.pushes[3].remote, REMOTE_VERSION, 'version.json closes the payload');
        assert.ok(fake.pushes.every((entry) => !entry.remote.startsWith(REMOTE_INCOMING_DIR)));
        assert.ok(fake.commands.every((value) => !value.includes(REMOTE_INCOMING_DIR)));
        assert.equal(fake.startCommand, tekadbdStartCommand(REMOTE_CURRENT_DIR));
    });
}

test('a device release above the first atomic release uses incoming/', async (t) => {
    const { fake } = await deployOver(t, JSON.stringify({ ...MANIFEST, versionCode: FIRST_ATOMIC_DEPLOY_VERSION_CODE + 5 }));

    assert.equal(fake.startCommand, tekadbdStartCommand(REMOTE_INCOMING_DIR));
});

for (const [name, text] of [
    ['not JSON', '{broken'],
    ['without versionCode', JSON.stringify({ versionName: 'x' })],
    ['with a non-integer versionCode', JSON.stringify({ versionCode: '60' })],
]) {
    test(`a device version.json ${name} is an incomplete release and current/ is written directly`, async (t) => {
        const { fake } = await deployOver(t, text);

        assert.equal(fake.startCommand, tekadbdStartCommand(REMOTE_CURRENT_DIR));
        assert.ok(fake.commands.every((value) => !value.includes(REMOTE_INCOMING_DIR)));
    });
}

test('run refuses an update package built for a different ABI', async (t) => {
    const updatePackage = fakePackage(t, { abi: 'x86_64' });
    const fake = new FakeAdb({ phases: ['complete'] });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        updatePackage,
        log: () => {},
        pollIntervalMs: 1,
        deployId: DEPLOY_ID,
    }), /arm64-v8a/);
    assert.equal(updatePackage.disposed, true);
    assert.deepEqual(fake.pushes, []);
});

test('run backs up an existing deploy record before tekadbd replaces it', async (t) => {
    const { fake } = await runFixture(t, {
        fake: {
            phases: ['complete'],
            files: { [REMOTE_DEPLOY]: '{"version":1,"deploy":null,"status":{"phase":"complete"}}' },
        },
        run: { now: 4242 },
    });
    const backup = `${REMOTE_BACKUP_DIR}/installer-4242`;
    assert.ok(fake.commands.includes(
        `mkdir -p ${backup} && cp ${REMOTE_DEPLOY} ${backup}/deploy.json`,
    ));
    assert.deepEqual(
        JSON.parse(pushed(fake, REMOTE_SEED).toString('utf8')),
        deployRecord(APP_CONFIG, MANIFEST, DEPLOY_ID, 4242),
    );
});

test('run keeps a token that survived a previous deployment untouched', async (t) => {
    const existing = 'c'.repeat(32);
    const { fake } = await runFixture(t, {
        fake: { phases: ['complete'], files: { [REMOTE_TOKEN]: existing } },
    });
    assert.deepEqual(fake.pushes.filter((entry) => entry.remote === REMOTE_TOKEN), []);
});

test('run generates a new token when the device token is missing or invalid', async (t) => {
    const { fake } = await runFixture(t, {
        fake: { phases: ['complete'], files: { [REMOTE_TOKEN]: 'not-a-token' } },
    });
    assert.match(pushed(fake, REMOTE_TOKEN).toString('utf8'), /^[0-9a-f]{32}$/);
});

test('run fails with the deploy detail when the status reports failed', async (t) => {
    const updatePackage = fakePackage(t);
    const fake = new FakeAdb({
        phases: ['starting', { phase: 'failed', detail: 'silentInstall returned -1' }],
    });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        updatePackage,
        log: () => {},
        pollIntervalMs: 1,
        deployId: DEPLOY_ID,
    }), /silentInstall returned -1/);
});

test('run times out while the deployment stays in a running phase', async (t) => {
    const updatePackage = fakePackage(t);
    const fake = new FakeAdb({ phases: ['starting'] });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        updatePackage,
        log: () => {},
        pollIntervalMs: 1,
        deployId: DEPLOY_ID,
        deployTimeoutMs: 40,
    }), /超时/);
});

test('run times out when deploy.json never appears', async (t) => {
    const updatePackage = fakePackage(t);
    const fake = new FakeAdb({ phases: [] });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        updatePackage,
        log: () => {},
        pollIntervalMs: 1,
        deployId: DEPLOY_ID,
        deployTimeoutMs: 40,
    }), /deploy\.json/);
});

test('run aborts a starting record when tekadbd is gone and appends the device snapshot', async (t) => {
    const updatePackage = fakePackage(t);
    const fake = new FakeAdb({ phases: ['starting'], psNames: ['init', 'teksystemd'] });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        updatePackage,
        log: () => {},
        pollIntervalMs: 1,
        deployId: DEPLOY_ID,
        deployTimeoutMs: 10_000,
    }), (error) => {
        assert.match(error.message, /tekadbd 已退出/);
        assert.match(error.message, /设备现场/);
        return true;
    });
});

test('run ignores the record of another run until the seed is adopted', async (t) => {
    const updatePackage = fakePackage(t);
    const fake = new FakeAdb({ phases: [{ phase: 'complete', deployId: 'e'.repeat(32) }] });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        updatePackage,
        log: () => {},
        pollIntervalMs: 1,
        deployId: DEPLOY_ID,
        deployTimeoutMs: 40,
    }), /本次部署.*deploy\.json/);
});

test('run aborts when tekadbd is gone before it adopted the seed', async (t) => {
    const updatePackage = fakePackage(t);
    const fake = new FakeAdb({ phases: [], psNames: ['init', 'teksystemd'] });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        updatePackage,
        log: () => {},
        pollIntervalMs: 1,
        deployId: DEPLOY_ID,
        deployTimeoutMs: 10_000,
    }), /tekadbd 已退出，部署记录种子没有被采纳/);
});
