'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const { Adb, resolveAdb, selectDevice, shellQuote } = require('./adb');
const { EngineerUi } = require('./engineer');
const { downloadToFile, requestJson } = require('./http');
const { parseArgs, USAGE } = require('./parse-args');
const { waitForPhase } = require('./status');
const { UsageError } = require('./errors');

const REMOTE_APK = '/data/local/tmp/tekit.apk';
const REMOTE_CONFIG = '/data/local/tmp/tekit-bootstrap.json';
const REMOTE_SCRIPT = '/data/local/tmp/tekit-eng-bootstrap';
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

        log(`推送 APK 到 ${REMOTE_APK}`);
        await pushFile(adb, localApk, REMOTE_APK);
        log(`推送 bootstrap 配置到 ${REMOTE_CONFIG}`);
        await pushFile(adb, configPath, REMOTE_CONFIG);
        log(`推送启动脚本到 ${REMOTE_SCRIPT}`);
        await adb.push(scriptPath, REMOTE_SCRIPT);
        const chmod = await adb.shell(`chmod 755 ${quote(REMOTE_SCRIPT)}`);
        if (chmod.code !== 0) {
            throw new Error(`chmod 755 ${REMOTE_SCRIPT} 失败（exit ${chmod.code}）`);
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

module.exports = { apiUrl, bootstrapConfig, bootstrapScript, main, md5File, readDeviceInfo };
