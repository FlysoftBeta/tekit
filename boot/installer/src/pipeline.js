'use strict';

// First deployment over adb: wait for the only online device, open the deployment update package
// (`<data>/installer/update.tar.zst`, the same tekit-update archive the App uses for self updates),
// verify it, create the device layout, push its four files plus the deployment seed, start
// tekadbd (the shell-side bootstrap helper) and poll state/deploy.json until this run is
// complete/failed.
//
// The installer never rewrites a running deployment. A device without a release, or whose release
// predates atomic deployment (see FIRST_ATOMIC_DEPLOY_VERSION_CODE), gets the files in current/
// directly. A device with a newer release gets them in incoming/ and the record as
// state/deploy-seed.json: tekadbd adopts the seed under the deployment lock and tekboot exchanges
// incoming/ into current/ once it holds the daemon instance.

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const { Adb, resolveAdb, shellQuote } = require('./adb');
const { collectDiagnostics, isTekadbdRunning } = require('./diagnostics');
const { archivePathFor, loadUpdatePackage } = require('./updatePackage');
const { waitForDeployStatus, readDeployStatus } = require('./status');

const REMOTE_DIR = '/data/local/tmp/tekit';
const REMOTE_CURRENT_DIR = `${REMOTE_DIR}/current`;
const REMOTE_STAGING_DIR = `${REMOTE_DIR}/staging`;
const REMOTE_STATE_DIR = `${REMOTE_DIR}/state`;
const REMOTE_PREVIOUS_DIR = `${REMOTE_DIR}/previous`;
const REMOTE_INCOMING_DIR = `${REMOTE_DIR}/incoming`;
const REMOTE_BACKUP_DIR = `${REMOTE_STATE_DIR}/backup`;
const REMOTE_APK = `${REMOTE_CURRENT_DIR}/tekit.apk`;
const REMOTE_ROOTD = `${REMOTE_CURRENT_DIR}/tekrootd`;
const REMOTE_SYSTEMD = `${REMOTE_CURRENT_DIR}/teksystemd`;
const REMOTE_VERSION = `${REMOTE_CURRENT_DIR}/version.json`;
const REMOTE_DEPLOY = `${REMOTE_STATE_DIR}/deploy.json`;
const REMOTE_SEED = `${REMOTE_STATE_DIR}/deploy-seed.json`;
const REMOTE_TOKEN = `${REMOTE_STATE_DIR}/token`;

// versionCode of the first release whose tekboot adopts incoming/ and reads version 4 deploy
// records. It must equal the versionCode of the first published release containing that change.
// A device release below it would run its own old tekboot for the engineering-mode command, which
// cannot use incoming/; deploying over such a device (a redeploy of an old device) writes
// current/ directly instead.
const FIRST_ATOMIC_DEPLOY_VERSION_CODE = 49;

const DEPLOY_TIMEOUT_SEC = 1800;
const ADB_WAIT_TIMEOUT_SEC = 120;
const DEPLOY_POLL_INTERVAL_MS = 1000;
// While the record is still starting/launching, every N polls the installer checks that the
// bootstrap helper is alive; a dead helper means the record can never advance.
const LIVENESS_POLL_INTERVAL = 10;

// protocol.DeployRecord version; the record is strict JSON with only these keys.
const DEPLOY_RECORD_VERSION = 4;
const DEPLOY_STARTING_PHASE = 'starting';
const DEPLOY_LAUNCHING_PHASE = 'launching';
const DEPLOY_STARTING_DETAIL = 'installer deployed';

// Entrypoint of the shell-uid bootstrap helper; it runs from the pushed APK as classpath.
const TEKADBD_MAIN = 'app.tekit.daemon.adbd.TekAdbdMain';

/** tekadbd runs from the release being deployed, never from the one it replaces. */
function tekadbdStartCommand(releaseDir) {
    return `nohup app_process -Djava.class.path=${releaseDir}/tekit.apk /system/bin --nice-name=tekadbd ` +
        `${TEKADBD_MAIN} </dev/null >/dev/null 2>&1 &`;
}
const STOP_STALE_TEKADBD_COMMAND =
    `pkill -f ${TEKADBD_MAIN} 2>/dev/null || true`;

function log(message) {
    console.log(`[installer] ${message}`);
}

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

/** The update archive path for a loaded installer config (`<data>/installer/update.tar.zst`). */
function updateArchivePath(config) {
    if (config === null || typeof config !== 'object' || typeof config.dataRoot !== 'string') {
        throw new Error('installer 配置缺少 dataRoot，无法定位 data/installer/update.tar.zst');
    }
    return archivePathFor(config.dataRoot);
}

/** Rootd control token: 32 lowercase hex characters. */
function createToken() {
    return crypto.randomBytes(16).toString('hex');
}

/** One installer run; every writer of state/deploy.json names it. */
function createDeployId() {
    return crypto.randomBytes(16).toString('hex');
}

/** protocol.DeployRecord pushed as state/deploy-seed.json before tekadbd starts. */
function deployRecord(appConfig, manifest, deployId, updatedAt = Date.now()) {
    return {
        version: DEPLOY_RECORD_VERSION,
        deployId,
        deploy: {
            appConfig,
            release: {
                versionCode: manifest.versionCode,
                versionName: manifest.versionName,
                apkMd5: manifest.apkMd5,
                signature: manifest.signature,
            },
        },
        status: {
            phase: DEPLOY_STARTING_PHASE,
            detail: DEPLOY_STARTING_DETAIL,
            updatedAt,
        },
    };
}

/**
 * Wait until exactly one adb device is online. The returned serial is then bound
 * to every subsequent adb invocation; a second device can appear later without
 * commands leaking to it.
 */
async function waitForSingleDevice(discovery, timeoutMs = ADB_WAIT_TIMEOUT_SEC * 1000) {
    const deadline = Date.now() + timeoutMs;
    let lastDevices = [];
    while (Date.now() < deadline) {
        lastDevices = await discovery.devices();
        const online = lastDevices.filter((device) => device.state === 'device');
        if (online.length === 1) {
            return online[0];
        }
        if (online.length > 1) {
            throw new Error(
                `有多个在线 adb 设备，无法安全绑定: ${online.map((device) => device.serial).join(', ')}`,
            );
        }
        await delay(1_000);
    }
    throw new Error(
        `等待 adb 设备超时（${Math.round(timeoutMs / 1000)} 秒）。当前设备: ` +
        (lastDevices.length === 0 ? '（没有设备）' : lastDevices.map((d) => `${d.serial}(${d.state})`).join(', ')),
    );
}

async function readDeviceInfo(adb) {
    const serial = (await adb.getprop('ro.serialno')) || adb.serial;
    return {
        serial,
        model: await adb.getprop('ro.product.model'),
        manufacturer: await adb.getprop('ro.product.manufacturer'),
        sdkInt: Number(await adb.getprop('ro.build.version.sdk')),
    };
}

async function deviceAbi(adb) {
    const abi = (await adb.getprop('ro.product.cpu.abi')).trim();
    if (abi !== 'arm64-v8a' && abi !== 'x86_64') {
        throw new Error(`不支持的设备 ABI ${abi}；tekit 提供 arm64-v8a 与 x86_64 的更新包`);
    }
    return abi;
}

/** Read a small device file, or null when it does not exist. */
async function readRemoteFile(adb, remotePath) {
    const result = await adb.shell(`cat ${shellQuote(remotePath)} 2>/dev/null`);
    if (result.code !== 0) {
        return null;
    }
    const text = result.stdout.trim();
    return text === '' ? null : text;
}

/**
 * versionCode of the release on the device, or null when there is none or its version.json cannot
 * be read as a manifest. An unreadable manifest marks an incomplete release (version.json is
 * written last): nothing can be running from it, so it is replaced like a missing one.
 */
async function readDeviceVersionCode(adb) {
    const text = await readRemoteFile(adb, REMOTE_VERSION);
    if (text === null) return null;
    let raw;
    try {
        raw = JSON.parse(text);
    } catch {
        return null;
    }
    const code = raw !== null && typeof raw === 'object' ? raw.versionCode : undefined;
    return Number.isSafeInteger(code) && code > 0 ? code : null;
}

/** current/ is written directly unless the device runs a release that can exchange incoming/. */
function releaseDirFor(deviceVersionCode) {
    return deviceVersionCode !== null && deviceVersionCode >= FIRST_ATOMIC_DEPLOY_VERSION_CODE
        ? REMOTE_INCOMING_DIR
        : REMOTE_CURRENT_DIR;
}

/** The device token is reused when it survived a previous deployment. */
async function readDeviceToken(adb) {
    const text = await readRemoteFile(adb, REMOTE_TOKEN);
    if (text === null || !/^[0-9a-f]{32}$/.test(text)) {
        return null;
    }
    return text;
}

/**
 * Creates the deployment directories: root 0777, staging/state/previous 0777 and the directory the
 * release is pushed to (0755: after the exchange it is current/). Without an existing release that
 * is current/ itself; otherwise a fresh incoming/. Existing state (deploy.json, token) is kept.
 */
async function prepareRemoteDir(adb, { releaseDir = REMOTE_CURRENT_DIR } = {}) {
    const fresh = releaseDir === REMOTE_INCOMING_DIR;
    const command = [
        ...(fresh ? [`rm -rf ${shellQuote(REMOTE_INCOMING_DIR)}`] : []),
        `mkdir -p ${shellQuote(releaseDir)} ${shellQuote(REMOTE_STAGING_DIR)} ` +
        `${shellQuote(REMOTE_STATE_DIR)} ${shellQuote(REMOTE_PREVIOUS_DIR)}`,
        `chmod 0777 ${shellQuote(REMOTE_DIR)}`,
        `chmod 0755 ${shellQuote(releaseDir)}`,
        `chmod 0777 ${shellQuote(REMOTE_STAGING_DIR)} ${shellQuote(REMOTE_STATE_DIR)} ` +
        `${shellQuote(REMOTE_PREVIOUS_DIR)}`,
    ].join(' && ');
    const result = await adb.shell(command, { timeoutMs: 60_000 });
    if (result.code !== 0) {
        throw new Error(
            `准备 ${REMOTE_DIR} 失败（exit ${result.code}）: ` +
            `${(result.stderr || result.stdout || '').trim()}`,
        );
    }
}

/** Copies an existing deploy record below state/backup/installer-<ts>/ before tekadbd replaces it. */
async function backupDeployRecord(adb, updatedAt = Date.now()) {
    const directory = `${REMOTE_BACKUP_DIR}/installer-${updatedAt}`;
    const command =
        `mkdir -p ${shellQuote(directory)} && cp ${shellQuote(REMOTE_DEPLOY)} ` +
        `${shellQuote(`${directory}/deploy.json`)}`;
    const result = await adb.shell(command, { timeoutMs: 60_000 });
    if (result.code !== 0) {
        throw new Error(
            `备份旧 ${REMOTE_DEPLOY} 到 ${directory} 失败（exit ${result.code}）: ` +
            `${(result.stderr || result.stdout || '').trim()}`,
        );
    }
    return directory;
}

/**
 * Replaces one device file. The old file is unlinked first: a record teksystemd rewrote belongs to
 * uid 1000, and shell can replace it in the 0777 directory but not write it in place.
 */
async function replaceFile(adb, local, remote, mode) {
    const remove = await adb.shell(`rm -f ${shellQuote(remote)}`);
    if (remove.code !== 0) {
        throw new Error(`rm -f ${remote} 失败（exit ${remove.code}）: ${(remove.stderr || '').trim()}`);
    }
    await adb.push(local, remote);
    const chmod = await adb.shell(`chmod ${mode} ${shellQuote(remote)}`);
    if (chmod.code !== 0) {
        throw new Error(`chmod ${mode} ${remote} 失败（exit ${chmod.code}）: ${(chmod.stderr || '').trim()}`);
    }
}

async function pushFile(adb, local, remote) {
    await replaceFile(adb, local, remote, '644');
}

async function pushExecutable(adb, local, remote) {
    await replaceFile(adb, local, remote, '755');
}

/**
 * Writes the two generated device files plus a copy of the update package's four
 * files into a local staging directory.
 */
function prepareStage(stage, { updatePackage, appConfig, token, deployId, updatedAt = Date.now() }) {
    if (updatePackage === null || typeof updatePackage !== 'object' || updatePackage.files === undefined) {
        throw new Error('缺少已加载的更新包');
    }
    fs.copyFileSync(updatePackage.files.apk, path.join(stage, 'tekit.apk'));
    fs.copyFileSync(updatePackage.files.rootd, path.join(stage, 'tekrootd'));
    fs.copyFileSync(updatePackage.files.systemd, path.join(stage, 'teksystemd'));
    fs.copyFileSync(updatePackage.files.version, path.join(stage, 'version.json'));
    fs.writeFileSync(path.join(stage, 'token'), token, 'utf8');
    fs.writeFileSync(
        path.join(stage, 'deploy-seed.json'),
        `${JSON.stringify(deployRecord(appConfig, updatePackage.manifest, deployId, updatedAt), null, 2)}\n`,
        'utf8',
    );
}

/**
 * Pushes the release into `releaseDir` (version.json last: it marks a complete release), the rootd
 * token when the device has none and, last, the deployment seed. tekadbd only looks at the seed,
 * so it must appear after the files and the token are on the device.
 */
async function pushRelease(adb, stage, { releaseDir = REMOTE_CURRENT_DIR, pushToken = true, logger = log } = {}) {
    logger(`推送 APK 到 ${releaseDir}/tekit.apk`);
    await pushFile(adb, path.join(stage, 'tekit.apk'), `${releaseDir}/tekit.apk`);

    logger(`推送 tekrootd 到 ${releaseDir}/tekrootd`);
    await pushExecutable(adb, path.join(stage, 'tekrootd'), `${releaseDir}/tekrootd`);

    logger(`推送 teksystemd 到 ${releaseDir}/teksystemd`);
    await pushExecutable(adb, path.join(stage, 'teksystemd'), `${releaseDir}/teksystemd`);

    logger(`推送版本清单到 ${releaseDir}/version.json`);
    await pushFile(adb, path.join(stage, 'version.json'), `${releaseDir}/version.json`);

    if (pushToken) {
        logger(`推送 rootd token 到 ${REMOTE_TOKEN}`);
        await pushFile(adb, path.join(stage, 'token'), REMOTE_TOKEN);
    }

    logger(`推送部署记录种子到 ${REMOTE_SEED}`);
    await pushFile(adb, path.join(stage, 'deploy-seed.json'), REMOTE_SEED);
}

/** Cleans up a helper left over from an interrupted earlier deployment. */
async function stopStaleTekadbd(adb, logger = log) {
    const result = await adb.shell(STOP_STALE_TEKADBD_COMMAND, { timeoutMs: 15_000 });
    if (result.code !== 0) {
        logger(`清理旧 tekadbd 失败（忽略）: ${(result.stderr || result.stdout || '').trim()}`);
    }
}

/** Starts tekadbd from the pushed APK in `releaseDir`; it drives the engineering-mode UI. */
async function startTekadbd(adb, releaseDir, logger = log) {
    logger('启动 tekadbd');
    const result = await adb.shell(tekadbdStartCommand(releaseDir), { timeoutMs: 30_000 });
    if (result.code !== 0) {
        throw new Error(
            `启动 tekadbd 失败（exit ${result.code}）: ${(result.stderr || result.stdout || '').trim()}`,
        );
    }
}

/**
 * Runs the whole first deployment. Everything device-specific is injectable so
 * the tests can drive the flow without adb or a real update package.
 */
async function run(config, options = {}) {
    const logger = options.log ?? log;
    const updatedAt = options.now ?? Date.now();
    const discovery = options.discovery ?? new Adb({ executable: resolveAdb() });
    const selected = await waitForSingleDevice(discovery, options.adbWaitTimeoutMs);
    logger(`绑定设备 ${selected.serial}`);
    const adb = options.adb ??
        new Adb({ executable: discovery.executable, serial: selected.serial });

    const info = await readDeviceInfo(adb);
    logger(`SN ${info.serial}，${info.manufacturer} ${info.model}，SDK ${info.sdkInt}`);

    const updatePackage = options.updatePackage ??
        loadUpdatePackage({ archivePath: options.updateArchivePath ?? updateArchivePath(config) });
    logger(
        `更新包 ${updatePackage.manifest.versionName} ` +
        `(${updatePackage.manifest.versionCode}) ${updatePackage.manifest.apkMd5}`,
    );

    const abi = await deviceAbi(adb);
    logger(`设备 ABI ${abi}`);
    if (updatePackage.abi !== abi) {
        updatePackage.dispose?.();
        throw new Error(
            `更新包里的 tekrootd 是 ${updatePackage.abi}，设备是 ${abi}；` +
            '请用匹配架构的更新包重新部署',
        );
    }

    // A release that supports atomic deployment may have a daemon running from current/: leave it
    // alone. Older or missing releases are written in place; a daemon of an older release may be
    // running from current/ and is not protected during the push.
    const deviceVersionCode = await readDeviceVersionCode(adb);
    const releaseDir = releaseDirFor(deviceVersionCode);
    if (releaseDir === REMOTE_INCOMING_DIR) {
        logger(`设备已有 release ${deviceVersionCode}，推送到 incoming/，由 tekboot 在持有实例后切换`);
    } else if (deviceVersionCode === null) {
        logger('设备没有可用 release，直接推送到 current/');
    } else {
        logger(`设备 release ${deviceVersionCode} 早于原子化部署（${FIRST_ATOMIC_DEPLOY_VERSION_CODE}），直接推送到 current/`);
    }
    await prepareRemoteDir(adb, { releaseDir });

    const deviceToken = await readDeviceToken(adb);
    const token = deviceToken ?? createToken();
    const deployId = options.deployId ?? createDeployId();
    if (await readRemoteFile(adb, REMOTE_DEPLOY) !== null) {
        const backup = await backupDeployRecord(
            adb,
            options.backupTimestamp ?? updatedAt,
        );
        logger(`已备份旧 deploy.json 到 ${backup}`);
    }

    const stage = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-'));
    try {
        prepareStage(stage, {
            updatePackage,
            appConfig: config.appConfig,
            token,
            deployId,
            updatedAt,
        });
        await pushRelease(adb, stage, { releaseDir, pushToken: deviceToken === null, logger });
    } finally {
        fs.rmSync(stage, { recursive: true, force: true });
        updatePackage.dispose?.();
    }

    await stopStaleTekadbd(adb, logger);
    await startTekadbd(adb, releaseDir, logger);

    const timeoutMs = options.deployTimeoutMs ?? DEPLOY_TIMEOUT_SEC * 1000;
    logger(`等待部署状态（最多 ${Math.round(timeoutMs / 1000)} 秒）`);
    let polls = 0;
    let status;
    try {
        status = await waitForDeployStatus(adb, {
            deployId,
            timeoutMs,
            pollIntervalMs: options.pollIntervalMs ?? DEPLOY_POLL_INTERVAL_MS,
            onStatus: (value) => {
                logger(`状态 ${value.phase}${value.detail ? `：${value.detail}` : ''}`);
            },
            onPoll: async (value) => {
                polls += 1;
                if (polls % LIVENESS_POLL_INTERVAL !== 0) return;
                // Until tekadbd adopts the seed there is no record of this run (value is null).
                if (value !== null && value.phase !== DEPLOY_STARTING_PHASE && value.phase !== DEPLOY_LAUNCHING_PHASE) return;
                if (await isTekadbdRunning(adb)) return;
                // tekadbd exits right after the record advances; re-read so that a poll that
                // raced with that hand-off is not reported as a dead helper.
                const latest = await readDeployStatus(adb, deployId);
                if (latest !== null && latest.phase !== value?.phase) return;
                throw new Error(
                    value === null ? 'tekadbd 已退出，部署记录种子没有被采纳' : `tekadbd 已退出，部署卡在 ${value.phase}`,
                );
            },
        });
    } catch (error) {
        const snapshot = await collectDiagnostics(adb).catch(
            (failure) => `（无法收集：${failure instanceof Error ? failure.message : String(failure)}）`,
        );
        const message = error instanceof Error ? error.message : String(error);
        throw new Error(snapshot === '' ? message : `${message}\n\n设备现场：\n${snapshot}`);
    }
    logger('部署完成。');
    return status;
}

module.exports = {
    FIRST_ATOMIC_DEPLOY_VERSION_CODE,
    ADB_WAIT_TIMEOUT_SEC,
    DEPLOY_POLL_INTERVAL_MS,
    DEPLOY_RECORD_VERSION,
    DEPLOY_STARTING_DETAIL,
    DEPLOY_LAUNCHING_PHASE,
    DEPLOY_STARTING_PHASE,
    DEPLOY_TIMEOUT_SEC,
    REMOTE_APK,
    REMOTE_BACKUP_DIR,
    REMOTE_CURRENT_DIR,
    REMOTE_DEPLOY,
    REMOTE_DIR,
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
    backupDeployRecord,
    createDeployId,
    createToken,
    deployRecord,
    deviceAbi,
    prepareRemoteDir,
    prepareStage,
    pushRelease,
    readDeviceInfo,
    readDeviceToken,
    run,
    startTekadbd,
    stopStaleTekadbd,
    tekadbdStartCommand,
    updateArchivePath,
    waitForSingleDevice,
};
