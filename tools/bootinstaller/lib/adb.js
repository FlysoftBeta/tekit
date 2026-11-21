'use strict';

const { spawn } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const DEFAULT_TIMEOUT_MS = 30_000;
const SAFE_SHELL_WORD = /^[A-Za-z0-9_@%+,:=./-]+$/;
const MAX_FAILURE_DETAIL_CHARS = 2000;

/** Quote one word so the device-side `/system/bin/sh` sees it literally. */
function shellQuote(value) {
    if (typeof value !== 'string') {
        throw new TypeError('shellQuote 需要字符串');
    }
    if (value === '') {
        return "''";
    }
    if (SAFE_SHELL_WORD.test(value)) {
        return value;
    }
    return `'${value.replace(/'/g, "'\\''")}'`;
}

function buildShellCommand(...parts) {
    return parts.map(shellQuote).join(' ');
}

function executableName(platform) {
    return platform === 'win32' ? 'adb.exe' : 'adb';
}

function sdkRootCandidates(env, platform, homeDir) {
    const roots = [];
    for (const key of ['ANDROID_HOME', 'ANDROID_SDK_ROOT']) {
        const root = env[key];
        if (typeof root === 'string' && root !== '') {
            roots.push(root);
        }
    }
    if (platform === 'win32') {
        if (typeof env.LOCALAPPDATA === 'string' && env.LOCALAPPDATA !== '') {
            roots.push(path.join(env.LOCALAPPDATA, 'Android', 'Sdk'));
        }
    } else if (platform === 'darwin') {
        roots.push(path.join(homeDir, 'Library', 'Android', 'sdk'));
    } else {
        roots.push(path.join(homeDir, 'Android', 'Sdk'));
    }
    return roots;
}

/**
 * Find the adb executable. `--adb` wins; otherwise the Android SDK locations are
 * searched before PATH so a stale adb shim on PATH is never preferred over the SDK.
 */
function resolveAdb({
    explicitPath = null,
    env = process.env,
    platform = process.platform,
    homeDir = os.homedir(),
    fileExists = (candidate) => fs.existsSync(candidate),
    pathDelimiter = path.delimiter,
} = {}) {
    const executable = executableName(platform);
    if (explicitPath !== null) {
        if (fileExists(explicitPath)) {
            return explicitPath;
        }
        throw new Error(`找不到 adb：--adb 指定的文件不存在（${explicitPath}）`);
    }
    const checked = [];
    const seen = new Set();
    const consider = (candidate) => {
        if (seen.has(candidate)) {
            return null;
        }
        seen.add(candidate);
        checked.push(candidate);
        return fileExists(candidate) ? candidate : null;
    };
    for (const root of sdkRootCandidates(env, platform, homeDir)) {
        const found = consider(path.join(root, 'platform-tools', executable));
        if (found !== null) {
            return found;
        }
    }
    const pathValue = typeof env.PATH === 'string' ? env.PATH : '';
    for (const dir of pathValue.split(pathDelimiter)) {
        if (dir === '') {
            continue;
        }
        const found = consider(path.join(dir, executable));
        if (found !== null) {
            return found;
        }
    }
    throw new Error(`找不到 adb。请用 --adb 指定 adb 路径，或设置 ANDROID_HOME。已检查:\n  ${checked.join('\n  ')}`);
}

/** Parse `adb devices` output into `{serial, state}` entries. */
function parseDevices(output) {
    const devices = [];
    for (const line of output.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (trimmed === '' || trimmed === 'List of devices attached' || trimmed.startsWith('*') || trimmed.startsWith('adb server')) {
            continue;
        }
        const parts = trimmed.split(/\s+/);
        if (parts.length < 2) {
            continue;
        }
        devices.push({ serial: parts[0], state: parts[1] });
    }
    return devices;
}

function describeDevices(devices) {
    if (devices.length === 0) {
        return '（没有设备）';
    }
    return devices.map((device) => `${device.serial}(${device.state})`).join(', ');
}

function selectDevice(devices, requestedSerial = null) {
    if (requestedSerial !== null) {
        const match = devices.find((device) => device.serial === requestedSerial);
        if (match === undefined) {
            throw new Error(`--serial ${requestedSerial} 不在 adb 设备列表里。当前设备: ${describeDevices(devices)}`);
        }
        if (match.state !== 'device') {
            throw new Error(`设备 ${requestedSerial} 的状态是 ${match.state}，不是 device。请解锁并在设备上允许 USB 调试后重试。`);
        }
        return match;
    }
    const online = devices.filter((device) => device.state === 'device');
    if (online.length === 1) {
        return online[0];
    }
    if (online.length === 0) {
        throw new Error(`没有在线的 adb 设备。当前设备: ${describeDevices(devices)}。请连接设备并允许 USB 调试。`);
    }
    throw new Error(`有多个在线 adb 设备，请用 --serial 指定: ${online.map((device) => device.serial).join(', ')}`);
}

function truncate(text) {
    const trimmed = text.trim();
    if (trimmed.length <= MAX_FAILURE_DETAIL_CHARS) {
        return trimmed;
    }
    return `${trimmed.slice(0, MAX_FAILURE_DETAIL_CHARS)}…`;
}

/** Format a failed adb invocation with its exit code and the device-side output. */
function formatAdbFailure(context, result) {
    const lines = [`${context} 失败（exit ${result.code}）`];
    if (result.stderr && result.stderr.trim() !== '') {
        lines.push(`stderr: ${truncate(result.stderr)}`);
    }
    if (result.stdout && result.stdout.trim() !== '') {
        lines.push(`stdout: ${truncate(result.stdout)}`);
    }
    return lines.join('\n');
}

function runProcess(executable, argv, timeoutMs) {
    return new Promise((resolve, reject) => {
        let child;
        try {
            child = spawn(executable, argv, { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
        } catch (error) {
            reject(new Error(`无法运行 adb（${executable}）: ${error.message}`));
            return;
        }
        let stdout = '';
        let stderr = '';
        let spawnError = null;
        let timedOut = false;
        const timer = setTimeout(() => {
            timedOut = true;
            child.kill();
        }, timeoutMs);
        timer.unref();
        child.stdout.setEncoding('utf8');
        child.stderr.setEncoding('utf8');
        child.stdout.on('data', (chunk) => {
            stdout += chunk;
        });
        child.stderr.on('data', (chunk) => {
            stderr += chunk;
        });
        child.on('error', (error) => {
            spawnError = error;
        });
        child.on('close', (code) => {
            clearTimeout(timer);
            if (spawnError !== null) {
                reject(new Error(`无法运行 adb（${executable}）: ${spawnError.message}`));
                return;
            }
            if (timedOut) {
                reject(new Error(`adb 命令超时（${timeoutMs} ms）: ${executable} ${argv.join(' ')}`));
                return;
            }
            if (code === null) {
                reject(new Error(`adb 命令异常结束: ${executable} ${argv.join(' ')}`));
                return;
            }
            resolve({ code, stdout, stderr });
        });
    });
}

class Adb {
    constructor({ executable, serial = null, defaultTimeoutMs = DEFAULT_TIMEOUT_MS }) {
        if (typeof executable !== 'string' || executable === '') {
            throw new Error('Adb 需要 adb 可执行文件路径');
        }
        this.executable = executable;
        this.serial = serial;
        this.defaultTimeoutMs = defaultTimeoutMs;
    }

    commandArgs(args) {
        return this.serial === null ? [...args] : ['-s', this.serial, ...args];
    }

    /** Run adb and resolve with `{code, stdout, stderr}`; a non-zero exit is not an exception. */
    run(args, { timeoutMs = this.defaultTimeoutMs } = {}) {
        return runProcess(this.executable, this.commandArgs(args), timeoutMs);
    }

    shell(command, options) {
        return this.run(['shell', command], options);
    }

    async shellChecked(command, options) {
        const result = await this.shell(command, options);
        if (result.code !== 0) {
            throw new Error(formatAdbFailure(`adb shell ${command}`, result));
        }
        return result;
    }

    async devices(options) {
        const result = await this.run(['devices'], options);
        if (result.code !== 0) {
            throw new Error(formatAdbFailure('adb devices', result));
        }
        return parseDevices(result.stdout);
    }

    async getprop(name, options) {
        const result = await this.shellChecked(`getprop ${shellQuote(name)}`, options);
        return result.stdout.trim();
    }

    async push(localPath, remotePath, options) {
        const result = await this.run(['push', localPath, remotePath], options);
        if (result.code !== 0) {
            throw new Error(formatAdbFailure(`adb push ${localPath} ${remotePath}`, result));
        }
        return result;
    }

    async install(localPath, options = {}) {
        const result = await this.run(['install', '-r', localPath], {
            timeoutMs: 300_000,
            ...options,
        });
        if (result.code !== 0) {
            throw new Error(formatAdbFailure(`adb install ${localPath}`, result));
        }
        return result;
    }
}

module.exports = {
    Adb,
    buildShellCommand,
    formatAdbFailure,
    parseDevices,
    resolveAdb,
    selectDevice,
    shellQuote,
};
