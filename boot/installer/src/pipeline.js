'use strict';

// First deployment over adb: wait for the device, analyse the local release APK,
// push one release directory and the bootstrap input, start the engineer mode
// helper which asks teksystemd to bootstrap the device, and wait for
// state/state.json to report complete/failed.

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const zlib = require('node:zlib');

const { Adb, resolveAdb, shellQuote } = require('./adb');
const { helperJar, runBootstrap } = require('./uiautomator');
const { analyzeApk } = require('../../catalog/src/apk');
const { waitForPhase } = require('./status');

const REMOTE_DIR = '/data/local/tmp/tekit';
const REMOTE_CURRENT_DIR = `${REMOTE_DIR}/current`;
const REMOTE_STAGING_DIR = `${REMOTE_DIR}/staging`;
const REMOTE_STATE_DIR = `${REMOTE_DIR}/state`;
const REMOTE_PREVIOUS_DIR = `${REMOTE_DIR}/previous`;
const REMOTE_APK = `${REMOTE_CURRENT_DIR}/tekit.apk`;
const REMOTE_ROOTD = `${REMOTE_CURRENT_DIR}/tekrootd`;
const REMOTE_SYSTEMD = `${REMOTE_CURRENT_DIR}/teksystemd`;
const REMOTE_VERSION = `${REMOTE_CURRENT_DIR}/version.json`;
const REMOTE_BOOTSTRAP_CONFIG = `${REMOTE_STATE_DIR}/bootstrap.json`;
const REMOTE_TOKEN = `${REMOTE_STATE_DIR}/token`;
const REMOTE_BOOTSTRAP_SCRIPT = `${REMOTE_DIR}/bootstrap.sh`;
const REMOTE_UI_JAR = `${REMOTE_DIR}/ui.jar`;
const REMOTE_UI_DUMP = `${REMOTE_DIR}/ui.xml`;

const BOOTSTRAP_COMMAND = `sh ${REMOTE_BOOTSTRAP_SCRIPT}`;
const ENGINEER_ACTIVITY = 'com.sprd.engineermode/.EngineerModeActivity';
const APP_COMPONENT = 'app.tekit/.MainActivity';
const SYSTEMD_MAIN = 'app.tekit.daemon.systemd.SystemdMain';
const SELF_APP = { appId: 1922656, name: 'tekit', rating: 5 };
const SELF_PACKAGE = 'app.tekit';
const DEFAULT_DOWNLOAD = { scheme: 'https', host: 'api.changyan.com', pathPrefix: '/tekit/apk/' };
const BOOTSTRAP_TIMEOUT_SEC = 1800;
const ADB_WAIT_TIMEOUT_SEC = 120;
const BOOTSTRAP_VERSION = 3;
const ROOTD_ASSET_TEMPLATE = (abi) => `assets/tekrootd/${abi}/tekrootd`;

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
        path.join(__dirname, '..', '..', '..', 'data', 'server', 'apps', SELF_PACKAGE, '1.apk'),
    ];
    for (const candidate of candidates) {
        if (fs.existsSync(candidate)) return candidate;
    }
    throw new Error(`找不到本地 tekit APK；检查 ${candidates.join(' 或 ')}`);
}

function downloadConfig(appConfig) {
    return appConfig.download ?? DEFAULT_DOWNLOAD;
}

/** protocol.MdmApp record for tekit itself, from the analysed release APK. */
function localSelfApp(analysis, appConfig) {
    if (analysis.signature === null || analysis.signature === undefined) {
        throw new Error('APK 未签名或无法读取签名，不能生成 selfApp');
    }
    const download = downloadConfig(appConfig);
    return {
        ...SELF_APP,
        packageName: SELF_PACKAGE,
        downloadUrl: `${download.scheme}://${download.host}${download.pathPrefix}${analysis.md5}.apk`,
        versionCode: analysis.versionCode,
        versionName: analysis.versionName,
        size: analysis.size,
        signature: analysis.signature,
        md5: analysis.md5,
    };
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

/** protocol.BootstrapConfig v3 pushed to state/bootstrap.json. */
function bootstrapConfig(selfApp, appConfig) {
    return {
        version: BOOTSTRAP_VERSION,
        selfApp,
        appConfig,
    };
}

/** current/teksystemd: fixed launcher of the Kotlin daemon. */
function teksystemdScript() {
    return `#!/system/bin/sh
exec /system/bin/app_process -Djava.class.path=${REMOTE_APK} /system/bin --nice-name=teksystemd ${SYSTEMD_MAIN} "$@"
`;
}

/** bootstrap.sh: what the engineer-mode helper runs inside the device shell. */
function bootstrapScript() {
    return `#!/system/bin/sh
exec sh ${REMOTE_SYSTEMD} --bootstrap
`;
}

/** Rootd control token: 32 lowercase hex characters, stable per install if the file survives. */
function token() {
    return crypto.randomBytes(16).toString('hex');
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

/**
 * Creates the deployment directories (root 0777, current 0755, staging/state/
 * previous 0777) and removes what previous installers left behind: the old
 * scattered /data/local/tmp/tekit-* files, the current release, the stale
 * status files and the installer helper files.
 */
async function prepareRemoteDir(adb) {
    const command = [
        `mkdir -p ${shellQuote(REMOTE_CURRENT_DIR)} ${shellQuote(REMOTE_STAGING_DIR)} ` +
        `${shellQuote(REMOTE_STATE_DIR)} ${shellQuote(REMOTE_PREVIOUS_DIR)}`,
        `chmod 0777 ${shellQuote(REMOTE_DIR)}`,
        `chmod 0755 ${shellQuote(REMOTE_CURRENT_DIR)}`,
        `chmod 0777 ${shellQuote(REMOTE_STAGING_DIR)} ${shellQuote(REMOTE_STATE_DIR)} ` +
        `${shellQuote(REMOTE_PREVIOUS_DIR)}`,
        'rm -f /data/local/tmp/tekit-*',
        `rm -rf ${shellQuote(REMOTE_CURRENT_DIR)}/*`,
        `rm -f ${shellQuote(`${REMOTE_STATE_DIR}/state.json`)} ` +
        `${shellQuote(`${REMOTE_STATE_DIR}/update.json`)}`,
        `rm -f ${shellQuote(REMOTE_UI_JAR)} ${shellQuote(REMOTE_UI_DUMP)} ` +
        `${shellQuote(REMOTE_BOOTSTRAP_SCRIPT)}`,
    ].join(' && ');
    const result = await adb.shell(command, { timeoutMs: 60_000 });
    if (result.code !== 0) {
        throw new Error(
            `准备 ${REMOTE_DIR} 失败（exit ${result.code}）: ` +
            `${(result.stderr || result.stdout || '').trim()}`,
        );
    }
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

/** Pushes one complete release plus its bootstrap input. */
async function pushRelease(adb, stage, { jarPath, logger = log }) {
    await prepareRemoteDir(adb);

    logger(`推送 APK 到 ${REMOTE_APK}`);
    await pushFile(adb, path.join(stage, 'tekit.apk'), REMOTE_APK);

    logger(`推送 tekrootd 到 ${REMOTE_ROOTD}`);
    await pushExecutable(adb, path.join(stage, 'tekrootd'), REMOTE_ROOTD);

    logger(`推送 teksystemd 到 ${REMOTE_SYSTEMD}`);
    await pushExecutable(adb, path.join(stage, 'teksystemd'), REMOTE_SYSTEMD);

    logger(`推送版本清单到 ${REMOTE_VERSION}`);
    await pushFile(adb, path.join(stage, 'version.json'), REMOTE_VERSION);

    logger(`推送 bootstrap 配置到 ${REMOTE_BOOTSTRAP_CONFIG}`);
    await pushFile(adb, path.join(stage, 'bootstrap.json'), REMOTE_BOOTSTRAP_CONFIG);

    logger(`推送 rootd token 到 ${REMOTE_TOKEN}`);
    await pushFile(adb, path.join(stage, 'token'), REMOTE_TOKEN);

    logger(`推送启动脚本到 ${REMOTE_BOOTSTRAP_SCRIPT}`);
    await pushExecutable(adb, path.join(stage, 'bootstrap.sh'), REMOTE_BOOTSTRAP_SCRIPT);

    logger(`推送 uiautomator helper 到 ${REMOTE_UI_JAR}`);
    await adb.push(jarPath, REMOTE_UI_JAR);
    const chmod = await adb.shell(`chmod 644 ${shellQuote(REMOTE_UI_JAR)}`);
    if (chmod.code !== 0) {
        throw new Error(`chmod 644 ${REMOTE_UI_JAR} 失败（exit ${chmod.code}）`);
    }
}

/** Writes every generated device file into the local staging directory. */
function prepareStage(stage, { apkPath, analysis, appConfig, abi }) {
    const selfApp = localSelfApp(analysis, appConfig);
    fs.copyFileSync(apkPath, path.join(stage, 'tekit.apk'));
    fs.writeFileSync(path.join(stage, 'tekrootd'), extractApkEntry(apkPath, ROOTD_ASSET_TEMPLATE(abi)));
    fs.writeFileSync(path.join(stage, 'teksystemd'), teksystemdScript(), 'utf8');
    fs.writeFileSync(path.join(stage, 'version.json'), `${JSON.stringify(releaseManifest(analysis), null, 2)}\n`, 'utf8');
    fs.writeFileSync(
        path.join(stage, 'bootstrap.json'),
        `${JSON.stringify(bootstrapConfig(selfApp, appConfig), null, 2)}\n`,
        'utf8',
    );
    fs.writeFileSync(path.join(stage, 'token'), token(), 'utf8');
    fs.writeFileSync(path.join(stage, 'bootstrap.sh'), bootstrapScript(), 'utf8');
    return selfApp;
}

async function startApp(adb, logger) {
    logger(`启动 App ${APP_COMPONENT}`);
    const result = await adb.shell(`am start -n ${APP_COMPONENT}`, { timeoutMs: 30_000 });
    if (result.code !== 0) {
        throw new Error(
            `启动 ${APP_COMPONENT} 失败（exit ${result.code}）: ${(result.stderr || result.stdout || '').trim()}`,
        );
    }
}

async function cleanupHelperFiles(adb, logger) {
    const result = await adb.shell(
        `rm -f ${shellQuote(REMOTE_UI_JAR)} ${shellQuote(REMOTE_BOOTSTRAP_SCRIPT)} ${shellQuote(REMOTE_UI_DUMP)}`,
    );
    if (result.code !== 0) {
        logger(`清理 installer 辅助文件失败（exit ${result.code}），忽略`);
    }
}

/**
 * Runs the whole first deployment. Everything device-specific is injectable so
 * the tests can drive the flow without adb or a real APK.
 */
async function run(config, options = {}) {
    const logger = options.log ?? log;
    const discovery = options.discovery ?? new Adb({ executable: resolveAdb() });
    const selected = await waitForSingleDevice(discovery, options.adbWaitTimeoutMs);
    logger(`绑定设备 ${selected.serial}`);
    const adb = options.adb ??
        new Adb({ executable: discovery.executable, serial: selected.serial });

    const info = await readDeviceInfo(adb);
    logger(`SN ${info.serial}，${info.manufacturer} ${info.model}，SDK ${info.sdkInt}`);

    const apkPath = options.localApk ?? localApkPath();
    const analysis = options.apkAnalysis ?? analyzeApk(apkPath);
    const selfApp = localSelfApp(analysis, config.appConfig);
    logger(`本地 tekit APK：${selfApp.versionName} (${selfApp.versionCode}) ${selfApp.md5}`);

    const abi = await deviceAbi(adb);
    logger(`设备 ABI ${abi}`);
    const jarPath = options.helperJarPath ?? helperJar();
    if (!fs.existsSync(jarPath)) {
        throw new Error(`找不到 uiautomator helper: ${jarPath}`);
    }

    const stage = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-'));
    try {
        prepareStage(stage, { apkPath, analysis, appConfig: config.appConfig, abi });
        await pushRelease(adb, stage, { jarPath, logger });
    } finally {
        fs.rmSync(stage, { recursive: true, force: true });
    }

    logger(`打开工程模式并执行 ${BOOTSTRAP_COMMAND}`);
    await runBootstrap(adb, ENGINEER_ACTIVITY, BOOTSTRAP_COMMAND, logger);

    const timeoutMs = options.bootstrapTimeoutMs ?? BOOTSTRAP_TIMEOUT_SEC * 1000;
    logger(`等待 bootstrap 状态（最多 ${Math.round(timeoutMs / 1000)} 秒）`);
    let appStarted = false;
    const status = await waitForPhase(adb, {
        accept: (value) => ['complete', 'failed'].includes(value.phase),
        onStatus: async (value) => {
            logger(`状态 ${value.phase}${value.detail ? `：${value.detail}` : ''}`);
            if (value.phase === 'app_installed' && !appStarted) {
                appStarted = true;
                await startApp(adb, logger);
            }
        },
        timeoutMs,
        pollIntervalMs: options.pollIntervalMs,
    });

    if (status === null) {
        throw new Error(`等待 bootstrap 状态超时，始终没有读到 ${REMOTE_STATE_DIR}/state.json`);
    }
    if (status.phase === 'failed') {
        throw new Error(`bootstrap 失败：${status.detail || '没有细节'}`);
    }
    if (status.phase !== 'complete') {
        throw new Error(
            `等待 bootstrap 完成超时（${Math.round(timeoutMs / 1000)} 秒），最后状态 ${status.phase}` +
            (status.detail ? `：${status.detail}` : ''),
        );
    }

    logger('bootstrap 完成，清理 installer 辅助文件');
    await cleanupHelperFiles(adb, logger);
    logger('tekit 已部署并完成 bootstrap。');
}

module.exports = {
    ADB_WAIT_TIMEOUT_SEC,
    APP_COMPONENT,
    BOOTSTRAP_COMMAND,
    BOOTSTRAP_TIMEOUT_SEC,
    BOOTSTRAP_VERSION,
    DEFAULT_DOWNLOAD,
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
    SELF_APP,
    SELF_PACKAGE,
    SYSTEMD_MAIN,
    bootstrapConfig,
    bootstrapScript,
    cleanupHelperFiles,
    deviceAbi,
    extractApkEntry,
    localApkPath,
    localSelfApp,
    prepareRemoteDir,
    prepareStage,
    readDeviceInfo,
    releaseManifest,
    run,
    startApp,
    teksystemdScript,
    token,
    waitForSingleDevice,
};
