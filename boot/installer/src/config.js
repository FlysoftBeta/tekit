'use strict';

// Loads `data/config/installer.json`. The file is the only configuration source:
// there are no command-line arguments. Relative paths in the config would resolve
// against the file's directory, but the installer has no path fields.

const fs = require('node:fs');
const path = require('node:path');

const CONFIG_RELATIVE_PATH = path.join('data', 'config', 'installer.json');
const CONFIG_FIELDS = new Set(['appConfig']);
const APP_CONFIG_FIELDS = new Set(['catalogs', 'download', 'mitm']);

function isObject(value) {
    return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function normalizeUrl(value, field) {
    if (typeof value !== 'string' || value === '') {
        throw new Error(`${field} 必须是非空字符串`);
    }
    let url;
    try {
        url = new URL(value);
    } catch {
        throw new Error(`${field} 不是合法的 URL: ${value}`);
    }
    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
        throw new Error(`${field} 必须以 http:// 或 https:// 开头: ${value}`);
    }
    if (url.search !== '' || url.hash !== '') {
        throw new Error(`${field} 不能带 query 或 fragment: ${value}`);
    }
    return value.replace(/\/+$/, '');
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
        } catch {
            // Missing candidate; try the next location.
        }
        if (stat !== null && stat.isFile()) {
            return candidate;
        }
    }
    throw new Error(`找不到配置文件 ${CONFIG_RELATIVE_PATH}；已检查:\n  ${candidates.join('\n  ')}`);
}

function normalizeAppConfig(raw) {
    const object = raw;
    if (!isObject(object)) throw new Error('config.appConfig 必须是 JSON 对象');
    const unknown = Object.keys(object).filter((key) => !APP_CONFIG_FIELDS.has(key));
    if (unknown.length > 0) {
        throw new Error(`config.appConfig 含未知字段: ${unknown.join(', ')}`);
    }
    if (!Array.isArray(object.catalogs) || object.catalogs.length === 0) {
        throw new Error('config.appConfig.catalogs 必须是非空数组');
    }
    const catalogs = object.catalogs.map((value, index) =>
        normalizeUrl(value, `config.appConfig.catalogs[${index}]`));
    const appConfig = { catalogs };
    if (object.download !== undefined) {
        if (!isObject(object.download)) throw new Error('config.appConfig.download 必须是 JSON 对象');
        appConfig.download = {
            scheme: stringValue(object.download.scheme, 'config.appConfig.download.scheme'),
            host: stringValue(object.download.host, 'config.appConfig.download.host'),
            pathPrefix: stringValue(object.download.pathPrefix, 'config.appConfig.download.pathPrefix'),
        };
    }
    if (object.mitm !== undefined) {
        if (!isObject(object.mitm) || !Array.isArray(object.mitm.certs)) {
            throw new Error('config.appConfig.mitm 必须包含 certs 数组');
        }
        appConfig.mitm = {
            certs: object.mitm.certs.map((cert, index) => {
                if (!isObject(cert)) throw new Error(`config.appConfig.mitm.certs[${index}] 必须是 JSON 对象`);
                return {
                    hostPattern: stringValue(cert.hostPattern, `config.appConfig.mitm.certs[${index}].hostPattern`),
                    pem: stringValue(cert.pem, `config.appConfig.mitm.certs[${index}].pem`),
                };
            }),
        };
    }
    return appConfig;
}

function stringValue(value, field) {
    if (typeof value !== 'string' || value === '') throw new Error(`${field} 必须是非空字符串`);
    return value;
}

function normalizeConfig(raw) {
    if (!isObject(raw)) {
        throw new Error('配置文件顶层必须是 JSON 对象');
    }
    const unknown = Object.keys(raw).filter((key) => !CONFIG_FIELDS.has(key));
    if (unknown.length > 0) {
        throw new Error(`配置文件含未知字段: ${unknown.join(', ')}；只允许 appConfig`);
    }
    if (raw.appConfig === undefined) throw new Error('config.appConfig 缺失');
    return { appConfig: normalizeAppConfig(raw.appConfig) };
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

/** Loads and validates `data/config/installer.json`; throws an Error fit for the console. */
function loadConfig(options) {
    return normalizeConfig(readConfigFile(findConfigPath(options)));
}

module.exports = {
    CONFIG_RELATIVE_PATH,
    configCandidates,
    findConfigPath,
    loadConfig,
    normalizeConfig,
};
