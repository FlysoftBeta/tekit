'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const zlib = require('node:zlib');

const { Adb, resolveAdb, selectDevice, shellQuote } = require('./adb');
const { EngineerUi } = require('./engineer');
const { download, requestJson } = require('./http');
const { waitForPhase } = require('./status');

const REMOTE_APK = '/data/local/tmp/tekit.apk';
const REMOTE_CMDSRV = '/data/local/tmp/tekit-cmdsrv';
const REMOTE_CONFIG = '/data/local/tmp/tekit-bootstrap.json';
const REMOTE_STATUS = '/data/local/tmp/tekit-bootstrap-status.json';
const REMOTE_SCRIPT = '/data/local/tmp/tekit-eng-bootstrap';
const REMOTE_ENG_SCRIPT = '/data/local/tmp/tekit-eng';
const ENG_MAIN = 'app.tekit.daemon.eng.EngMain';
const ADB_MAIN = 'app.tekit.daemon.adb.AdbMain';

const ENGINEER_ACTIVITY = 'com.sprd.engineermode/.EngineerModeActivity';
const BOOTSTRAP_TIMEOUT_SEC = 1800;
/** eng serves the pushed APK from loopback during bootstrap; [bootstrapConfig] points MDM at it. */
const LOCAL_APK_BASE_URL = 'http://127.0.0.1:18080';

function log(message) {
    console.log(`[installer] ${message}`);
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
function bootstrapConfig(payload) {
    return {
        version: 1,
        config: payload.config,
        selfApp: {
            ...payload.selfApp,
            downloadUrl: `${LOCAL_APK_BASE_URL}/${payload.selfApp.md5}.apk`,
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

async function run(config) {
    const adbPath = resolveAdb();
    const discovery = new Adb({ executable: adbPath });
    const selected = selectDevice(await discovery.devices());
    const adb = new Adb({ executable: adbPath, serial: selected.serial });
    log(`设备 ${selected.serial}`);

    const info = await readDeviceInfo(adb);
    log(`SN ${info.serial}，${info.manufacturer} ${info.model}，SDK ${info.sdkInt}`);

    const registration = await register(config.server, info);
    log(`已在 server 注册设备，token ${registration.token.slice(0, 8)}…`);
    const payload = await fetchBootstrap(config.server, registration.token, registration.serial);
    log(`bootstrap 数据：self=${payload.selfApp.packageName} ${payload.selfApp.versionName}`);

    const stage = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-installer-'));
    try {
        const apkPath = path.join(stage, 'tekit.apk');
        const apkUrl = await downloadApk(
            config.server,
            registration.token,
            payload.config.selfPackage,
            apkPath,
        );
        log(`已从 server 下载 APK：${apkUrl}`);
        await verifyApk(apkPath, payload.selfApp);

        const configPath = path.join(stage, 'tekit-bootstrap.json');
        fs.writeFileSync(configPath, `${JSON.stringify(bootstrapConfig(payload), null, 2)}\n`, 'utf8');
        const scriptPath = path.join(stage, 'tekit-eng-bootstrap');
        fs.writeFileSync(scriptPath, bootstrapScript(), 'utf8');
        const engScriptPath = path.join(stage, 'tekit-eng');
        fs.writeFileSync(engScriptPath, activationScript(payload.selfApp.packageName), 'utf8');
        const statusPath = path.join(stage, 'tekit-bootstrap-status.json');
        fs.writeFileSync(statusPath, '', 'utf8');

        const abi = await deviceAbi(adb);
        const localCmdsrv = path.join(stage, 'tekit-cmdsrv');
        fs.writeFileSync(localCmdsrv, extractApkEntry(apkPath, `assets/cmdsrv/${abi}/tekit-cmdsrv`));

        log(`推送 APK 到 ${REMOTE_APK}`);
        await pushFile(adb, apkPath, REMOTE_APK);
        log(`推送 cmdsrv 到 ${REMOTE_CMDSRV}（${abi}）`);
        await pushExecutable(adb, localCmdsrv, REMOTE_CMDSRV);

        log(`推送 bootstrap 配置到 ${REMOTE_CONFIG}`);
        await pushFile(adb, configPath, REMOTE_CONFIG);
        log(`推送启动脚本到 ${REMOTE_SCRIPT}`);
        await pushExecutable(adb, scriptPath, REMOTE_SCRIPT);
        await pushExecutable(adb, engScriptPath, REMOTE_ENG_SCRIPT);

        // The engineering app runs as uid 1000 and cannot create files in /data/local/tmp.
        // Pre-create the status file writable by it; eng writes in place when its temp+rename
        // fallback cannot create a sibling file.
        await adb.push(statusPath, REMOTE_STATUS);
        const statusMode = await adb.shell(`chmod 0666 ${quote(REMOTE_STATUS)}`);
        if (statusMode.code !== 0) {
            throw new Error(`chmod 0666 ${REMOTE_STATUS} 失败（exit ${statusMode.code}）: ${(statusMode.stderr || '').trim()}`);
        }
    } finally {
        fs.rmSync(stage, { recursive: true, force: true });
    }

    log('启动 shell 身份的 adb daemon');
    await startShellDaemon(adb);

    const setpropTimer = setInterval(() => {
        adb.shell('setprop persist.sys.cmdservice.enable enable').catch(() => {});
    }, 2_000);
    setpropTimer.unref();
    try {
        log(`打开工程模式 ${ENGINEER_ACTIVITY}`);
        const ui = new EngineerUi(adb, log);
        await ui.startBootstrap(ENGINEER_ACTIVITY, REMOTE_SCRIPT);

        log(`等待 bootstrap 状态（最多 ${BOOTSTRAP_TIMEOUT_SEC} 秒）`);
        const status = await waitForPhase(adb, {
            accept: (value) => ['app_installed', 'complete', 'failed'].includes(value.phase),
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
        log('tekit 已写进 MDM 数据库。');
        log('现在请在 MDM 商店里手动安装 tekit，安装后打开 App 并在「应用」页接入需要的应用。');
        log('安装完成后 App 会自动接管；保持设备联网直到 App 成功连接 eng。');
    } finally {
        clearInterval(setpropTimer);
    }
}

module.exports = {
    BOOTSTRAP_TIMEOUT_SEC,
    ENGINEER_ACTIVITY,
    activationScript,
    apiUrl,
    bootstrapConfig,
    bootstrapScript,
    downloadApk,
    md5File,
    run,
    verifyApk,
};
