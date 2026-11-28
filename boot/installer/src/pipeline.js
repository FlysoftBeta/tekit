'use strict';

// First deployment over adb: wait for the only online device, analyse the local
// release APK, create the device layout, push the release plus the deployment
// record, start tekadbd (the shell-side bootstrap helper) and poll
// state/deploy.json until teksystemd reports complete/failed.

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const zlib = require('node:zlib');

const { Adb, resolveAdb, shellQuote } = require('./adb');
const { analyzeApk } = require('../../catalog/src/apk');
const { waitForDeployStatus } = require('./status');

const REMOTE_DIR = '/data/local/tmp/tekit';
const REMOTE_CURRENT_DIR = `${REMOTE_DIR}/current`;
const REMOTE_STAGING_DIR = `${REMOTE_DIR}/staging`;
const REMOTE_STATE_DIR = `${REMOTE_DIR}/state`;
const REMOTE_PREVIOUS_DIR = `${REMOTE_DIR}/previous`;
const REMOTE_BACKUP_DIR = `${REMOTE_STATE_DIR}/backup`;
const REMOTE_APK = `${REMOTE_CURRENT_DIR}/tekit.apk`;
const REMOTE_ROOTD = `${REMOTE_CURRENT_DIR}/tekrootd`;
const REMOTE_SYSTEMD = `${REMOTE_CURRENT_DIR}/teksystemd`;
const REMOTE_VERSION = `${REMOTE_CURRENT_DIR}/version.json`;
const REMOTE_DEPLOY = `${REMOTE_STATE_DIR}/deploy.json`;
const REMOTE_TOKEN = `${REMOTE_STATE_DIR}/token`;

const DEPLOY_TIMEOUT_SEC = 1800;
const ADB_WAIT_TIMEOUT_SEC = 120;
const DEPLOY_POLL_INTERVAL_MS = 1000;

// protocol.DeployRecord version; the record is strict JSON with only these keys.
const DEPLOY_RECORD_VERSION = 1;
const DEPLOY_STARTING_PHASE = 'starting';
const DEPLOY_STARTING_DETAIL = 'installer deployed';

// Entrypoint of the shell-uid bootstrap helper; it runs from the pushed APK as classpath.
const TEKADBD_MAIN = 'app.tekit.daemon.adbd.TekAdbdMain';
const TEKADBD_START_COMMAND =
    `nohup app_process -Djava.class.path=${REMOTE_APK} /system/bin --nice-name=tekadbd ` +
    `${TEKADBD_MAIN} </dev/null >/dev/null 2>&1 &`;

const ROOTD_ASSET = (abi) => `assets/tekrootd/${abi}/tekrootd`;

function log(message) {
    console.log(`[installer] ${message}`);
}

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

function localApkPath() {
    const candidates = [
        path.join(__dirname, '..', '..', 'apk', 'tekit.apk'),
        path.join(__dirname, '..', '..', '..', 'apk', 'tekit.apk'),
    ];
    for (const candidate of candidates) {
        if (fs.existsSync(candidate)) return candidate;
    }
    throw new Error(`找不到本地 tekit APK；检查 ${candidates.join(' 或 ')}`);
}

/** Rootd control token: 32 lowercase hex characters. */
function createToken() {
    return crypto.randomBytes(16).toString('hex');
}

/** protocol.ReleaseManifest written to current/version.json. */
function releaseManifest(analysis) {
    if (analysis.signature === null || analysis.signature === undefined) {
        throw new Error('APK 未签名或无法读取签名，不能生成 version.json');
    }
    return {
        versionCode: analysis.versionCode,
        versionName: analysis.versionName,
        apkMd5: analysis.md5,
        signature: analysis.signature,
    };
}

/** protocol.DeployRecord pushed to state/deploy.json before tekadbd starts. */
function deployRecord(appConfig, updatedAt = Date.now()) {
    return {
        version: DEPLOY_RECORD_VERSION,
        deploy: { appConfig },
        status: {
            phase: DEPLOY_STARTING_PHASE,
            detail: DEPLOY_STARTING_DETAIL,
            updatedAt,
        },
    };
}

/** current/teksystemd: fixed launcher script; the first argument selects the entrypoint. */
function teksystemdScript() {
    return `#!/system/bin/sh
main=app.tekit.daemon.daemon.TekdaemonMain
[ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }
exec /system/bin/app_process -Djava.class.path=${REMOTE_APK} /system/bin --nice-name=teksystemd "$main" "$@"
`;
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
        throw new Error(`不支持的 ABI ${abi}；tekit 只提供 arm64-v8a 与 x86_64`);
    }
    return abi;
}

/** Read one uncompressed or deflated entry from a ZIP/APK without external tools. */
function extractApkEntry(apkPath, entryName) {
    const data = fs.readFileSync(apkPath);
    if (data.length < 22) {
        throw new Error('APK 不是有效的 ZIP：文件过小');
    }
    const eocdSignature = 0x06054b50;
    let eocd = -1;
    const earliest = Math.max(0, data.length - 22 - 0xffff);
    for (let offset = data.length - 22; offset >= earliest; offset--) {
        if (data.readUInt32LE(offset) === eocdSignature) {
            eocd = offset;
            break;
        }
    }
    if (eocd < 0) {
        throw new Error('APK 不是有效的 ZIP：找不到中央目录结尾');
    }
    const count = data.readUInt16LE(eocd + 10);
    let cursor = data.readUInt32LE(eocd + 16);
    for (let index = 0; index < count; index++) {
        if (data.readUInt32LE(cursor) !== 0x02014b50) {
            throw new Error(`APK ZIP 中央目录损坏（entry ${index}）`);
        }
        const method = data.readUInt16LE(cursor + 10);
        const compressedSize = data.readUInt32LE(cursor + 20);
        const nameLength = data.readUInt16LE(cursor + 28);
        const extraLength = data.readUInt16LE(cursor + 30);
        const commentLength = data.readUInt16LE(cursor + 32);
        const localOffset = data.readUInt32LE(cursor + 42);
        const name = data.subarray(cursor + 46, cursor + 46 + nameLength).toString('utf8');
        if (name === entryName) {
            if (data.readUInt32LE(localOffset) !== 0x04034b50) {
                throw new Error(`APK ZIP 本地头损坏：${entryName}`);
            }
            const localNameLength = data.readUInt16LE(localOffset + 26);
            const localExtraLength = data.readUInt16LE(localOffset + 28);
            const start = localOffset + 30 + localNameLength + localExtraLength;
            const payload = data.subarray(start, start + compressedSize);
            if (method === 0) {
                return Buffer.from(payload);
            }
            if (method === 8) {
                return zlib.inflateRawSync(payload);
            }
            throw new Error(`APK 使用了不支持的 ZIP 压缩方式 ${method}：${entryName}`);
        }
        cursor += 46 + nameLength + extraLength + commentLength;
    }
    throw new Error(`APK 缺少 ${entryName}`);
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

/** The device token is reused when it survived a previous deployment. */
async function readDeviceToken(adb) {
    const text = await readRemoteFile(adb, REMOTE_TOKEN);
    if (text === null || !/^[0-9a-f]{32}$/.test(text)) {
        return null;
    }
    return text;
}

/**
 * Creates the deployment directories: root 0777, current 0755 and
 * staging/state/previous 0777. Existing state (deploy.json, token) is kept; the
 * caller backs it up before overwriting.
 */
async function prepareRemoteDir(adb) {
    const command = [
        `mkdir -p ${shellQuote(REMOTE_CURRENT_DIR)} ${shellQuote(REMOTE_STAGING_DIR)} ` +
        `${shellQuote(REMOTE_STATE_DIR)} ${shellQuote(REMOTE_PREVIOUS_DIR)}`,
        `chmod 0777 ${shellQuote(REMOTE_DIR)}`,
        `chmod 0755 ${shellQuote(REMOTE_CURRENT_DIR)}`,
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

/** Copies an existing deploy record below state/backup/installer-<ts>/ before overwriting. */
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

async function pushFile(adb, local, remote) {
    await adb.push(local, remote);
    const chmod = await adb.shell(`chmod 644 ${shellQuote(remote)}`);
    if (chmod.code !== 0) {
        throw new Error(`chmod 644 ${remote} 失败（exit ${chmod.code}）: ${(chmod.stderr || '').trim()}`);
    }
}

async function pushExecutable(adb, local, remote) {
    await adb.push(local, remote);
    const chmod = await adb.shell(`chmod 755 ${shellQuote(remote)}`);
    if (chmod.code !== 0) {
        throw new Error(`chmod 755 ${remote} 失败（exit ${chmod.code}）: ${(chmod.stderr || '').trim()}`);
    }
}

/** Writes every generated device file into the local staging directory. */
function prepareStage(stage, { apkPath, analysis, appConfig, abi, token, updatedAt = Date.now() }) {
    fs.copyFileSync(apkPath, path.join(stage, 'tekit.apk'));
    fs.writeFileSync(path.join(stage, 'tekrootd'), extractApkEntry(apkPath, ROOTD_ASSET(abi)));
    fs.writeFileSync(path.join(stage, 'teksystemd'), teksystemdScript(), 'utf8');
    fs.writeFileSync(
        path.join(stage, 'version.json'),
        `${JSON.stringify(releaseManifest(analysis), null, 2)}\n`,
        'utf8',
    );
    fs.writeFileSync(path.join(stage, 'token'), token, 'utf8');
    fs.writeFileSync(
        path.join(stage, 'deploy.json'),
        `${JSON.stringify(deployRecord(appConfig, updatedAt), null, 2)}\n`,
        'utf8',
    );
}

/**
 * Pushes the release (current/), the rootd token and, last, the deploy record.
 * The record must only appear after the files and the token are on the device.
 */
async function pushRelease(adb, stage, { logger = log } = {}) {
    logger(`推送 APK 到 ${REMOTE_APK}`);
    await pushFile(adb, path.join(stage, 'tekit.apk'), REMOTE_APK);

    logger(`推送 tekrootd 到 ${REMOTE_ROOTD}`);
    await pushExecutable(adb, path.join(stage, 'tekrootd'), REMOTE_ROOTD);

    logger(`推送 teksystemd 到 ${REMOTE_SYSTEMD}`);
    await pushExecutable(adb, path.join(stage, 'teksystemd'), REMOTE_SYSTEMD);

    logger(`推送版本清单到 ${REMOTE_VERSION}`);
    await pushFile(adb, path.join(stage, 'version.json'), REMOTE_VERSION);

    logger(`推送 rootd token 到 ${REMOTE_TOKEN}`);
    await pushFile(adb, path.join(stage, 'token'), REMOTE_TOKEN);

    logger(`推送部署记录到 ${REMOTE_DEPLOY}`);
    await pushFile(adb, path.join(stage, 'deploy.json'), REMOTE_DEPLOY);
}

/** Starts tekadbd from the pushed APK; it drives the engineering-mode UI. */
async function startTekadbd(adb, logger = log) {
    logger('启动 tekadbd');
    const result = await adb.shell(TEKADBD_START_COMMAND, { timeoutMs: 30_000 });
    if (result.code !== 0) {
        throw new Error(
            `启动 tekadbd 失败（exit ${result.code}）: ${(result.stderr || result.stdout || '').trim()}`,
        );
    }
}

/**
 * Runs the whole first deployment. Everything device-specific is injectable so
 * the tests can drive the flow without adb or a real APK.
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

    const apkPath = options.localApk ?? localApkPath();
    const analysis = options.apkAnalysis ?? analyzeApk(apkPath);
    logger(`本地 tekit APK：${analysis.versionName} (${analysis.versionCode}) ${analysis.md5}`);

    const abi = await deviceAbi(adb);
    logger(`设备 ABI ${abi}`);

    await prepareRemoteDir(adb);

    const token = (await readDeviceToken(adb)) ?? createToken();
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
            apkPath,
            analysis,
            appConfig: config.appConfig,
            abi,
            token,
            updatedAt,
        });
        await pushRelease(adb, stage, { logger });
    } finally {
        fs.rmSync(stage, { recursive: true, force: true });
    }

    await startTekadbd(adb, logger);

    const timeoutMs = options.deployTimeoutMs ?? DEPLOY_TIMEOUT_SEC * 1000;
    logger(`等待部署状态（最多 ${Math.round(timeoutMs / 1000)} 秒）`);
    const status = await waitForDeployStatus(adb, {
        timeoutMs,
        pollIntervalMs: options.pollIntervalMs ?? DEPLOY_POLL_INTERVAL_MS,
        onStatus: (value) => {
            logger(`状态 ${value.phase}${value.detail ? `：${value.detail}` : ''}`);
        },
    });
    logger('部署完成。');
    return status;
}

module.exports = {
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
    backupDeployRecord,
    createToken,
    deployRecord,
    deviceAbi,
    extractApkEntry,
    localApkPath,
    prepareRemoteDir,
    prepareStage,
    pushRelease,
    readDeviceInfo,
    readDeviceToken,
    releaseManifest,
    run,
    startTekadbd,
    teksystemdScript,
    waitForSingleDevice,
};
