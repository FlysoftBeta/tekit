'use strict';

const fs = require('node:fs');
const http = require('node:http');
const https = require('node:https');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');

const { loadConfig } = require('../config');
const { startServers } = require('../server');

const TEST_DIR = __dirname;
const REWRITER_DIR = path.resolve(TEST_DIR, '..');
const BOOT_DIR = path.resolve(REWRITER_DIR, '..');
const REPO_ROOT = path.resolve(BOOT_DIR, '..');

const CERT_PATH = path.join(TEST_DIR, 'fixtures', 'localhost.pem');
const CERT_PEM = fs.readFileSync(CERT_PATH, 'utf8');
const EXAMPLE_CONFIG = path.join(BOOT_DIR, 'config.example', 'rewriter.json');

const silentLog = () => {};

function makeTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function writeConfigFile(dir, raw) {
  const file = path.join(dir, 'rewriter.json');
  fs.writeFileSync(file, typeof raw === 'string' ? raw : JSON.stringify(raw, null, 2));
  return file;
}

function baseConfig({ listen = {}, ...rest } = {}) {
  return {
    listen: { httpPort: 0, httpsPort: null, privatePort: null, ...listen },
    cert: CERT_PATH,
    ...rest,
  };
}

async function startTestServers(dir, raw, options = {}) {
  const configPath = writeConfigFile(dir, raw);
  const config = loadConfig(configPath);
  const runtime = await startServers(config, { log: silentLog, ...options });
  return {
    runtime,
    config,
    configPath,
    httpPort: runtime.httpServer === null ? null : runtime.httpServer.address().port,
    httpsPort: runtime.httpsServer === null ? null : runtime.httpsServer.address().port,
    privatePort: runtime.privateServer === null ? null : runtime.privateServer.address().port,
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
      headers: { ...(host === null ? {} : { host }), ...headers },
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
    request.setTimeout(5_000, () => request.destroy(new Error('test client timeout')));
    request.end(body ?? undefined);
  });
}

function httpsRequest(port, options = {}) {
  const {
    method = 'GET',
    requestPath = '/',
    servername = 'localhost',
    host = 'localhost',
    headers = {},
    body = null,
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
        peer: response.socket.getPeerCertificate(),
      }));
    });
    request.on('error', reject);
    request.setTimeout(5_000, () => request.destroy(new Error('test client timeout')));
    request.end(body ?? undefined);
  });
}

function listen(server, host = '127.0.0.1') {
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, host, () => {
      server.off('error', reject);
      resolve(server.address().port);
    });
  });
}

async function startHttpOrigin(handler) {
  const server = http.createServer(handler);
  const port = await listen(server);
  return {
    server,
    port,
    close: () => closeServer(server),
  };
}

async function startHttpsOrigin(handler) {
  const server = https.createServer({ key: CERT_PEM, cert: CERT_PEM }, handler);
  const port = await listen(server);
  return {
    server,
    port,
    close: () => closeServer(server),
  };
}

function closeServer(server) {
  return new Promise(resolve => {
    if (!server.listening) {
      resolve();
      return;
    }
    server.close(() => resolve());
    server.closeIdleConnections?.();
    server.closeAllConnections?.();
  });
}

async function freePort() {
  const server = net.createServer();
  const port = await listen(server);
  await closeServer(server);
  return port;
}

function removeDir(dir) {
  fs.rmSync(dir, { recursive: true, force: true });
}

function readJson(file) {
  return JSON.parse(fs.readFileSync(file, 'utf8'));
}

module.exports = {
  BOOT_DIR,
  CERT_PATH,
  CERT_PEM,
  EXAMPLE_CONFIG,
  REPO_ROOT,
  REWRITER_DIR,
  baseConfig,
  closeServer,
  freePort,
  httpRequest,
  httpsRequest,
  makeTempDir,
  readJson,
  removeDir,
  silentLog,
  startHttpOrigin,
  startHttpsOrigin,
  startTestServers,
  writeConfigFile,
};
