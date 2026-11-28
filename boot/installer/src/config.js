'use strict';

// Loads `data/config/installer.json`. The file is the only configuration source:
// there are no command-line arguments. The whole appConfig object is copied into
// the `deploy` section of the device's state/deploy.json (protocol.DeployInput);
// catalogs may be empty (a device without a catalog is supported), while
// download/mitm/mocks are optional and default to the App's compiled-in values
// when omitted.

const fs = require('node:fs');
const path = require('node:path');

const CONFIG_RELATIVE_PATH = path.join('data', 'config', 'installer.json');
const CONFIG_FIELDS = new Set(['appConfig']);
const APP_CONFIG_FIELDS = new Set(['catalogs', 'download', 'mitm', 'mocks']);
const DOWNLOAD_FIELDS = new Set(['scheme', 'host', 'pathPrefix']);
const MITM_FIELDS = new Set(['certs']);
const CERT_FIELDS = new Set(['hostPattern', 'pem']);
const MOCK_FIELDS = new Set(['teaManage', 'userStrategy', 'devStrategy', 'wobSite', 'appSite']);

function isObject(value) {
    return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function rejectUnknownFields(object, allowed, field) {
    const unknown = Object.keys(object).filter((key) => !allowed.has(key));
    if (unknown.length > 0) {
        throw new Error(`${field} 含未知字段: ${unknown.join(', ')}`);
    }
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

function stringValue(value, field) {
    if (typeof value !== 'string' || value === '') throw new Error(`${field} 必须是非空字符串`);
    return value;
}

function normalizeCatalogs(raw) {
    if (raw === undefined) {
        return [];
    }
    if (!Array.isArray(raw)) {
        throw new Error('config.appConfig.catalogs 必须是数组（可以为空）');
    }
    return raw.map((value, index) => normalizeUrl(value, `config.appConfig.catalogs[${index}]`));
}

function normalizeDownload(raw) {
    if (!isObject(raw)) throw new Error('config.appConfig.download 必须是 JSON 对象');
    rejectUnknownFields(raw, DOWNLOAD_FIELDS, 'config.appConfig.download');
    return {
        scheme: stringValue(raw.scheme, 'config.appConfig.download.scheme'),
        host: stringValue(raw.host, 'config.appConfig.download.host'),
        pathPrefix: stringValue(raw.pathPrefix, 'config.appConfig.download.pathPrefix'),
    };
}

function normalizeMitm(raw) {
    if (!isObject(raw)) throw new Error('config.appConfig.mitm 必须是 JSON 对象');
    rejectUnknownFields(raw, MITM_FIELDS, 'config.appConfig.mitm');
    if (!Array.isArray(raw.certs)) {
        throw new Error('config.appConfig.mitm.certs 必须是数组');
    }
    return {
        certs: raw.certs.map((cert, index) => {
            const field = `config.appConfig.mitm.certs[${index}]`;
            if (!isObject(cert)) throw new Error(`${field} 必须是 JSON 对象`);
            rejectUnknownFields(cert, CERT_FIELDS, field);
            return {
                hostPattern: stringValue(cert.hostPattern, `${field}.hostPattern`),
                pem: stringValue(cert.pem, `${field}.pem`),
            };
        }),
    };
}

function normalizeMocks(raw) {
    if (!isObject(raw)) throw new Error('config.appConfig.mocks 必须是 JSON 对象');
    rejectUnknownFields(raw, MOCK_FIELDS, 'config.appConfig.mocks');
    const mocks = {};
    for (const [key, value] of Object.entries(raw)) {
        if (typeof value !== 'boolean') {
            throw new Error(`config.appConfig.mocks.${key} 必须是布尔值`);
        }
        mocks[key] = value;
    }
    return mocks;
}

function normalizeAppConfig(raw) {
    if (!isObject(raw)) throw new Error('config.appConfig 必须是 JSON 对象');
    rejectUnknownFields(raw, APP_CONFIG_FIELDS, 'config.appConfig');
    const appConfig = { catalogs: normalizeCatalogs(raw.catalogs) };
    if (raw.download !== undefined) appConfig.download = normalizeDownload(raw.download);
    if (raw.mitm !== undefined) appConfig.mitm = normalizeMitm(raw.mitm);
    if (raw.mocks !== undefined) appConfig.mocks = normalizeMocks(raw.mocks);
    return appConfig;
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
