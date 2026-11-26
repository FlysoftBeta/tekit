'use strict';

// Shared helpers for the network tests. The mock bodies are a build artifact
// (network/src/mock.data.js, gitignored); generate it from <repo>/mock before
// any test module that serves mocks is required.

const { execFileSync } = require('node:child_process');
const fs = require('node:fs');
const http = require('node:http');
const https = require('node:https');
const os = require('node:os');
const path = require('node:path');
const tls = require('node:tls');

const { ensureGenerated } = require('../../scripts/generate-mocks');

ensureGenerated();

const { loadConfig } = require('../src/config');
const { startServers } = require('../src/server');

const silentLog = () => {};

function makeTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

// Writes `<dir>/data/config/network.json` and returns its path.
function writeConfigFile(dir, raw) {
  const configDir = path.join(dir, 'data', 'config');
  fs.mkdirSync(configDir, { recursive: true });
  const file = path.join(configDir, 'network.json');
  fs.writeFileSync(file, typeof raw === 'string' ? raw : JSON.stringify(raw, null, 2));
  return file;
}

function baseConfig(listen = {}) {
  return { listen: { httpPort: 0, httpsPort: null, privatePort: null, ...listen } };
}

async function startTestServers(dir, raw, options = {}) {
  const configPath = writeConfigFile(dir, raw);
  const config = loadConfig(configPath);
  const runtime = await startServers(config, { log: silentLog, ...options });
  return {
    runtime,
    config,
    configPath,
    httpPort: runtime.httpServer ? runtime.httpServer.address().port : null,
    httpsPort: runtime.httpsServer ? runtime.httpsServer.address().port : null,
    privatePort: runtime.privateServer ? runtime.privateServer.address().port : null,
  };
}

function httpRequest(port, options = {}) {
  const {
    method = 'GET',
    requestPath = '/',
    host = null,
    headers = {},
    body = null,
  } = options;
  return new Promise((resolve, reject) => {
    const request = http.request({
      host: '127.0.0.1',
      port,
      method,
      path: requestPath,
      headers: { ...(host ? { host } : {}), ...headers },
      agent: false,
    }, response => {
      const chunks = [];
      response.on('data', chunk => chunks.push(chunk));
      response.on('end', () => resolve({
        status: response.statusCode,
        headers: response.headers,
        body: Buffer.concat(chunks),
      }));
    });
    request.on('error', reject);
    request.end(body ?? undefined);
  });
}

function findOpenssl() {
  const candidates = ['openssl'];
  if (process.platform === 'win32') {
    const programFiles = process.env.ProgramFiles ?? 'C:\\Program Files';
    candidates.push(path.join(programFiles, 'Git', 'usr', 'bin', 'openssl.exe'));
  }
  for (const command of candidates) {
    try {
      execFileSync(command, ['version'], { stdio: 'ignore' });
      return command;
    } catch {
      // Try the next candidate.
    }
  }
  return null;
}

const openssl = findOpenssl();
const tlsSkipReason = openssl ? false : 'openssl not available to generate a test certificate';

// The build-generated cert.data.js is not part of the checkout, so tests hand
// their own PEM to startServers exactly like src/index.js does.
function makeTlsPem(dir) {
  const keyFile = path.join(dir, 'key.pem');
  const certFile = path.join(dir, 'cert.pem');
  execFileSync(openssl, [
    'req', '-x509', '-newkey', 'rsa:2048', '-nodes',
    '-keyout', keyFile, '-out', certFile, '-days', '1',
    '-subj', '/CN=api.changyan.com',
    '-addext', 'subjectAltName=DNS:api.changyan.com',
  ], { stdio: 'ignore' });
  return Buffer.concat([
    fs.readFileSync(keyFile),
    fs.readFileSync(certFile),
  ]).toString('utf8');
}

function httpsRequest(port, options = {}) {
  const {
    method = 'GET',
    requestPath = '/',
    servername = 'api.changyan.com',
    host = 'api.changyan.com',
    headers = {},
  } = options;
  return new Promise((resolve, reject) => {
    const request = https.request({
      host: '127.0.0.1',
      port,
      method,
      path: requestPath,
      servername,
      rejectUnauthorized: false,
      headers: { host, ...headers },
      agent: false,
    }, response => {
      const chunks = [];
      response.on('data', chunk => chunks.push(chunk));
      response.on('end', () => resolve({
        status: response.statusCode,
        headers: response.headers,
        body: Buffer.concat(chunks),
      }));
    });
    request.on('error', reject);
    request.end();
  });
}

function tlsSocket(port, { servername = 'api.changyan.com' } = {}) {
  return tls.connect({
    host: '127.0.0.1',
    port,
    servername,
    rejectUnauthorized: false,
  });
}

function removeDir(dir) {
  fs.rmSync(dir, { recursive: true, force: true });
}

module.exports = {
  baseConfig,
  findOpenssl,
  httpRequest,
  httpsRequest,
  makeTempDir,
  makeTlsPem,
  openssl,
  removeDir,
  silentLog,
  startTestServers,
  tlsSkipReason,
  tlsSocket,
  writeConfigFile,
};
