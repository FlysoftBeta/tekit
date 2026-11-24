'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const zlib = require('node:zlib');

const { Adb, resolveAdb, shellQuote } = require('./adb');
const { runBootstrap } = require('./uiautomator');
const { download, requestJson } = require('./http');
const { analyzeApk } = require('../../catalog/src/apk');
const { waitForPhase } = require('./status');

const REMOTE_DIR = '/data/local/tmp/tekit';
const REMOTE_APK = `${REMOTE_DIR}/tekit.apk`;
const REMOTE_CMDSRV = `${REMOTE_DIR}/cmdsrv`;
const REMOTE_CONFIG = `${REMOTE_DIR}/bootstrap.json`;
const REMOTE_STATUS = `${REMOTE_DIR}/state.json`;
const REMOTE_SCRIPT = `${REMOTE_DIR}/bootstrap.sh`;
const BOOTSTRAP_COMMAND = `sh ${REMOTE_SCRIPT}`;
const REMOTE_ENG_SCRIPT = `${REMOTE_DIR}/activate.sh`;
const LEGACY_REMOTE_FILES = [
    '/data/local/tmp/tekit.apk',
    '/data/local/tmp/tekit-cmdsrv',
    '/data/local/tmp/tekit-bootstrap.json',
    '/data/local/tmp/tekit-bootstrap-status.json',
    '/data/local/tmp/tekit-eng-bootstrap',
    '/data/local/tmp/tekit-eng',
    '/data/local/tmp/tekit-bootstrap-rebooted',
    '/data/local/tmp/tekit-installer-ui.xml',
    '/data/local/tmp/tekit-uiautomator.jar',
];
const ENG_MAIN = 'app.tekit.daemon.eng.EngMain';
const ADB_MAIN = 'app.tekit.daemon.adb.AdbMain';

const ENGINEER_ACTIVITY = 'com.sprd.engineermode/.EngineerModeActivity';
const BOOTSTRAP_TIMEOUT_SEC = 1800;
const ADB_WAIT_TIMEOUT_SEC = 120;
const BOOT_WAIT_TIMEOUT_SEC = 300;
const SELF_APP = { appId: 1922656, name: 'tekit', rating: 5 };
const SELF_PACKAGE = 'app.tekit';
const DEFAULT_DOWNLOAD = { scheme: 'https', host: 'api.changyan.com', pathPrefix: '/tekit/apk/' };
const VPN_PACKAGES = ['com.iflytek.mdmstore', 'com.iflytek.mdmservice'];
/** eng serves the pushed APK from loopback during bootstrap; [bootstrapConfig] points MDM at it. */
const LOCAL_APK_BASE_URL = 'http://127.0.0.1:18080';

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

function localSelfApp(apkPath) {
    const analysis = analyzeApk(apkPath);
    if (analysis.signature === null) throw new Error(`APK 未签名或无法读取签名: ${apkPath}`);
    return {
        ...SELF_APP,
        packageName: SELF_PACKAGE,
        downloadUrl: `${LOCAL_APK_BASE_URL}/${analysis.md5}.apk`,
        versionCode: analysis.versionCode,
        versionName: analysis.versionName,
        size: analysis.size,
        signature: analysis.signature,
        md5: analysis.md5,
    };
}

function log(message) {
    console.log(`[installer] ${message}`);
}

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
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

async function waitForSerial(discovery, serial, timeoutMs) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        const devices = await discovery.devices();
        if (devices.some((device) => device.serial === serial && device.state === 'device')) {
            return;
        }
        await delay(1_000);
    }
    throw new Error(`重启后等待 adb 设备 ${serial} 超时（${Math.round(timeoutMs / 1000)} 秒）`);
}

async function waitForBoot(adb, timeoutMs = BOOT_WAIT_TIMEOUT_SEC * 1000) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        try {
            const completed = (await adb.getprop('sys.boot_completed', { timeoutMs: 10_000 })).trim();
            if (completed === '1') return;
        } catch {
            // adbd/boot is not ready yet.
        }
        await delay(1_000);
    }
    throw new Error(`等待设备启动完成超时（${Math.round(timeoutMs / 1000)} 秒）`);
}

async function readState(adb) {
    const result = await adb.shell(`cat ${quote(REMOTE_STATUS)} 2>/dev/null`);
    if (result.code !== 0 || result.stdout.trim() === '') return null;
    try {
        return JSON.parse(result.stdout);
    } catch {
        return null;
    }
}

async function writeState(adb, state) {
    const temp = path.join(os.tmpdir(), `tekit-state-${process.pid}-${Date.now()}.json`);
    try {
        fs.writeFileSync(temp, `${JSON.stringify(state, null, 2)}\n`, 'utf8');
        await adb.push(temp, REMOTE_STATUS);
        const mode = await adb.shell(`chmod 0666 ${quote(REMOTE_STATUS)}`);
        if (mode.code !== 0) {
            throw new Error(`chmod 0666 ${REMOTE_STATUS} 失败（exit ${mode.code}）`);
        }
    } finally {
        fs.rmSync(temp, { force: true });
    }
}

async function prepareRemoteDir(adb) {
    const cleanup = LEGACY_REMOTE_FILES.map((file) => quote(file)).join(' ');
    const result = await adb.shell(
        `mkdir -p ${quote(REMOTE_DIR)} && chmod 0777 ${quote(REMOTE_DIR)} && rm -f ${cleanup}`,
    );
    if (result.code !== 0) {
        throw new Error(`创建 ${REMOTE_DIR} 失败（exit ${result.code}）: ${(result.stderr || '').trim()}`);
    }
}

async function waitForRebootStarted(adb) {
    const deadline = Date.now() + 30_000;
    while (Date.now() < deadline) {
        try {
            const completed = (await adb.getprop('sys.boot_completed', { timeoutMs: 2_000 })).trim();
            if (completed !== '1') return;
        } catch {
            return;
        }
        await delay(500);
    }
    throw new Error('adb reboot 后 30 秒内设备仍未开始重启');
}

async function rebootAndWait(discovery, adb, serial) {
    log(`重启设备 ${serial}，让 MDM 写入生效到 ROM 安装白名单`);
    const result = await adb.run(['reboot'], { timeoutMs: 15_000 });
    if (result.code !== 0) {
        throw new Error(`adb reboot 失败（exit ${result.code}）: ${(result.stderr || '').trim()}`);
    }
    await waitForRebootStarted(adb);
    await waitForSerial(discovery, serial, BOOT_WAIT_TIMEOUT_SEC * 1000);
    log('设备重新连上 adb，等待启动完成');
    await waitForBoot(adb);
    log('设备启动完成');
}

function apiUrl(server, apiPath) {
    const url = new URL(server);
    url.pathname = `${url.pathname.replace(/\/+$/, '')}${apiPath}`;
    url.search = '';
    url.hash = '';
    return url.toString();
}

function quote(value) {
    return shellQuote(value);
}

function md5File(file) {
    return new Promise((resolve, reject) => {
        const hash = crypto.createHash('md5');
        const stream = fs.createReadStream(file);
        stream.on('data', (chunk) => hash.update(chunk));
        stream.on('error', reject);
        stream.on('end', () => resolve(hash.digest('hex')));
    });
}

/** Read one uncompressed or deflated entry from a ZIP/APK without external tools. */
function extractApkEntry(apkPath, entryName) {
    const data = fs.readFileSync(apkPath);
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

async function deviceAbi(adb) {
    const abi = (await adb.getprop('ro.product.cpu.abi')).trim();
    if (abi !== 'arm64-v8a' && abi !== 'x86_64') {
        throw new Error(`不支持的 ABI ${abi}；tekit 只提供 arm64-v8a 与 x86_64`);
    }
    return abi;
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

async function register(server, info) {
    return requestJson({
        method: 'POST',
        url: apiUrl(server, '/api/v1/devices'),
        body: {
            serial: info.serial,
            model: info.model,
            manufacturer: info.manufacturer,
            sdkInt: info.sdkInt,
        },
    });
}

async function fetchBootstrap(server, token, serial) {
    return requestJson({
        method: 'GET',
        url: apiUrl(server, `/api/v1/devices/${encodeURIComponent(serial)}/bootstrap`),
        headers: { Authorization: `Bearer ${token}` },
    });
}

/**
 * Download the self APK from the server catalog. The APK is server-owned: the
 * installer never reads a local APK, it only verifies md5/size after downloading.
 */
async function downloadApk(server, token, selfPackage, destination) {
    const url = apiUrl(server, `/api/v1/catalog/${encodeURIComponent(selfPackage)}/apk`);
    await download({
        url,
        headers: { Authorization: `Bearer ${token}` },
        destination,
    });
    return url;
}

function bootstrapScript() {
    return `#!/system/bin/sh
exec app_process -Djava.class.path=${REMOTE_APK} /system/bin --nice-name=tekit-eng ${ENG_MAIN}
`;
}

function activationScript(packageName) {
    return `#!/system/bin/sh
exec app_process -Djava.class.path="$(/system/bin/pm path ${packageName} | /system/bin/head -n 1 | /system/bin/sed 's/^package://')" /system/bin --nice-name=tekit-eng ${ENG_MAIN}
`;
}

/**
 * The bootstrap config eng reads. The MDM download URL is replaced with eng's
 * loopback APK server so the MDM store installs the APK the installer pushed.
 */
function bootstrapConfig(selfApp, appConfig) {
    const firstCatalog = new URL(appConfig.catalogs[0]);
    return {
        version: 2,
        selfApp: {
            ...selfApp,
            downloadUrl: `${LOCAL_APK_BASE_URL}/${selfApp.md5}.apk`,
        },
        appConfig,
        // Compatibility for the pre-catalogs App: it still decodes DeviceConfig until the next
        // App migration. The new App uses appConfig.
        config: {
            serverUrl: firstCatalog.origin,
            token: '',
            selfPackage: SELF_PACKAGE,
            download: appConfig.download ?? DEFAULT_DOWNLOAD,
            mitm: appConfig.mitm ?? { certs: [] },
            vpnPackages: VPN_PACKAGES,
        },
    };
}

async function verifyApk(apkPath, expected) {
    const md5 = await md5File(apkPath);
    if (md5 !== expected.md5) {
        throw new Error(`APK MD5 不匹配：期望 ${expected.md5}，实际 ${md5}`);
    }
    const size = fs.statSync(apkPath).size;
    if (size !== expected.size) {
        throw new Error(`APK 大小不匹配：期望 ${expected.size}，实际 ${size}`);
    }
    return { md5, size };
}

function apkCachePath(cacheDir, md5) {
    if (typeof md5 !== 'string' || !/^[0-9a-f]{32}$/.test(md5)) {
        throw new Error(`invalid APK md5: ${md5}`);
    }
    return path.join(cacheDir, `${md5}.apk`);
}

/** Returns a verified cached APK path, or null when the cache is missing or corrupt. */
async function cachedApk(cacheDir, expected) {
    const file = apkCachePath(cacheDir, expected.md5);
    if (!fs.existsSync(file)) return null;
    try {
        if (fs.statSync(file).size !== expected.size) return null;
        if (await md5File(file) !== expected.md5) return null;
        return file;
    } catch {
        return null;
    }
}

async function startShellDaemon(adb) {
    const command =
        `nohup app_process -Djava.class.path=${quote(REMOTE_APK)} /system/bin ` +
        `--nice-name=tekit-adb ${ADB_MAIN} </dev/null >/dev/null 2>&1 &`;
    const result = await adb.shell(command, { timeoutMs: 15_000 });
    if (result.code !== 0) {
        throw new Error(`启动 adb daemon 失败（exit ${result.code}）: ${(result.stderr || '').trim()}`);
    }
}

async function pushFile(adb, local, remote) {
    await adb.push(local, remote);
    const chmod = await adb.shell(`chmod 644 ${quote(remote)}`);
    if (chmod.code !== 0) {
        throw new Error(`chmod 644 ${remote} 失败（exit ${chmod.code}）: ${(chmod.stderr || '').trim()}`);
    }
}

async function pushExecutable(adb, local, remote) {
    await adb.push(local, remote);
    const chmod = await adb.shell(`chmod 755 ${quote(remote)}`);
    if (chmod.code !== 0) {
        throw new Error(`chmod 755 ${remote} 失败（exit ${chmod.code}）: ${(chmod.stderr || '').trim()}`);
    }
}

async function pushBootstrapFiles(adb, stage, abi) {
    const apkPath = path.join(stage, 'tekit.apk');
    const configPath = path.join(stage, 'tekit-bootstrap.json');
    const scriptPath = path.join(stage, 'tekit-eng-bootstrap');
    const engScriptPath = path.join(stage, 'tekit-eng');
    const localCmdsrv = path.join(stage, 'tekit-cmdsrv');

    await prepareRemoteDir(adb);
    log(`推送 APK 到 ${REMOTE_APK}`);
    await pushFile(adb, apkPath, REMOTE_APK);
    log(`推送 cmdsrv 到 ${REMOTE_CMDSRV}（${abi}）`);
    await pushExecutable(adb, localCmdsrv, REMOTE_CMDSRV);

    log(`推送 bootstrap 配置到 ${REMOTE_CONFIG}`);
    await pushFile(adb, configPath, REMOTE_CONFIG);
    log(`推送启动脚本到 ${REMOTE_SCRIPT}`);
    await pushExecutable(adb, scriptPath, REMOTE_SCRIPT);
    await pushExecutable(adb, engScriptPath, REMOTE_ENG_SCRIPT);
}

async function run(config, options = {}) {
    const adbPath = resolveAdb();
    const discovery = new Adb({ executable: adbPath });
    const selected = await waitForSingleDevice(discovery);
    const adb = new Adb({ executable: adbPath, serial: selected.serial });
    log(`绑定设备 ${selected.serial}`);

    const info = await readDeviceInfo(adb);
    log(`SN ${info.serial}，${info.manufacturer} ${info.model}，SDK ${info.sdkInt}`);

    const localApk = localApkPath();
    const selfApp = localSelfApp(localApk);
    log(`本地 tekit APK：${selfApp.versionName} (${selfApp.versionCode}) ${selfApp.md5}`);

    const stage = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-'));
    let abi;
    try {
        const apkPath = path.join(stage, 'tekit.apk');
        fs.copyFileSync(localApk, apkPath);

        fs.writeFileSync(
            path.join(stage, 'tekit-bootstrap.json'),
            `${JSON.stringify(bootstrapConfig(selfApp, config.appConfig), null, 2)}\n`,
            'utf8',
        );
        fs.writeFileSync(path.join(stage, 'tekit-eng-bootstrap'), bootstrapScript(), 'utf8');
        fs.writeFileSync(
            path.join(stage, 'tekit-eng'),
            activationScript(selfApp.packageName),
            'utf8',
        );

        abi = await deviceAbi(adb);
        fs.writeFileSync(
            path.join(stage, 'tekit-cmdsrv'),
            extractApkEntry(apkPath, `assets/cmdsrv/${abi}/tekit-cmdsrv`),
        );
        await pushBootstrapFiles(adb, stage, abi);
    } catch (error) {
        fs.rmSync(stage, { recursive: true, force: true });
        throw error;
    }

    log('启动 shell 身份的 adb daemon');
    await startShellDaemon(adb);

    try {
        log(`打开工程模式 ${ENGINEER_ACTIVITY}`);
        await runBootstrap(adb, ENGINEER_ACTIVITY, BOOTSTRAP_COMMAND, log);

        log(`等待 bootstrap 状态（最多 ${BOOTSTRAP_TIMEOUT_SEC} 秒）`);
        let status = await waitForPhase(adb, {
            accept: (value) => ['mdm_written', 'app_installed', 'complete', 'failed'].includes(value.phase),
            onStatus: (value) => log(
                `状态 ${value.phase}${value.detail ? `：${value.detail}` : ''}`,
            ),
            timeoutMs: BOOTSTRAP_TIMEOUT_SEC * 1000,
        });
        if (status === null) {
            throw new Error('没有读到 bootstrap 状态文件；确认 eng 已在工程模式中启动');
        }
        if (status.phase === 'failed') {
            throw new Error(`bootstrap 失败：${status.detail || '没有细节'}`);
        }

        if (status.phase !== 'complete') {
            const state = await readState(adb);
            const rebooted = typeof state?.installer?.rebootedAt === 'number';
            if (state?.whitelistedThisBoot === true) {
                log('whitelisted this boot 已确认，跳过重启');
            } else if (rebooted) {
                log('installer 已执行过重启，等待 App 安装完成');
            } else {
                await rebootAndWait(discovery, adb, selected.serial);
                // /data/local/tmp is on userdata and normally survives; re-push anyway so
                // an OEM cleaner that wipes it does not leave eng without its inputs.
                log('重启后重新推送 APK、cmdsrv、配置与脚本');
                await pushBootstrapFiles(adb, stage, abi);
                await writeState(adb, {
                    ...(state ?? {}),
                    version: 1,
                    phase: status.phase,
                    detail: status.detail ?? null,
                    updatedAt: Date.now(),
                    installer: { ...(state?.installer ?? {}), rebootedAt: Date.now() },
                    whitelistedThisBoot: false,
                });
                log('重启后重新启动 shell 身份的 adb daemon');
                await startShellDaemon(adb);
                log('重启后重新打开工程模式启动 eng');
                await runBootstrap(adb, ENGINEER_ACTIVITY, BOOTSTRAP_COMMAND, log);
            }

            log(`等待 tekit 安装（最多 ${BOOTSTRAP_TIMEOUT_SEC} 秒）`);
            status = await waitForPhase(adb, {
                accept: (value) => ['app_installed', 'complete', 'failed'].includes(value.phase),
                onStatus: (value) => log(
                    `状态 ${value.phase}${value.detail ? `：${value.detail}` : ''}`,
                ),
                timeoutMs: BOOTSTRAP_TIMEOUT_SEC * 1000,
            });
        }

        if (status === null) {
            throw new Error('等待 App 安装时没有读到 bootstrap 状态文件');
        }
        if (status.phase === 'failed') {
            throw new Error(`bootstrap 失败：${status.detail || '没有细节'}`);
        }
        log('tekit 已写进 MDM 数据库并完成安装。');
        log('现在请在 MDM 商店里手动安装 tekit，安装后打开 App 并在「应用」页接入需要的应用。');
        log('安装完成后 App 会自动接管；保持设备联网直到 App 成功连接 eng。');
    } finally {
        fs.rmSync(stage, { recursive: true, force: true });
    }
}

module.exports = {
    BOOTSTRAP_COMMAND,
    BOOTSTRAP_TIMEOUT_SEC,
    ENGINEER_ACTIVITY,
    activationScript,
    apiUrl,
    apkCachePath,
    bootstrapConfig,
    bootstrapScript,
    cachedApk,
    downloadApk,
    md5File,
    run,
    verifyApk,
};
