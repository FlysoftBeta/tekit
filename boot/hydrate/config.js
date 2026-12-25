'use strict';

// Hydrate configuration. It names the device and the phase timeouts only: hydrate works on the
// installed APK and never accepts an APK path, appConfig or any install state.

const fs = require('node:fs');
const path = require('node:path');

const { decodeConfigText } = require('../installer/config');

const BOOT_ROOT = path.resolve(__dirname, '..');
const DEFAULT_CONFIG_PATH = path.join(BOOT_ROOT, 'config', 'hydrate.json');

const DEFAULT_TIMEOUTS = Object.freeze({
    deviceSec: 30,
    unlockSec: 120,
    hydrateSec: 240,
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

function normalizeTimeouts(raw) {
    if (raw === undefined) {
        return { ...DEFAULT_TIMEOUTS };
    }
    if (!isPlainObject(raw)) {
        throw new ConfigError('config.timeouts must be a JSON object');
    }
    for (const key of Object.keys(raw)) {
        if (!Object.prototype.hasOwnProperty.call(DEFAULT_TIMEOUTS, key)) {
            throw new ConfigError(
                `config.timeouts has an unknown field: ${key}; allowed: ` +
                `${Object.keys(DEFAULT_TIMEOUTS).join(', ')}`,
            );
        }
    }
    const merged = { ...DEFAULT_TIMEOUTS };
    for (const key of Object.keys(DEFAULT_TIMEOUTS)) {
        if (!Object.prototype.hasOwnProperty.call(raw, key)) {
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

/** Reads, decodes and validates a hydrate config file. */
function loadConfig(file, options = {}) {
    const cwd = options.cwd ?? process.cwd();
    const configPath = path.resolve(cwd, file);
    let bytes;
    try {
        bytes = fs.readFileSync(configPath);
    } catch (error) {
        if (error.code === 'ENOENT') {
            if (options.useDefaultsWhenMissing) {
                return {
                    serial: null,
                    timeouts: { ...DEFAULT_TIMEOUTS },
                    configPath,
                    configDir: path.dirname(configPath),
                };
            }
            throw new ConfigError(
                `hydrate config not found: ${configPath}\n` +
                'create it from boot/config.example/hydrate.json or pass --config <path>',
            );
        }
        throw new ConfigError(`cannot read the hydrate config ${configPath}: ${error.message}`);
    }
    const text = decodeConfigText(bytes);
    let raw;
    try {
        raw = JSON.parse(text);
    } catch (error) {
        throw new ConfigError(
            `the hydrate config ${configPath} is not valid JSON: ${error.message}`,
        );
    }
    if (!isPlainObject(raw)) {
        throw new ConfigError(`the hydrate config ${configPath} must be a JSON object`);
    }
    for (const key of Object.keys(raw)) {
        if (key !== 'serial' && key !== 'timeouts') {
            throw new ConfigError(
                `the hydrate config ${configPath} has an unknown field: ${key}; ` +
                'allowed: serial, timeouts',
            );
        }
    }
    let serial = null;
    if (raw.serial !== undefined && raw.serial !== null) {
        if (typeof raw.serial !== 'string' || raw.serial.trim() === '') {
            throw new ConfigError(
                `the hydrate config ${configPath} has an invalid "serial"; use a string or null`,
            );
        }
        serial = raw.serial.trim();
    }
    return {
        serial,
        timeouts: normalizeTimeouts(raw.timeouts),
        configPath,
        configDir: path.dirname(configPath),
    };
}

module.exports = {
    BOOT_ROOT,
    DEFAULT_CONFIG_PATH,
    DEFAULT_TIMEOUTS,
    ConfigError,
    loadConfig,
    normalizeTimeouts,
};
