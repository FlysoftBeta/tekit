'use strict';

const fs = require('node:fs');
const path = require('node:path');

const PACKAGE_DIR = path.join(__dirname, '..');
const DEFAULT_CONFIG_PATH = path.join(PACKAGE_DIR, 'config.json');

const DEFAULT_ENGINEER = 'com.sprd.engineermode/.EngineerModeActivity';
const DEFAULT_TIMEOUT_SEC = 1800;

const CONFIG_KEYS = new Set(['server', 'apk', 'serial', 'engineer', 'timeoutSec', 'adb']);

function isObject(value) {
    return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function normalizeServer(value) {
    if (typeof value !== 'string' || value === '') {
        throw new Error('config.server 必须是非空字符串');
    }
    let url;
    try {
        url = new URL(value);
    } catch {
        throw new Error(`config.server 不是合法的 URL: ${value}`);
    }
    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
        throw new Error(`config.server 必须以 http:// 或 https:// 开头: ${value}`);
    }
    if (url.search !== '' || url.hash !== '') {
        throw new Error(`config.server 不能带 query 或 fragment: ${value}`);
    }
    return value.replace(/\/+$/, '');
}

function normalizeOptionalString(value, field) {
    if (value === undefined || value === null || value === '') {
        return null;
    }
    if (typeof value !== 'string') {
        throw new Error(`config.${field} 必须是字符串或 null`);
    }
    return value;
}

function normalizeEngineer(value) {
    if (value === undefined) {
        return DEFAULT_ENGINEER;
    }
    if (typeof value !== 'string' || !/^[^\s/]+\/\S+$/.test(value)) {
        throw new Error(`config.engineer 必须是 <包名>/<Activity> 形式: ${JSON.stringify(value)}`);
    }
    return value;
}

function normalizeTimeout(value) {
    if (value === undefined) {
        return DEFAULT_TIMEOUT_SEC;
    }
    if (!Number.isInteger(value) || value <= 0) {
        throw new Error(`config.timeoutSec 必须是正整数: ${JSON.stringify(value)}`);
    }
    return value;
}

/** Resolve a config path against the directory that holds config.json. */
function resolveConfigPath(configDir, value, field) {
    if (typeof value !== 'string' || value === '') {
        throw new Error(`config.${field} 必须是非空字符串`);
    }
    return path.resolve(configDir, value);
}

function normalizeConfig(raw, configDir) {
    if (!isObject(raw)) {
        throw new Error('config.json 顶层必须是 JSON 对象');
    }
    const unknown = Object.keys(raw).filter((key) => !CONFIG_KEYS.has(key));
    if (unknown.length > 0) {
        throw new Error(`config.json 含未知字段: ${unknown.join(', ')}`);
    }
    const apk = resolveConfigPath(configDir, raw.apk, 'apk');
    if (!fs.existsSync(apk) || !fs.statSync(apk).isFile()) {
        throw new Error(`config.apk 指定的文件不存在: ${apk}`);
    }
    const adb = normalizeOptionalString(raw.adb, 'adb');
    return {
        server: normalizeServer(raw.server),
        apk,
        serial: normalizeOptionalString(raw.serial, 'serial'),
        engineer: normalizeEngineer(raw.engineer),
        timeoutSec: normalizeTimeout(raw.timeoutSec),
        adb: adb === null ? null : path.resolve(configDir, adb),
    };
}

function readConfigFile(configPath) {
    let text;
    try {
        text = fs.readFileSync(configPath, 'utf8');
    } catch (error) {
        if (error.code === 'ENOENT') {
            throw new Error(`找不到配置文件 ${configPath}；复制 config.example.json 为 config.json 后修改`);
        }
        throw new Error(`读取配置文件失败 ${configPath}: ${error.message}`);
    }
    try {
        return JSON.parse(text);
    } catch (error) {
        throw new Error(`配置文件不是合法 JSON ${configPath}: ${error.message}`);
    }
}

/**
 * Load, validate and normalize boot/installer/config.json. Relative paths are
 * resolved against the config file's directory so the installer can be started
 * from any working directory.
 */
function loadConfig({ configPath = DEFAULT_CONFIG_PATH } = {}) {
    const resolvedConfigPath = path.resolve(configPath);
    const raw = readConfigFile(resolvedConfigPath);
    return normalizeConfig(raw, path.dirname(resolvedConfigPath));
}

module.exports = {
    DEFAULT_CONFIG_PATH,
    DEFAULT_ENGINEER,
    DEFAULT_TIMEOUT_SEC,
    loadConfig,
    normalizeConfig,
};
