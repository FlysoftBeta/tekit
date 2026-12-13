'use strict';

// Loads the rewriter configuration from --config or the default
// boot/config/rewriter.json. The schema is strict: unknown fields are errors
// so a typo cannot silently change routing or listener behavior.
//
// The mock bodies are not part of this schema. They are generated into
// ./mock.data.js by boot/scripts/build-mocks.js at build time.

const fs = require('node:fs');
const path = require('node:path');

const { DEFAULT_MOCKS, MOCK_TOGGLES } = require('./routes');

const DEFAULT_CONFIG_REL = path.join('boot', 'config', 'rewriter.json');
// The combined PEM is a private build input. In the source tree it lives at
// develop/release/cert/iflytek.pem; the release package ships it at cert/iflytek.pem and the
// packaging step rewrites this default. The path is relative to the config directory.
const DEFAULT_CERT = path.join('..', '..', 'develop', 'release', 'cert', 'iflytek.pem');
const DEFAULT_HTTP_PORT = 80;
const DEFAULT_HTTPS_PORT = 443;
const DEFAULT_PRIVATE_PORT = 44752;

const CONFIG_FIELDS = new Set(['listen', 'cert', 'mocks', 'upstream']);
const LISTEN_FIELDS = new Set(['httpPort', 'httpsPort', 'privatePort']);
const MOCK_FIELD_NAMES = new Set(MOCK_TOGGLES);

function configError(message) {
  return new Error(`config: ${message}`);
}

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function unique(values) {
  return [...new Set(values)];
}

function isRepoRoot(dir) {
  return fs.existsSync(path.join(dir, 'boot')) && fs.existsSync(path.join(dir, 'mock'));
}

// Candidate repository roots, closest first, derived from the config location,
// the working directory and this module. Used only to resolve the default cert
// path and comparable relative paths.
function repoRoots(configPath) {
  const roots = [];
  const starts = [path.dirname(configPath), process.cwd(), __dirname];
  for (const start of starts) {
    let dir = path.resolve(start);
    for (;;) {
      if (isRepoRoot(dir) && !roots.includes(dir)) {
        roots.push(dir);
      }
      const parent = path.dirname(dir);
      if (parent === dir) {
        break;
      }
      dir = parent;
    }
  }
  return roots;
}

function resolvePath(value, configPath, roots) {
  if (path.isAbsolute(value)) {
    return path.normalize(value);
  }

  const configDir = path.dirname(configPath);
  const candidates = [
    path.resolve(configDir, value),
    path.resolve(process.cwd(), value),
  ];
  const repoRelative = value.replace(/^(\.\.[\\/])+/, '');
  for (const root of roots) {
    candidates.push(path.resolve(root, value));
    if (repoRelative !== value) {
      candidates.push(path.resolve(root, repoRelative));
    }
  }

  for (const candidate of unique(candidates)) {
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  return path.resolve(configDir, value);
}

function configCandidates(cwd = process.cwd()) {
  const moduleRoot = path.resolve(__dirname, '..');
  const repoRoot = path.resolve(moduleRoot, '..', '..');
  return unique([
    path.resolve(cwd, DEFAULT_CONFIG_REL),
    path.resolve(cwd, 'boot', 'config', 'rewriter.json'),
    path.resolve(cwd, 'config', 'rewriter.json'),
    path.resolve(moduleRoot, 'config', 'rewriter.json'),
    path.resolve(repoRoot, DEFAULT_CONFIG_REL),
  ]);
}

function resolveConfigPath(cwd = process.cwd()) {
  const candidates = configCandidates(cwd);
  const found = candidates.find(candidate => fs.existsSync(candidate));
  if (found === undefined) {
    throw configError(`rewriter config not found; looked for:\n  ${candidates.join('\n  ')}`);
  }
  return found;
}

function loadConfig(configPath = resolveConfigPath()) {
  const absolutePath = path.resolve(configPath);

  let text;
  try {
    text = fs.readFileSync(absolutePath, 'utf8');
  } catch (err) {
    throw configError(`cannot read ${absolutePath}: ${err.message}`);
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

  const listen = raw.listen === undefined ? {} : raw.listen;
  if (!isPlainObject(listen)) {
    throw configError('listen must be an object');
  }
  for (const key of Object.keys(listen)) {
    if (!LISTEN_FIELDS.has(key)) {
      throw configError(`listen: unknown field "${key}"`);
    }
  }

  const httpPort = normalizePort(listen.httpPort, 'listen.httpPort', DEFAULT_HTTP_PORT);
  const httpsPort = normalizePort(listen.httpsPort, 'listen.httpsPort', DEFAULT_HTTPS_PORT);
  const privatePort = normalizePort(
    listen.privatePort,
    'listen.privatePort',
    DEFAULT_PRIVATE_PORT,
  );
  if (httpPort === null && httpsPort === null && privatePort === null) {
    throw configError(
      'at least one of listen.httpPort, listen.httpsPort and listen.privatePort must be a number',
    );
  }

  const cert = normalizeString(raw.cert, 'cert', DEFAULT_CERT);
  const roots = repoRoots(configPath);

  return {
    configPath,
    httpPort,
    httpsPort,
    privatePort,
    cert: resolvePath(cert, configPath, roots),
    mocks: normalizeMocks(raw.mocks),
    upstream: normalizeBoolean(raw.upstream, 'upstream', true),
  };
}

function normalizePort(value, name, defaultValue) {
  if (value === undefined) {
    return defaultValue;
  }
  if (value === null) {
    return null;
  }
  if (!Number.isInteger(value) || value < 0 || value > 65535) {
    throw configError(`${name} must be an integer between 0 and 65535, or null to disable`);
  }
  return value;
}

function normalizeString(value, name, defaultValue) {
  if (value === undefined) {
    return defaultValue;
  }
  if (typeof value !== 'string' || value.trim() === '') {
    throw configError(`${name} must be a non-empty path string`);
  }
  return value.trim();
}

function normalizeBoolean(value, name, defaultValue) {
  if (value === undefined) {
    return defaultValue;
  }
  if (typeof value !== 'boolean') {
    throw configError(`${name} must be a boolean`);
  }
  return value;
}

function normalizeMocks(raw) {
  const mocks = { ...DEFAULT_MOCKS };
  if (raw === undefined) {
    return mocks;
  }
  if (!isPlainObject(raw)) {
    throw configError('mocks must be an object');
  }
  for (const key of Object.keys(raw)) {
    if (!MOCK_FIELD_NAMES.has(key)) {
      throw configError(`mocks: unknown field "${key}"`);
    }
    if (typeof raw[key] !== 'boolean') {
      throw configError(`mocks.${key} must be a boolean`);
    }
    mocks[key] = raw[key];
  }
  return mocks;
}

module.exports = {
  DEFAULT_CERT,
  DEFAULT_CONFIG_REL,
  DEFAULT_HTTP_PORT,
  DEFAULT_HTTPS_PORT,
  DEFAULT_PRIVATE_PORT,
  configCandidates,
  loadConfig,
  resolveConfigPath,
};
