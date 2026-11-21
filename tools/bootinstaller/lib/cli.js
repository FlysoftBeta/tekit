'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const zlib = require('node:zlib');

const { Adb, resolveAdb, selectDevice, shellQuote } = require('./adb');
const { EngineerUi } = require('./engineer');
const { downloadToFile, requestJson } = require('./http');
const { parseArgs, USAGE } = require('./parse-args');
const { waitForPhase } = require('./status');
const { UsageError } = require('./errors');

const REMOTE_APK = '/data/local/tmp/tekit.apk';
const REMOTE_CMDSRV = '/data/local/tmp/tekit-cmdsrv';
const REMOTE_CONFIG = '/data/local/tmp/tekit-bootstrap.json';
const REMOTE_STATUS = '/data/local/tmp/tekit-bootstrap-status.json';
const REMOTE_SCRIPT = '/data/local/tmp/tekit-eng-bootstrap';
const REMOTE_ENG_SCRIPT = '/data/local/tmp/tekit-eng';
const ENG_MAIN = 'app.tekit.daemon.eng.EngMain';
const ADB_MAIN = 'app.tekit.daemon.adb.AdbMain';

function log(message) {
    console.log(`[bootinstaller] ${message}`);
}

function apiUrl(server, path) {
    const url = new URL(server);
    url.pathname = `${url.pathname.replace(/\/+$/, '')}${path}`;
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

async function fetchApk(server, token, packageName, destination) {
    return downloadToFile({
        url: apiUrl(server, `/api/v1/catalog/${encodeURIComponent(packageName)}/apk`),
        destPath: destination,
        headers: { Authorization: `Bearer ${token}` },
    });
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

function bootstrapConfig(payload) {
    return {
        version: 1,
        config: payload.config,
        selfApp: payload.selfApp,
        bootNetwork: {
            apkPath: REMOTE_APK,
            spec: payload.bootNetwork,
        },
    };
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

async function run(options) {
    const adbPath = resolveAdb({ explicitPath: options.adb });
    const discovery = new Adb({ executable: adbPath });
    const devices = await discovery.devices();
    const selected = selectDevice(devices, options.serial);
    if (selected.state !== 'device') {
        throw new Error(`设备 ${selected.serial} 的状态是 ${selected.state}，不是 device`);
    }
    const adb = new Adb({ executable: adbPath, serial: selected.serial });
    log(`设备 ${selected.serial}`);

    const info = await readDeviceInfo(adb);
    log(`SN ${info.serial}，${info.manufacturer} ${info.model}，SDK ${info.sdkInt}`);

    const registration = await register(options.server, info);
    log(`已在 server 注册设备，token ${registration.token.slice(0, 8)}…`);
    const payload = await fetchBootstrap(options.server, registration.token, registration.serial);
    log(`bootstrap 数据：self=${payload.selfApp.packageName} ${payload.selfApp.versionName}，` +
        `boot network ${payload.bootNetwork.serverHost}${payload.bootNetwork.apkPathPrefix}`);

    const stage = fs.mkdtempSync(path.join(os.tmpdir(), 'tekit-bootinstaller-'));
    try {
        const localApk = path.join(stage, 'tekit.apk');
        if (options.apk !== null) {
            const source = path.resolve(options.apk);
            const stat = fs.statSync(source);
            if (!stat.isFile()) {
                throw new UsageError(`--apk 不是文件: ${source}`, USAGE);
            }
            fs.copyFileSync(source, localApk);
            log(`使用本地 APK ${source}`);
        } else {
            log('从 server 下载 tekit APK…');
            await fetchApk(options.server, registration.token, payload.selfApp.packageName, localApk);
        }

        const md5 = await md5File(localApk);
        if (md5 !== payload.selfApp.md5) {
            throw new Error(`APK MD5 不匹配：期望 ${payload.selfApp.md5}，实际 ${md5}`);
        }
        const size = fs.statSync(localApk).size;
        if (size !== payload.selfApp.size) {
            throw new Error(`APK 大小不匹配：期望 ${payload.selfApp.size}，实际 ${size}`);
        }

        const configPath = path.join(stage, 'tekit-bootstrap.json');
        fs.writeFileSync(configPath, `${JSON.stringify(bootstrapConfig(payload), null, 2)}\n`, 'utf8');
        const scriptPath = path.join(stage, 'tekit-eng-bootstrap');
        fs.writeFileSync(scriptPath, bootstrapScript(), 'utf8');
        const engScriptPath = path.join(stage, 'tekit-eng');
        fs.writeFileSync(engScriptPath, activationScript(payload.selfApp.packageName), 'utf8');
        const statusPath = path.join(stage, 'tekit-bootstrap-status.json');
        fs.writeFileSync(statusPath, '', 'utf8');

        log(`推送 APK 到 ${REMOTE_APK}`);
        await pushFile(adb, localApk, REMOTE_APK);

        const abi = await deviceAbi(adb);
        const localCmdsrv = path.join(stage, 'tekit-cmdsrv');
        fs.writeFileSync(localCmdsrv, extractApkEntry(localApk, `assets/cmdsrv/${abi}/tekit-cmdsrv`));
        log(`推送 cmdsrv 到 ${REMOTE_CMDSRV}（${abi}）`);
        await adb.push(localCmdsrv, REMOTE_CMDSRV);
        const cmdsrvMode = await adb.shell(`chmod 755 ${quote(REMOTE_CMDSRV)}`);
        if (cmdsrvMode.code !== 0) {
            throw new Error(`chmod 755 ${REMOTE_CMDSRV} 失败（exit ${cmdsrvMode.code}）`);
        }

        log(`推送 bootstrap 配置到 ${REMOTE_CONFIG}`);
        await pushFile(adb, configPath, REMOTE_CONFIG);
        log(`推送启动脚本到 ${REMOTE_SCRIPT}`);
        await adb.push(scriptPath, REMOTE_SCRIPT);
        const chmod = await adb.shell(`chmod 755 ${quote(REMOTE_SCRIPT)}`);
        if (chmod.code !== 0) {
            throw new Error(`chmod 755 ${REMOTE_SCRIPT} 失败（exit ${chmod.code}）`);
        }
        await adb.push(engScriptPath, REMOTE_ENG_SCRIPT);
        const engMode = await adb.shell(`chmod 755 ${quote(REMOTE_ENG_SCRIPT)}`);
        if (engMode.code !== 0) {
            throw new Error(`chmod 755 ${REMOTE_ENG_SCRIPT} 失败（exit ${engMode.code}）`);
        }

        // The engineering app runs as uid 1000 and cannot create files in /data/local/tmp.
        // Pre-create the status file writable by it; eng writes in place when its temp+rename
        // fallback cannot create a sibling file.
        await adb.push(statusPath, REMOTE_STATUS);
        const statusMode = await adb.shell(`chmod 0666 ${quote(REMOTE_STATUS)}`);
        if (statusMode.code !== 0) {
            throw new Error(`chmod 0666 ${REMOTE_STATUS} 失败（exit ${statusMode.code}）`);
        }

        if (options.installApk) {
            log('通过 adb 安装 tekit APK（跳过 boot network 安装）');
            await adb.install(localApk);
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
        log(`打开工程模式 ${options.engineer}`);
        const ui = new EngineerUi(adb, log);
        await ui.startBootstrap(options.engineer, REMOTE_SCRIPT);

        log(`等待 bootstrap 状态（最多 ${options.timeoutSec} 秒）`);
        const status = await waitForPhase(adb, {
            accept: (value) => ['app_installed', 'complete', 'failed'].includes(value.phase),
            onStatus: (value) => log(
                `状态 ${value.phase}${value.detail ? `：${value.detail}` : ''}`,
            ),
            timeoutMs: options.timeoutSec * 1000,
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

async function main(argv) {
    const options = parseArgs(argv);
    if (options.help) {
        console.log(USAGE);
        return;
    }
    await run(options);
}

module.exports = {
    apiUrl,
    bootstrapConfig,
    bootstrapScript,
    extractApkEntry,
    main,
    md5File,
    readDeviceInfo,
};
