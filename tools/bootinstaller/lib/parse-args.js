'use strict';

const { UsageError } = require('./errors');

const DEFAULTS = Object.freeze({
    engineer: 'com.sprd.engineermode/.EngineerModeActivity',
    timeoutSec: 1800,
});

const USAGE = `tekit boot installer：通过 adb 把 tekit 推送到目的机，并在工程模式里启动 bootstrap eng。

用法:
  node bootinstaller.js --server <url> [选项]

选项:
  --server <url>              server 地址（http:// 或 https://），必填
  --apk <path>                tekit APK；缺省从 server 应用目录下载 selfPackage 的 APK
  --serial <sn>               adb 设备序列号；缺省要求只有一个在线设备
  --install-apk                推送后直接用 adb 安装 APK，跳过 boot network 安装
  --engineer <pkg/.Activity>  工程模式 Activity（默认 ${DEFAULTS.engineer}）
  --timeout <sec>             启动工程模式后等待安装完成的秒数（默认 ${DEFAULTS.timeoutSec}）
  --adb <path>                adb 可执行文件；缺省按 ANDROID_HOME / ANDROID_SDK_ROOT / SDK 默认路径 / PATH 查找
  -h, --help                  显示本帮助
`;

function parseServer(value) {
    let url;
    try {
        url = new URL(value);
    } catch {
        throw new UsageError(`--server 不是合法的 URL: ${value}`, USAGE);
    }
    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
        throw new UsageError(`--server 必须以 http:// 或 https:// 开头: ${value}`, USAGE);
    }
    if (url.search !== '' || url.hash !== '') {
        throw new UsageError(`--server 不能带 query 或 fragment: ${value}`, USAGE);
    }
    return value.replace(/\/+$/, '');
}

function parseTimeout(value) {
    if (!/^[0-9]+$/.test(value)) {
        throw new UsageError(`--timeout 必须是正整数秒数: ${value}`, USAGE);
    }
    const seconds = Number(value);
    if (seconds <= 0) {
        throw new UsageError(`--timeout 必须大于 0: ${value}`, USAGE);
    }
    return seconds;
}

function parseEngineer(value) {
    if (!/^[^\s/]+\/\S+$/.test(value)) {
        throw new UsageError(`--engineer 必须是 <包名>/<Activity> 形式: ${value}`, USAGE);
    }
    return value;
}

function parseArgs(argv) {
    const options = {
        server: null,
        apk: null,
        serial: null,
        installApk: false,
        engineer: DEFAULTS.engineer,
        timeoutSec: DEFAULTS.timeoutSec,
        adb: null,
        help: false,
    };
    for (let index = 0; index < argv.length; index += 1) {
        const raw = argv[index];
        if (raw === '-h' || raw === '--help') {
            options.help = true;
            continue;
        }
        if (raw === '--install-apk') {
            options.installApk = true;
            continue;
        }
        if (!raw.startsWith('--')) {
            throw new UsageError(`无法识别的参数: ${raw}`, USAGE);
        }
        const equals = raw.indexOf('=');
        const name = equals === -1 ? raw : raw.slice(0, equals);
        let inlineValue = equals === -1 ? null : raw.slice(equals + 1);
        const takeValue = () => {
            if (inlineValue === null) {
                index += 1;
                if (index >= argv.length) {
                    throw new UsageError(`选项 ${name} 缺少值`, USAGE);
                }
                inlineValue = argv[index];
            }
            if (inlineValue === '') {
                throw new UsageError(`选项 ${name} 的值不能为空`, USAGE);
            }
            return inlineValue;
        };
        switch (name) {
            case '--server':
                options.server = parseServer(takeValue());
                break;
            case '--apk':
                options.apk = takeValue();
                break;
            case '--serial':
                options.serial = takeValue();
                break;
            case '--engineer':
                options.engineer = parseEngineer(takeValue());
                break;
            case '--timeout':
                options.timeoutSec = parseTimeout(takeValue());
                break;
            case '--adb':
                options.adb = takeValue();
                break;
            default:
                throw new UsageError(`未知选项: ${name}`, USAGE);
        }
    }
    if (options.help) {
        return options;
    }
    if (options.server === null) {
        throw new UsageError('缺少 --server', USAGE);
    }
    return options;
}

module.exports = { DEFAULTS, USAGE, parseArgs };
