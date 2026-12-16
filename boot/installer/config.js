'use strict';

// Installer configuration. The loader owns the envelope only: the outer JSON must be an object
// with an `apk` string. `appConfig` is opaque — any JSON value, or absent — and is kept as the
// exact source text when possible so the installer never re-shapes the payload it passes through.
// The device helper hands the payload to the managed Primary it starts in app.tekit/.SettingsActivity.

const fs = require('node:fs');
const path = require('node:path');

const BOOT_ROOT = path.resolve(__dirname, '..');
const REPO_ROOT = path.resolve(BOOT_ROOT, '..');
const DEFAULT_CONFIG_PATH = path.join(BOOT_ROOT, 'config', 'installer.json');
const DEFAULT_APK_RELATIVE = path.join('update', 'tekit.apk');

const DEFAULT_TIMEOUTS = Object.freeze({
    deviceSec: 30,
    unlockSec: 120,
    pushSec: 120,
    bootstrapSec: 300,
    daemonSec: 120,
});

class ConfigError extends Error {
    constructor(message) {
        super(message);
        this.name = 'ConfigError';
    }
}

function isPlainObject(value) {
    return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function hasOwn(object, key) {
    return Object.prototype.hasOwnProperty.call(object, key);
}

/** Decodes UTF-8/UTF-16 config bytes and drops a leading BOM. */
function decodeConfigText(bytes) {
    if (bytes.length >= 3 && bytes[0] === 0xef && bytes[1] === 0xbb && bytes[2] === 0xbf) {
        return bytes.subarray(3).toString('utf8');
    }
    if (bytes.length >= 2 && bytes[0] === 0xff && bytes[1] === 0xfe) {
        return bytes.subarray(2).toString('utf16le');
    }
    if (bytes.length >= 2 && bytes[0] === 0xfe && bytes[1] === 0xff) {
        const swapped = Buffer.alloc(bytes.length - 2);
        for (let index = 2; index + 1 < bytes.length; index += 2) {
            swapped[index - 2] = bytes[index + 1];
            swapped[index - 1] = bytes[index];
        }
        return swapped.toString('utf16le');
    }
    const text = bytes.toString('utf8');
    return text.charCodeAt(0) === 0xfeff ? text.slice(1) : text;
}

function skipWhitespace(text, index) {
    let cursor = index;
    while (cursor < text.length && ' \t\r\n'.includes(text[cursor])) {
        cursor += 1;
    }
    return cursor;
}

/** Returns the index just past a JSON string that starts at `index`. */
function scanString(text, index) {
    let cursor = index + 1;
    while (cursor < text.length) {
        const char = text[cursor];
        if (char === '\\') {
            cursor += 2;
            continue;
        }
        cursor += 1;
        if (char === '"') {
            return cursor;
        }
    }
    throw new Error('unterminated string');
}

/** Returns the index just past a JSON value that starts at `index`. */
function scanValue(text, index) {
    const char = text[index];
    if (char === '"') {
        return scanString(text, index);
    }
    if (char === '{' || char === '[') {
        const close = char === '{' ? '}' : ']';
        let cursor = skipWhitespace(text, index + 1);
        if (text[cursor] === close) {
            return cursor + 1;
        }
        for (;;) {
            if (char === '{') {
                cursor = skipWhitespace(text, cursor);
                cursor = scanString(text, cursor);
                cursor = skipWhitespace(text, cursor);
                if (text[cursor] !== ':') {
                    throw new Error('expected a colon');
                }
                cursor = skipWhitespace(text, cursor + 1);
            } else {
                cursor = skipWhitespace(text, cursor);
            }
            cursor = scanValue(text, cursor);
            cursor = skipWhitespace(text, cursor);
            if (text[cursor] === ',') {
                cursor += 1;
                continue;
            }
            if (text[cursor] === close) {
                return cursor + 1;
            }
            throw new Error('expected a comma or a closing bracket');
        }
    }
    const start = index;
    let cursor = index;
    while (cursor < text.length && !',}] \t\r\n'.includes(text[cursor])) {
        cursor += 1;
    }
    if (cursor === start) {
        throw new Error('expected a value');
    }
    return cursor;
}

/** The exact source text of a top-level object member; null when absent. */
function rawTopLevelValue(text, key) {
    let cursor = skipWhitespace(text, 0);
    if (text[cursor] !== '{') {
        return null;
    }
    cursor = skipWhitespace(text, cursor + 1);
    if (text[cursor] === '}') {
        return null;
    }
    let found = null;
    for (;;) {
        cursor = skipWhitespace(text, cursor);
        const keyEnd = scanString(text, cursor);
        const name = JSON.parse(text.slice(cursor, keyEnd));
        cursor = skipWhitespace(text, keyEnd);
        if (text[cursor] !== ':') {
            throw new Error('expected a colon');
        }
        cursor = skipWhitespace(text, cursor + 1);
        const valueEnd = scanValue(text, cursor);
        if (name === key) {
            found = text.slice(cursor, valueEnd);
        }
        cursor = skipWhitespace(text, valueEnd);
        if (text[cursor] === ',') {
            cursor += 1;
            continue;
        }
        return found;
    }
}

function normalizeTimeouts(raw) {
    if (raw === undefined) {
        return { ...DEFAULT_TIMEOUTS };
    }
    if (!isPlainObject(raw)) {
        throw new ConfigError('config.timeouts must be a JSON object');
    }
    for (const key of Object.keys(raw)) {
        if (!hasOwn(DEFAULT_TIMEOUTS, key)) {
            throw new ConfigError(
                `config.timeouts has an unknown field: ${key}; allowed: ` +
                `${Object.keys(DEFAULT_TIMEOUTS).join(', ')}`,
            );
        }
    }
    const merged = { ...DEFAULT_TIMEOUTS };
    for (const key of Object.keys(DEFAULT_TIMEOUTS)) {
        if (!hasOwn(raw, key)) {
            continue;
        }
        const value = raw[key];
        if (typeof value !== 'number' || !Number.isFinite(value) || value <= 0) {
            throw new ConfigError(`config.timeouts.${key} must be a positive number of seconds`);
        }
        merged[key] = value;
    }
    return merged;
}

/**
 * The package root: the nearest ancestor of the installer that contains `update/tekit.apk`.
 * A composite package is laid out as `tekit/boot/installer/...` + `tekit/update/tekit.apk`, so the
 * default APK needs no build path. In the source tree the walk stops at the project root.
 */
function findPackageRoot(startDir = __dirname) {
    let current = path.resolve(startDir);
    for (;;) {
        if (fs.existsSync(path.join(current, DEFAULT_APK_RELATIVE))) {
            return current;
        }
        if (current === REPO_ROOT) {
            return REPO_ROOT;
        }
        const parent = path.dirname(current);
        if (parent === current) {
            return REPO_ROOT;
        }
        current = parent;
    }
}

/** The APK used when the config omits `apk`: `<package root>/update/tekit.apk`. */
function defaultApkPath(startDir = __dirname) {
    return path.join(findPackageRoot(startDir), DEFAULT_APK_RELATIVE);
}

/**
 * Resolves `apk` against the config directory, the project root and the working directory.
 * The first existing candidate wins; when none exists the config-relative path is returned so the
 * error names a concrete location.
 */
function resolveApkPath(apk, { configDir, repoRoot = REPO_ROOT, cwd = process.cwd() }) {
    if (path.isAbsolute(apk)) {
        return apk;
    }
    const candidates = [
        path.resolve(configDir, apk),
        path.resolve(repoRoot, apk),
        path.resolve(cwd, apk),
    ];
    for (const candidate of candidates) {
        try {
            if (fs.statSync(candidate).isFile()) {
                return candidate;
            }
        } catch (error) {
            // try the next root
        }
    }
    return candidates[0];
}

/**
 * Validates the outer envelope. `apk` is optional: when omitted the package default
 * `<package root>/update/tekit.apk` is used. `appConfig` is copied as a value and, when the source
 * text is available, also as its exact source slice.
 */
function normalizeConfig(raw, {
    source,
    text,
    configDir,
    repoRoot = REPO_ROOT,
    cwd = process.cwd(),
    defaultApk = defaultApkPath(),
}) {
    if (!isPlainObject(raw)) {
        throw new ConfigError(`the installer config ${source} must be a JSON object`);
    }
    let apk;
    if (raw.apk === undefined || raw.apk === null) {
        apk = defaultApk;
    } else {
        if (typeof raw.apk !== 'string' || raw.apk.trim() === '') {
            throw new ConfigError(
                `the installer config ${source} needs "apk" to be a non-empty string when present`,
            );
        }
        apk = resolveApkPath(raw.apk.trim(), { configDir, repoRoot, cwd });
    }
    let serial = null;
    if (raw.serial !== undefined && raw.serial !== null) {
        if (typeof raw.serial !== 'string' || raw.serial.trim() === '') {
            throw new ConfigError(`the installer config ${source} has an invalid "serial"; use a string or null`);
        }
        serial = raw.serial.trim();
    }
    const config = {
        apk,
        serial,
        timeouts: normalizeTimeouts(raw.timeouts),
        configPath: source,
        configDir,
    };
    if (hasOwn(raw, 'appConfig')) {
        config.appConfig = raw.appConfig;
        if (typeof text === 'string') {
            try {
                const rawValue = rawTopLevelValue(text, 'appConfig');
                if (rawValue !== null) {
                    config.appConfigRaw = rawValue;
                }
            } catch (error) {
                // The envelope parsed, so a failed slice only costs the byte-exact form.
            }
        }
    }
    return config;
}

/** Reads, decodes and validates an installer config file. */
function loadConfig(file, options = {}) {
    const cwd = options.cwd ?? process.cwd();
    const configPath = path.resolve(cwd, file);
    let bytes;
    try {
        bytes = fs.readFileSync(configPath);
    } catch (error) {
        if (error.code === 'ENOENT') {
            throw new ConfigError(
                `installer config not found: ${configPath}\n` +
                'create it from boot/config.example/installer.json or pass --config <path>',
            );
        }
        throw new ConfigError(`cannot read the installer config ${configPath}: ${error.message}`);
    }
    const text = decodeConfigText(bytes);
    let raw;
    try {
        raw = JSON.parse(text);
    } catch (error) {
        throw new ConfigError(
            `the installer config ${configPath} is not valid JSON: ${error.message}`,
        );
    }
    return normalizeConfig(raw, {
        source: configPath,
        text,
        configDir: path.dirname(configPath),
        repoRoot: options.repoRoot ?? REPO_ROOT,
        cwd,
    });
}

module.exports = {
    BOOT_ROOT,
    REPO_ROOT,
    DEFAULT_APK_RELATIVE,
    DEFAULT_CONFIG_PATH,
    DEFAULT_TIMEOUTS,
    ConfigError,
    decodeConfigText,
    defaultApkPath,
    findPackageRoot,
    loadConfig,
    normalizeConfig,
    normalizeTimeouts,
    resolveApkPath,
    rawTopLevelValue,
};
