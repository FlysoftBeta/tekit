'use strict';

// Loads data/config/network.json. The file is the only configuration source:
// there are no command-line arguments and no other runtime configuration.

const fs = require('node:fs');
const path = require('node:path');

const CONFIG_FILE = path.join('data', 'config', 'network.json');
const CONFIG_FIELDS = new Set(['listen']);
const LISTEN_FIELDS = new Set(['httpPort', 'httpsPort']);

function configError(message) {
  return new Error(`config: ${message}`);
}

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

// The config lives in the repo's data root. It is found relative to the working
// directory (the repo root or boot/) or, for a package-local run, next to the
// boot workspace.
function configCandidates(cwd = process.cwd()) {
  return [
    path.resolve(cwd, CONFIG_FILE),
    path.resolve(__dirname, '..', '..', '..', CONFIG_FILE),
    path.resolve(__dirname, '..', '..', CONFIG_FILE),
  ];
}

function resolveConfigPath(cwd = process.cwd()) {
  const candidates = configCandidates(cwd);
  const found = candidates.find(candidate => fs.existsSync(candidate));
  if (!found) {
    throw configError(`network config not found; looked for:\n  ${[...new Set(candidates)].join('\n  ')}`);
  }
  return found;
}

function loadConfig(configPath = resolveConfigPath()) {
  const absolutePath = path.resolve(configPath);
  let text;
  try {
    text = fs.readFileSync(absolutePath, 'utf8');
  } catch (err) {
    throw configError(`cannot read ${absolutePath}: ${err.code ?? err.message}`);
  }
  if (text.charCodeAt(0) === 0xfeff) {
    text = text.slice(1);
  }

  let raw;
  try {
    raw = JSON.parse(text);
  } catch (err) {
    throw configError(`invalid JSON in ${absolutePath}: ${err.message}`);
  }

  return normalizeConfig(raw, absolutePath);
}

function normalizeConfig(raw, configPath) {
  if (!isPlainObject(raw)) {
    throw configError('top level must be a JSON object');
  }
  for (const key of Object.keys(raw)) {
    if (!CONFIG_FIELDS.has(key)) {
      throw configError(`unknown field "${key}"`);
    }
  }
  if (!isPlainObject(raw.listen)) {
    throw configError('listen must be an object');
  }
  for (const key of Object.keys(raw.listen)) {
    if (!LISTEN_FIELDS.has(key)) {
      throw configError(`listen: unknown field "${key}"`);
    }
  }

  const httpPort = normalizePort(raw.listen.httpPort, 'listen.httpPort');
  const httpsPort = normalizePort(raw.listen.httpsPort, 'listen.httpsPort');
  if (httpPort === null && httpsPort === null) {
    throw configError('at least one of listen.httpPort, listen.httpsPort must be a number');
  }

  return { configPath, httpPort, httpsPort };
}

function normalizePort(value, name) {
  if (value === undefined) {
    throw configError(`${name} is required (use null to disable)`);
  }
  if (value === null) {
    return null;
  }
  if (!Number.isInteger(value) || value < 0 || value > 65535) {
    throw configError(`${name} must be an integer between 0 and 65535, or null to disable`);
  }
  return value;
}

module.exports = { loadConfig, resolveConfigPath, configCandidates };
