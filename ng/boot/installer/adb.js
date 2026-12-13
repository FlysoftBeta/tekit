'use strict';

// Thin wrapper around the adb executable. Every call is an argv array handed to child_process
// with shell disabled; device-side commands are built with a POSIX quote so an argument with
// spaces or metacharacters stays one word.

const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const DEFAULT_QUICK_TIMEOUT_MS = 20_000;
const DEFAULT_PUSH_TIMEOUT_MS = 120_000;
const MAX_BUFFER_BYTES = 64 * 1024 * 1024;

/** Characters that are safe to pass to a POSIX shell without quoting. */
const SAFE_WORD = /^[A-Za-z0-9_@%+=:,./-]+$/;

class AdbError extends Error {
    constructor(message) {
        super(message);
        this.name = 'AdbError';
    }
}

/** Quotes one word for the device shell; safe words are left untouched. */
function quoteShellArg(value) {
    const text = String(value);
    if (text === '') {
        return "''";
    }
    if (SAFE_WORD.test(text)) {
        return text;
    }
    return `'${text.replace(/'/g, "'\\''")}'`;
}

/** Builds one device-shell command from argv. */
function deviceCommand(args) {
    return args.map(quoteShellArg).join(' ');
}

/** Parses `adb devices -l`; unknown header lines are ignored. */
function parseDevices(output) {
    const devices = [];
    for (const line of String(output).split(/\r?\n/)) {
        const trimmed = line.trim();
        if (trimmed === '' || trimmed.startsWith('List of devices') ||
            trimmed.startsWith('*') || trimmed.startsWith('adb server')) {
            continue;
        }
        const parts = trimmed.split(/\s+/);
        if (parts.length < 2) {
            continue;
        }
        devices.push({
            serial: parts[0],
            state: parts[1],
            details: parts.slice(2),
        });
    }
    return devices;
}

/** Human-readable failure detail for a wrapper result. */
function describeResult(result) {
    if (result.timedOut) {
        return `${result.argv.join(' ')} timed out after ${result.timeoutMs} ms`;
    }
    if (result.error !== null && result.error !== undefined) {
        return `cannot run adb: ${result.error.message ?? String(result.error)}`;
    }
    const parts = [`${result.argv.join(' ')} exited with ${result.code}`];
    const stderr = String(result.stderr ?? '').trim();
    const stdout = String(result.stdout ?? '').trim();
    if (stderr !== '') {
        parts.push(`stderr: ${stderr}`);
    }
    if (stdout !== '') {
        parts.push(`stdout: ${stdout}`);
    }
    return parts.join('\n');
}

/**
 * Finds adb under ANDROID_HOME/ANDROID_SDK_ROOT, %LOCALAPPDATA%\Android\Sdk and PATH.
 * Returns the absolute executable path or throws with every candidate it checked.
 */
function resolveAdb(options = {}) {
    const env = options.env ?? process.env;
    const platform = options.platform ?? process.platform;
    const existsSync = options.existsSync ?? fs.existsSync;
    const executable = platform === 'win32' ? 'adb.exe' : 'adb';
    const candidates = [];
    for (const key of ['ANDROID_HOME', 'ANDROID_SDK_ROOT']) {
        const value = env[key];
        if (typeof value === 'string' && value.trim() !== '') {
            candidates.push(path.join(value.trim(), 'platform-tools', executable));
        }
    }
    if (platform === 'win32' && typeof env.LOCALAPPDATA === 'string' && env.LOCALAPPDATA !== '') {
        candidates.push(path.join(env.LOCALAPPDATA, 'Android', 'Sdk', 'platform-tools', executable));
    }
    const pathValue = env.PATH ?? env.Path ?? '';
    for (const entry of pathValue.split(path.delimiter)) {
        const directory = entry.trim().replace(/^"(.*)"$/, '$1');
        if (directory === '') {
            continue;
        }
        candidates.push(path.join(directory, executable));
    }
    for (const candidate of candidates) {
        if (existsSync(candidate)) {
            return candidate;
        }
    }
    throw new AdbError(
        `cannot find ${executable}; set ANDROID_HOME, add platform-tools to PATH or install ` +
        `the Android SDK. Checked:\n  ${candidates.join('\n  ')}`,
    );
}

/**
 * Creates an adb wrapper bound to one serial (or unbound with `serial: null`).
 *
 * `spawn` is injectable for tests; it must accept the `spawnSync` signature and return
 * `{ status, stdout, stderr, error }`.
 */
function createAdb(options = {}) {
    if (typeof options.adbPath !== 'string' || options.adbPath === '') {
        throw new AdbError('createAdb needs a non-empty adbPath');
    }
    const adbPath = options.adbPath;
    const serial = options.serial ?? null;
    const spawn = options.spawn ?? spawnSync;
    const env = options.env ?? process.env;
    const quickTimeoutMs = options.quickTimeoutMs ?? DEFAULT_QUICK_TIMEOUT_MS;
    const pushTimeoutMs = options.pushTimeoutMs ?? DEFAULT_PUSH_TIMEOUT_MS;

    function run(args, timeoutMs) {
        if (!Array.isArray(args) || args.length === 0) {
            throw new AdbError('adb needs a non-empty argv');
        }
        const argv = serial === null ? args : ['-s', serial, ...args];
        const spawned = spawn(adbPath, argv, {
            encoding: 'utf8',
            timeout: timeoutMs,
            windowsHide: true,
            maxBuffer: MAX_BUFFER_BYTES,
            env,
        });
        const error = spawned === null || spawned === undefined
            ? new Error('child_process returned no result')
            : (spawned.error ?? null);
        const timedOut = error !== null && (error.code === 'ETIMEDOUT' || error.code === 'ABORT_ERR');
        const code = spawned !== null && spawned !== undefined && typeof spawned.status === 'number'
            ? spawned.status
            : null;
        return {
            argv: [adbPath, ...argv],
            serial,
            code,
            stdout: typeof spawned?.stdout === 'string' ? spawned.stdout : '',
            stderr: typeof spawned?.stderr === 'string' ? spawned.stderr : '',
            timedOut,
            error: timedOut ? null : error,
            timeoutMs,
            ok: !timedOut && error === null && code === 0,
        };
    }

    function shell(args, timeoutMs = quickTimeoutMs) {
        const command = Array.isArray(args) ? deviceCommand(args) : String(args);
        return run(['shell', command], timeoutMs);
    }

    return {
        adbPath,
        serial,
        /** A wrapper for the same executable bound to another serial. */
        withSerial(nextSerial) {
            return createAdb({ ...options, serial: nextSerial });
        },
        devices(timeoutMs = quickTimeoutMs) {
            return run(['devices', '-l'], timeoutMs);
        },
        getprop(name, timeoutMs = quickTimeoutMs) {
            return shell(['getprop', name], timeoutMs);
        },
        shell,
        push(local, remote, timeoutMs = pushTimeoutMs) {
            return run(['push', local, remote], timeoutMs);
        },
        pull(remote, local, timeoutMs = pushTimeoutMs) {
            return run(['pull', remote, local], timeoutMs);
        },
        exec(args, timeoutMs = quickTimeoutMs) {
            return run(args, timeoutMs);
        },
    };
}

module.exports = {
    AdbError,
    DEFAULT_PUSH_TIMEOUT_MS,
    DEFAULT_QUICK_TIMEOUT_MS,
    createAdb,
    describeResult,
    deviceCommand,
    parseDevices,
    quoteShellArg,
    resolveAdb,
};
