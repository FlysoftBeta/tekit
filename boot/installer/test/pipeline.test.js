'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const zlib = require('node:zlib');

const {
    BOOTSTRAP_COMMAND,
    BOOTSTRAP_TIMEOUT_SEC,
    ENGINEER_ACTIVITY,
    REMOTE_APK,
    REMOTE_BOOTSTRAP_CONFIG,
    REMOTE_BOOTSTRAP_SCRIPT,
    REMOTE_CURRENT_DIR,
    REMOTE_DIR,
    REMOTE_PREVIOUS_DIR,
    REMOTE_ROOTD,
    REMOTE_STAGING_DIR,
    REMOTE_STATE_DIR,
    REMOTE_SYSTEMD,
    REMOTE_TOKEN,
    REMOTE_UI_JAR,
    REMOTE_VERSION,
    bootstrapConfig,
    bootstrapScript,
    deviceAbi,
    extractApkEntry,
    localSelfApp,
    prepareRemoteDir,
    releaseManifest,
    run,
    teksystemdScript,
    token,
    waitForSingleDevice,
} = require('../src/pipeline');

const ANALYSIS = {
    versionCode: 15,
    versionName: '0.15.0',
    size: 4096,
    md5: 'a'.repeat(32),
    signature: 'b'.repeat(32),
};

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-test-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

// Minimal ZIP writer: the installer only needs the asset entry, not a valid APK.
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
    constructor({ phases = [] } = {}) {
        this.serial = 'SERIAL1';
        this.phases = phases;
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
        if (command.startsWith('cat ')) {
            const status = this.stateAt();
            if (status === null) {
                return { code: 0, stdout: '', stderr: '' };
            }
            return { code: 0, stdout: JSON.stringify({ ...status, updatedAt: Date.now() }), stderr: '' };
        }
        if (command.includes('uiautomator runtest')) {
            return { code: 0, stdout: 'OK (1 test)', stderr: '' };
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

test('the engineering mode activity and bootstrap timing are fixed', () => {
    assert.equal(ENGINEER_ACTIVITY, 'com.sprd.engineermode/.EngineerModeActivity');
    assert.equal(BOOTSTRAP_TIMEOUT_SEC, 1800);
    assert.equal(BOOTSTRAP_COMMAND, 'sh /data/local/tmp/tekit/bootstrap.sh');
});

test('the deployment layout is the plan-015 release layout', () => {
    assert.equal(REMOTE_DIR, '/data/local/tmp/tekit');
    assert.equal(REMOTE_CURRENT_DIR, '/data/local/tmp/tekit/current');
    assert.equal(REMOTE_STAGING_DIR, '/data/local/tmp/tekit/staging');
    assert.equal(REMOTE_STATE_DIR, '/data/local/tmp/tekit/state');
    assert.equal(REMOTE_PREVIOUS_DIR, '/data/local/tmp/tekit/previous');
    assert.equal(REMOTE_APK, '/data/local/tmp/tekit/current/tekit.apk');
    assert.equal(REMOTE_ROOTD, '/data/local/tmp/tekit/current/tekrootd');
    assert.equal(REMOTE_SYSTEMD, '/data/local/tmp/tekit/current/teksystemd');
    assert.equal(REMOTE_VERSION, '/data/local/tmp/tekit/current/version.json');
    assert.equal(REMOTE_BOOTSTRAP_CONFIG, '/data/local/tmp/tekit/state/bootstrap.json');
    assert.equal(REMOTE_TOKEN, '/data/local/tmp/tekit/state/token');
    assert.equal(REMOTE_BOOTSTRAP_SCRIPT, '/data/local/tmp/tekit/bootstrap.sh');
    assert.equal(REMOTE_UI_JAR, '/data/local/tmp/tekit/ui.jar');
});

test('teksystemd is the fixed launcher script of the Kotlin daemon', () => {
    assert.equal(
        teksystemdScript(),
        '#!/system/bin/sh\n' +
        'exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk ' +
        '/system/bin --nice-name=teksystemd app.tekit.daemon.systemd.SystemdMain "$@"\n',
    );
});

test('bootstrap.sh execs teksystemd with --bootstrap', () => {
    assert.equal(
        bootstrapScript(),
        '#!/system/bin/sh\nexec sh /data/local/tmp/tekit/current/teksystemd --bootstrap\n',
    );
});

test('bootstrapConfig is protocol.BootstrapConfig v3 with the app config as-is', () => {
    const selfApp = { appId: 1922656, name: 'tekit', packageName: 'app.tekit' };
    const appConfig = { catalogs: [] };
    assert.deepEqual(bootstrapConfig(selfApp, appConfig), {
        version: 3,
        selfApp,
        appConfig,
    });
});

test('localSelfApp builds the MdmApp record from the analysed APK', () => {
    const selfApp = localSelfApp(ANALYSIS, { catalogs: [] });
    assert.deepEqual(selfApp, {
        appId: 1922656,
        name: 'tekit',
        rating: 5,
        packageName: 'app.tekit',
        downloadUrl: `https://api.changyan.com/tekit/apk/${ANALYSIS.md5}.apk`,
        versionCode: 15,
        versionName: '0.15.0',
        size: 4096,
        signature: ANALYSIS.signature,
        md5: ANALYSIS.md5,
    });
});

test('localSelfApp uses appConfig.download when present', () => {
    const selfApp = localSelfApp(ANALYSIS, {
        catalogs: [],
        download: { scheme: 'http', host: 'dl.example', pathPrefix: '/p/' },
    });
    assert.equal(selfApp.downloadUrl, `http://dl.example/p/${ANALYSIS.md5}.apk`);
});

test('localSelfApp and releaseManifest reject an unsigned APK', () => {
    assert.throws(() => localSelfApp({ ...ANALYSIS, signature: null }, { catalogs: [] }), /APK/);
    assert.throws(() => releaseManifest({ ...ANALYSIS, signature: null }), /APK/);
});

test('releaseManifest is protocol.ReleaseManifest JSON', () => {
    assert.deepEqual(releaseManifest(ANALYSIS), {
        versionCode: 15,
        versionName: '0.15.0',
        apkMd5: ANALYSIS.md5,
        signature: ANALYSIS.signature,
    });
});

test('token is 32 random lowercase hex characters', () => {
    const first = token();
    const second = token();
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

test('prepareRemoteDir creates the four directories and cleans the old layout', async () => {
    const fake = new FakeAdb();
    await prepareRemoteDir(fake);
    const command = fake.commands.find((value) => value.startsWith('mkdir -p'));
    assert.ok(command, 'mkdir command was issued');
    for (const directory of [REMOTE_CURRENT_DIR, REMOTE_STAGING_DIR, REMOTE_STATE_DIR, REMOTE_PREVIOUS_DIR]) {
        assert.ok(command.includes(directory), `mkdir includes ${directory}`);
    }
    assert.match(command, /chmod 0777 \/data\/local\/tmp\/tekit'?/);
    assert.match(command, /chmod 0755 \/data\/local\/tmp\/tekit\/current'?/);
    assert.match(command, /rm -f \/data\/local\/tmp\/tekit-\*/);
    assert.match(command, /rm -rf \/data\/local\/tmp\/tekit\/current\/\*/);
    assert.match(command, /state\.json/);
    assert.match(command, /ui\.jar/);
    assert.match(command, /bootstrap\.sh/);
});

test('run deploys the release, starts the app once and finishes on complete', async (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const jar = path.join(dir, 'tekit-uiautomator.jar');
    fs.writeFileSync(jar, 'jar-bytes');
    const fake = new FakeAdb({ phases: ['starting', 'installing', 'app_installed', 'complete'] });
    const logs = [];

    await run({ appConfig: { catalogs: [] } }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        helperJarPath: jar,
        log: (message) => logs.push(message),
        pollIntervalMs: 1,
    });

    assert.deepEqual(pushed(fake, REMOTE_APK), fs.readFileSync(apk));
    assert.equal(pushed(fake, REMOTE_ROOTD).toString(), 'rootd-binary');
    assert.equal(pushed(fake, REMOTE_SYSTEMD).toString(), teksystemdScript());
    assert.deepEqual(JSON.parse(pushed(fake, REMOTE_VERSION).toString('utf8')), releaseManifest(ANALYSIS));

    const bootstrap = JSON.parse(pushed(fake, REMOTE_BOOTSTRAP_CONFIG).toString('utf8'));
    assert.equal(bootstrap.version, 3);
    assert.equal(bootstrap.selfApp.packageName, 'app.tekit');
    assert.equal(bootstrap.selfApp.versionCode, 15);
    assert.equal(
        bootstrap.selfApp.downloadUrl,
        `https://api.changyan.com/tekit/apk/${ANALYSIS.md5}.apk`,
    );
    assert.deepEqual(bootstrap.appConfig, { catalogs: [] });
    assert.match(pushed(fake, REMOTE_TOKEN).toString('utf8'), /^[0-9a-f]{32}$/);
    assert.equal(pushed(fake, REMOTE_BOOTSTRAP_SCRIPT).toString(), bootstrapScript());
    assert.deepEqual(pushed(fake, REMOTE_UI_JAR), Buffer.from('jar-bytes'));

    assert.ok(fake.commands.includes(`chmod 644 ${REMOTE_APK}`));
    assert.ok(fake.commands.includes(`chmod 755 ${REMOTE_ROOTD}`));
    assert.ok(fake.commands.includes(`chmod 755 ${REMOTE_SYSTEMD}`));
    assert.ok(fake.commands.includes(`chmod 644 ${REMOTE_TOKEN}`));
    assert.ok(fake.commands.some((value) => value.includes(`-e command 'sh /data/local/tmp/tekit/bootstrap.sh'`)));
    assert.equal(fake.commands.filter((value) => value === 'am start -n app.tekit/.MainActivity').length, 1);

    const cleanup = fake.commands.find((value) => value.startsWith('rm -f') && value.includes('ui.jar'));
    assert.ok(cleanup, 'cleanup command was issued');
    assert.match(cleanup, /bootstrap\.sh/);
    assert.ok(logs.some((value) => value.includes('bootstrap')))
});

test('run fails with the bootstrap detail when state.json reports failed', async (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const jar = path.join(dir, 'helper.jar');
    fs.writeFileSync(jar, 'jar');
    const fake = new FakeAdb({
        phases: ['starting', { phase: 'failed', detail: 'silentInstall returned -1' }],
    });
    await assert.rejects(run({ appConfig: { catalogs: [] } }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        helperJarPath: jar,
        log: () => {},
        pollIntervalMs: 1,
    }), /silentInstall returned -1/);
});

test('run times out when the bootstrap never completes', async (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const jar = path.join(dir, 'helper.jar');
    fs.writeFileSync(jar, 'jar');
    const fake = new FakeAdb({ phases: ['starting', 'network_checked'] });
    await assert.rejects(run({ appConfig: { catalogs: [] } }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        helperJarPath: jar,
        log: () => {},
        pollIntervalMs: 1,
        bootstrapTimeoutMs: 40,
    }), /bootstrap/);
});

test('run times out when state.json never appears', async (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const jar = path.join(dir, 'helper.jar');
    fs.writeFileSync(jar, 'jar');
    const fake = new FakeAdb({ phases: [] });
    await assert.rejects(run({ appConfig: { catalogs: [] } }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        helperJarPath: jar,
        log: () => {},
        pollIntervalMs: 1,
        bootstrapTimeoutMs: 40,
    }), /state\.json/);
});

test('run uses the configured download host for the self record', async (t) => {
    const dir = tempDir(t);
    const apk = apkFixture(dir);
    const jar = path.join(dir, 'helper.jar');
    fs.writeFileSync(jar, 'jar');
    const fake = new FakeAdb({ phases: ['complete'] });
    const appConfig = {
        catalogs: [],
        download: { scheme: 'http', host: 'dl.example', pathPrefix: '/apk/' },
    };
    await run({ appConfig }, {
        discovery: fakeDiscovery(),
        adb: fake,
        localApk: apk,
        apkAnalysis: ANALYSIS,
        helperJarPath: jar,
        log: () => {},
        pollIntervalMs: 1,
    });
    const bootstrap = JSON.parse(pushed(fake, REMOTE_BOOTSTRAP_CONFIG).toString('utf8'));
    assert.equal(bootstrap.selfApp.downloadUrl, `http://dl.example/apk/${ANALYSIS.md5}.apk`);
});
