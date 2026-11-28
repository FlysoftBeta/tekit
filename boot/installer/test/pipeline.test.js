'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const zlib = require('node:zlib');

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
    REMOTE_PREVIOUS_DIR,
    REMOTE_ROOTD,
    REMOTE_STAGING_DIR,
    REMOTE_STATE_DIR,
    REMOTE_SYSTEMD,
    REMOTE_TOKEN,
    REMOTE_VERSION,
    TEKADBD_MAIN,
    TEKADBD_START_COMMAND,
    createToken,
    deployRecord,
    deviceAbi,
    extractApkEntry,
    prepareRemoteDir,
    readDeviceInfo,
    releaseManifest,
    run,
    teksystemdScript,
    waitForSingleDevice,
} = require('../src/pipeline');

const ANALYSIS = {
    versionCode: 16,
    versionName: '0.16.0',
    size: 4096,
    md5: 'a'.repeat(32),
    signature: 'b'.repeat(32),
};

const APP_CONFIG = {
    catalogs: ['https://catalog.example/api/v1/manifest'],
    download: { scheme: 'http', host: 'dl.example', pathPrefix: '/apk/' },
    mitm: { certs: [{ hostPattern: '*.changyan.com', pem: 'PEM' }] },
    mocks: { teaManage: false, userStrategy: true, devStrategy: true, wobSite: true, appSite: true },
};

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-test-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

// Minimal ZIP writer: the installer only needs the rootd asset, not a valid APK.
function makeZip(entries) {
    const localParts = [];
    const centralParts = [];
    let offset = 0;
    for (const entry of entries) {
        const name = Buffer.from(entry.name, 'utf8');
        const data = Buffer.from(entry.data);
        const method = entry.method ?? 8;
        const payload = method === 8 ? zlib.deflateRawSync(data) : data;

        const local = Buffer.alloc(30);
        local.writeUInt32LE(0x04034b50, 0);
        local.writeUInt16LE(20, 4);
        local.writeUInt16LE(0, 6);
        local.writeUInt16LE(method, 8);
        local.writeUInt32LE(0, 10);
        local.writeUInt32LE(0, 14);
        local.writeUInt32LE(payload.length, 18);
        local.writeUInt32LE(data.length, 22);
        local.writeUInt16LE(name.length, 26);
        local.writeUInt16LE(0, 28);
        localParts.push(Buffer.concat([local, name, payload]));

        const central = Buffer.alloc(46);
        central.writeUInt32LE(0x02014b50, 0);
        central.writeUInt16LE(20, 4);
        central.writeUInt16LE(20, 6);
        central.writeUInt16LE(0, 8);
        central.writeUInt16LE(method, 10);
        central.writeUInt32LE(0, 12);
        central.writeUInt32LE(0, 16);
        central.writeUInt32LE(payload.length, 20);
        central.writeUInt32LE(data.length, 24);
        central.writeUInt16LE(name.length, 28);
        central.writeUInt16LE(0, 30);
        central.writeUInt16LE(0, 32);
        central.writeUInt16LE(0, 34);
        central.writeUInt16LE(0, 36);
        central.writeUInt32LE(0, 38);
        central.writeUInt32LE(offset, 42);
        centralParts.push(Buffer.concat([central, name]));

        offset += localParts[localParts.length - 1].length;
    }
    const centralDirectory = Buffer.concat(centralParts);
    const eocd = Buffer.alloc(22);
    eocd.writeUInt32LE(0x06054b50, 0);
    eocd.writeUInt16LE(centralParts.length, 8);
    eocd.writeUInt16LE(centralParts.length, 10);
    eocd.writeUInt32LE(centralDirectory.length, 12);
    eocd.writeUInt32LE(offset, 16);
    return Buffer.concat([...localParts, centralDirectory, eocd]);
}

const PROPS = {
    'ro.serialno': 'SERIAL1',
    'ro.product.model': 'P60',
    'ro.product.manufacturer': 'iflytek',
    'ro.build.version.sdk': '33',
    'ro.product.cpu.abi': 'arm64-v8a',
};

class FakeAdb {
    constructor({ phases = [], files = {} } = {}) {
        this.serial = 'SERIAL1';
        this.phases = phases;
        this.files = files;
        this.started = false;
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
        if (command === TEKADBD_START_COMMAND) {
            this.started = true;
            return { code: 0, stdout: '', stderr: '' };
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
                    stdout: JSON.stringify({ version: 1, deploy: null, status: { ...status, updatedAt: 1 } }),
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

function apkFixture(dir) {
    const apk = path.join(dir, 'tekit.apk');
    fs.writeFileSync(apk, makeZip([
        { name: 'AndroidManifest.xml', data: 'injected analysis is used instead', method: 0 },
        { name: 'assets/tekrootd/arm64-v8a/tekrootd', data: Buffer.from('rootd-binary') },
        { name: 'assets/tekrootd/x86_64/tekrootd', data: Buffer.from('rootd-x86') },
    ]));
    return apk;
}

function pushed(fake, remote) {
    const found = fake.pushes.filter((entry) => entry.remote === remote);
    assert.equal(found.length, 1, `expected exactly one push for ${remote}`);
    return found[0].content;
}

async function runFixture(t, options = {}) {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const logs = [];
    const fake = new FakeAdb(options.fake);
    const status = await run({ appConfig: options.appConfig ?? APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        log: (message) => logs.push(message),
        pollIntervalMs: 1,
        ...options.run,
    });
    return { fake, logs, status, apk };
}

test('timeouts, poll interval and the starting status are fixed', () => {
    assert.equal(ADB_WAIT_TIMEOUT_SEC, 120);
    assert.equal(DEPLOY_TIMEOUT_SEC, 1800);
    assert.equal(DEPLOY_POLL_INTERVAL_MS, 1000);
    assert.equal(DEPLOY_RECORD_VERSION, 1);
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
});

test('teksystemd dispatches boot|daemon and execs the Kotlin entrypoint', () => {
    assert.equal(
        teksystemdScript(),
        '#!/system/bin/sh\n' +
        'main=app.tekit.daemon.daemon.TekdaemonMain\n' +
        '[ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }\n' +
        'exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk ' +
        '/system/bin --nice-name=teksystemd "$main" "$@"\n',
    );
});

test('tekadbd is started detached from the pushed APK', () => {
    assert.equal(TEKADBD_MAIN, 'app.tekit.daemon.adbd.TekAdbdMain');
    assert.equal(
        TEKADBD_START_COMMAND,
        'nohup app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk ' +
        '/system/bin --nice-name=tekadbd app.tekit.daemon.adbd.TekAdbdMain ' +
        '</dev/null >/dev/null 2>&1 &',
    );
});

test('deployRecord is protocol.DeployRecord with the installer appConfig', () => {
    assert.deepEqual(deployRecord(APP_CONFIG, 1234), {
        version: 1,
        deploy: { appConfig: APP_CONFIG },
        status: { phase: 'starting', detail: 'installer deployed', updatedAt: 1234 },
    });
    assert.deepEqual(deployRecord({ catalogs: [] }, 0).deploy, { appConfig: { catalogs: [] } });
});

test('releaseManifest is protocol.ReleaseManifest and rejects an unsigned APK', () => {
    assert.deepEqual(releaseManifest(ANALYSIS), {
        versionCode: 16,
        versionName: '0.16.0',
        apkMd5: ANALYSIS.md5,
        signature: ANALYSIS.signature,
    });
    assert.throws(() => releaseManifest({ ...ANALYSIS, signature: null }), /签名/);
});

test('createToken is 32 random lowercase hex characters', () => {
    const first = createToken();
    const second = createToken();
    assert.match(first, /^[0-9a-f]{32}$/);
    assert.match(second, /^[0-9a-f]{32}$/);
    assert.notEqual(first, second);
});

test('extractApkEntry reads deflated and stored ZIP entries', (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    assert.equal(extractApkEntry(apk, 'assets/tekrootd/arm64-v8a/tekrootd').toString(), 'rootd-binary');
    assert.equal(extractApkEntry(apk, 'assets/tekrootd/x86_64/tekrootd').toString(), 'rootd-x86');
    assert.equal(
        extractApkEntry(apk, 'AndroidManifest.xml').toString(),
        'injected analysis is used instead',
    );
    assert.throws(() => extractApkEntry(apk, 'assets/tekrootd/armeabi/tekrootd'), /APK/);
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

test('run pushes the release, the token and the deploy record, then waits for complete', async (t) => {
    const { fake, logs, status, apk } = await runFixture(t, {
        fake: {
            phases: ['starting', 'launching', 'network_checked', 'mdm_written', 'installing', 'app_installed', 'complete'],
        },
        run: { now: 777 },
    });

    assert.equal(status.phase, 'complete');
    assert.deepEqual(pushed(fake, REMOTE_APK), fs.readFileSync(apk));
    assert.equal(pushed(fake, REMOTE_ROOTD).toString(), 'rootd-binary');
    assert.equal(pushed(fake, REMOTE_SYSTEMD).toString(), teksystemdScript());
    assert.deepEqual(JSON.parse(pushed(fake, REMOTE_VERSION).toString('utf8')), releaseManifest(ANALYSIS));
    assert.match(pushed(fake, REMOTE_TOKEN).toString('utf8'), /^[0-9a-f]{32}$/);
    assert.deepEqual(
        JSON.parse(pushed(fake, REMOTE_DEPLOY).toString('utf8')),
        deployRecord(APP_CONFIG, 777),
    );

    // The deploy record appears last, after the payload and the token.
    assert.deepEqual(fake.pushes.map((entry) => entry.remote), [
        REMOTE_APK,
        REMOTE_ROOTD,
        REMOTE_SYSTEMD,
        REMOTE_VERSION,
        REMOTE_TOKEN,
        REMOTE_DEPLOY,
    ]);
    for (const [remote, mode] of [
        [REMOTE_APK, '644'],
        [REMOTE_ROOTD, '755'],
        [REMOTE_SYSTEMD, '755'],
        [REMOTE_VERSION, '644'],
        [REMOTE_TOKEN, '644'],
        [REMOTE_DEPLOY, '644'],
    ]) {
        assert.ok(fake.commands.includes(`chmod ${mode} ${remote}`), `chmod ${mode} ${remote}`);
    }

    assert.equal(fake.commands.filter((value) => value === TEKADBD_START_COMMAND).length, 1);
    assert.ok(fake.commands.every((value) => !value.includes('am start')));
    assert.ok(fake.commands.every((value) => !value.includes('uiautomator')));
    assert.deepEqual(fake.commands.filter((value) => value.includes(REMOTE_BACKUP_DIR)), []);

    for (const phase of ['launching', 'network_checked', 'mdm_written', 'installing', 'app_installed', 'complete']) {
        assert.ok(logs.some((value) => value.includes(phase)), `phase ${phase} was logged`);
    }
});

test('run backs up an existing deploy record before overwriting it', async (t) => {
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
    assert.deepEqual(JSON.parse(pushed(fake, REMOTE_DEPLOY).toString('utf8')), deployRecord(APP_CONFIG, 4242));
});

test('run reuses a token that survived a previous deployment', async (t) => {
    const existing = 'c'.repeat(32);
    const { fake } = await runFixture(t, {
        fake: { phases: ['complete'], files: { [REMOTE_TOKEN]: existing } },
    });
    assert.equal(pushed(fake, REMOTE_TOKEN).toString('utf8'), existing);
});

test('run generates a new token when the device token is missing or invalid', async (t) => {
    const { fake } = await runFixture(t, {
        fake: { phases: ['complete'], files: { [REMOTE_TOKEN]: 'not-a-token' } },
    });
    assert.match(pushed(fake, REMOTE_TOKEN).toString('utf8'), /^[0-9a-f]{32}$/);
});

test('run fails with the deploy detail when the status reports failed', async (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const fake = new FakeAdb({
        phases: ['starting', { phase: 'failed', detail: 'silentInstall returned -1' }],
    });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        log: () => {},
        pollIntervalMs: 1,
    }), /silentInstall returned -1/);
});

test('run times out while the deployment stays in a running phase', async (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const fake = new FakeAdb({ phases: ['starting'] });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        log: () => {},
        pollIntervalMs: 1,
        deployTimeoutMs: 40,
    }), /超时/);
});

test('run times out when deploy.json never appears', async (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const fake = new FakeAdb({ phases: [] });
    await assert.rejects(run({ appConfig: APP_CONFIG }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        log: () => {},
        pollIntervalMs: 1,
        deployTimeoutMs: 40,
    }), /deploy\.json/);
});
