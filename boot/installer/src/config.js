'use strict';

// Loads `data/config/installer.json`. The file is the only configuration source:
// there are no command-line arguments. `appConfig` is opaque to the installer:
// it is copied verbatim into the `deploy` section of the device's
// state/deploy.json (protocol.DeployInput) and validated by the device side, not
// here. The installer only requires the file to be a JSON object with an
// `appConfig` member.

const fs = require('node:fs');
const path = require('node:path');

const CONFIG_RELATIVE_PATH = path.join('data', 'config', 'installer.json');

function isObject(value) {
    return value !== null && typeof value === 'object' && !Array.isArray(value);
}

/**
 * Candidate config paths in priority order: the working directory first, then the
 * source/bundle location, so both `pnpm installer` from `boot/` and a packaged
 * release run find the same `data/config/installer.json`.
 */
function configCandidates({ cwd = process.cwd(), moduleDir = __dirname } = {}) {
    return [
        path.resolve(cwd, CONFIG_RELATIVE_PATH),
        path.resolve(moduleDir, '..', '..', '..', CONFIG_RELATIVE_PATH),
        path.resolve(moduleDir, '..', '..', CONFIG_RELATIVE_PATH),
    ];
}

function findConfigPath(options) {
    const candidates = [...new Set(configCandidates(options))];
    for (const candidate of candidates) {
        let stat = null;
        try {
            stat = fs.statSync(candidate);
        } catch (error) {
            // Missing candidate; try the next location. Anything else (EACCES, ...) is reported.
            if (error.code !== 'ENOENT' && error.code !== 'ENOTDIR') throw error;
        }
        if (stat !== null && stat.isFile()) {
            return candidate;
        }
    }
    throw new Error(`找不到配置文件 ${CONFIG_RELATIVE_PATH}；已检查:\n  ${candidates.join('\n  ')}`);
}

function readConfigFile(configPath) {
    let text;
    try {
        text = fs.readFileSync(configPath, 'utf8');
    } catch (error) {
        throw new Error(`读取配置文件失败 ${configPath}: ${error.message}`);
    }
    // Windows PowerShell writes UTF-8 with a BOM; JSON.parse does not accept it.
    text = text.replace(/^\uFEFF/, '');
    try {
        return JSON.parse(text);
    } catch (error) {
        throw new Error(`配置文件不是合法 JSON ${configPath}: ${error.message}`);
    }
}

/** Requires only the config envelope; the appConfig payload is passed through unchanged. */
function normalizeConfig(raw) {
    if (!isObject(raw)) {
        throw new Error('配置文件顶层必须是 JSON 对象');
    }
    if (raw.appConfig === undefined) throw new Error('config.appConfig 缺失');
    return { appConfig: raw.appConfig };
}

/** Loads `data/config/installer.json`; throws an Error fit for the console. */
function loadConfig(options) {
    const configPath = path.resolve(findConfigPath(options));
    const config = normalizeConfig(readConfigFile(configPath));
    // Same convention as catalog: the config file's grandparent is the data root, so
    // `<data>/installer/update.tar.zst` is resolved next to `<data>/config/installer.json`.
    return {
        appConfig: config.appConfig,
        dataRoot: path.dirname(path.dirname(configPath)),
    };
}

module.exports = {
    CONFIG_RELATIVE_PATH,
    configCandidates,
    findConfigPath,
    loadConfig,
    normalizeConfig,
};
