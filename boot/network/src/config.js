'use strict';

const fs = require('node:fs');
const path = require('node:path');
const dns = require('node:dns');
const { compileRoutes } = require('./routes');

const DEFAULT_CONFIG_PATH = path.join(__dirname, '..', 'config.json');
const TOP_LEVEL_FIELDS = new Set(['httpPort', 'httpsPort', 'cert', 'dns', 'apk', 'routes']);
const APK_FIELDS = new Set(['host', 'pathPrefix', 'file']);

function configError(message) {
  return new Error(`config: ${message}`);
}

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function loadConfig(configPath = DEFAULT_CONFIG_PATH) {
  const absolutePath = path.resolve(configPath);
  let text;
  try {
    text = fs.readFileSync(absolutePath, 'utf8');
  } catch (err) {
    throw configError(`cannot read ${absolutePath}: ${err.code ?? err.message}`);
  }

  let raw;
  try {
    raw = JSON.parse(text);
  } catch (err) {
    throw configError(`invalid JSON in ${absolutePath}: ${err.message}`);
  }

  return normalizeConfig(raw, path.dirname(absolutePath), absolutePath);
}

function normalizeConfig(raw, configDir, configPath) {
  if (!isPlainObject(raw)) {
    throw configError('top level must be a JSON object');
  }
  for (const key of Object.keys(raw)) {
    if (!TOP_LEVEL_FIELDS.has(key)) {
      throw configError(`unknown field "${key}"`);
    }
  }
  if (!Object.prototype.hasOwnProperty.call(raw, 'httpPort')) {
    throw configError('httpPort is required (use null to disable)');
  }
  if (!Object.prototype.hasOwnProperty.call(raw, 'httpsPort')) {
    throw configError('httpsPort is required (use null to disable)');
  }

  const httpPort = normalizePort(raw.httpPort, 'httpPort');
  const httpsPort = normalizePort(raw.httpsPort, 'httpsPort');
  if (httpPort === null && httpsPort === null) {
    throw configError('at least one of httpPort, httpsPort must be a number');
  }

  return {
    configPath,
    configDir,
    httpPort,
    httpsPort,
    certPath: httpsPort === null ? null : normalizeCertPath(raw.cert, configDir),
    dns: normalizeDns(raw.dns),
    apk: normalizeApk(raw.apk, configDir),
    routes: compileRoutes(raw.routes),
  };
}

function normalizePort(value, name) {
  if (value === null) {
    return null;
  }
  if (!Number.isInteger(value) || value < 0 || value > 65535) {
    throw configError(`${name} must be an integer between 0 and 65535, or null to disable`);
  }
  return value;
}

function normalizeDns(value) {
  if (!Array.isArray(value) || value.length === 0) {
    throw configError('dns must be a non-empty array of DNS server IP addresses');
  }
  for (const server of value) {
    if (typeof server !== 'string' || server.length === 0) {
      throw configError('dns entries must be non-empty strings');
    }
  }
  try {
    new dns.Resolver().setServers(value);
  } catch (err) {
    throw configError(`invalid dns servers: ${err.message}`);
  }
  return [...value];
}

function normalizeCertPath(value, configDir) {
  if (typeof value !== 'string' || value.length === 0) {
    throw configError('cert is required when httpsPort is set');
  }
  const certPath = path.resolve(configDir, value);
  try {
    fs.accessSync(certPath, fs.constants.R_OK);
  } catch {
    throw configError(`cert file not readable: ${certPath}`);
  }
  return certPath;
}

function normalizeApk(value, configDir) {
  if (value === undefined || value === null) {
    return null;
  }
  if (!isPlainObject(value)) {
    throw configError('apk must be an object');
  }
  for (const key of Object.keys(value)) {
    if (!APK_FIELDS.has(key)) {
      throw configError(`unknown apk field "${key}"`);
    }
  }
  if (typeof value.host !== 'string' || value.host.length === 0) {
    throw configError('apk.host must be a non-empty string');
  }
  if (typeof value.pathPrefix !== 'string'
      || !value.pathPrefix.startsWith('/')
      || !value.pathPrefix.endsWith('/')) {
    throw configError('apk.pathPrefix must be a string starting and ending with "/"');
  }
  if (typeof value.file !== 'string' || value.file.length === 0) {
    throw configError('apk.file must be a non-empty string');
  }
  return {
    host: value.host.toLowerCase(),
    pathPrefix: value.pathPrefix,
    file: path.resolve(configDir, value.file),
  };
}

module.exports = { loadConfig };
