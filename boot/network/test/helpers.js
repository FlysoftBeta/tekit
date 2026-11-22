'use strict';

const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { loadConfig } = require('../src/config');
const { startServers } = require('../src/server');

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
  return { listen: { httpPort: 0, httpsPort: null, ...listen } };
}

async function startTestServers(dir, raw, options = {}) {
  const configPath = writeConfigFile(dir, raw);
  const config = loadConfig(configPath);
  const runtime = await startServers(config, options);
  return {
    runtime,
    config,
    httpPort: runtime.httpServer ? runtime.httpServer.address().port : null,
    httpsPort: runtime.httpsServer ? runtime.httpsServer.address().port : null,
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

function removeDir(dir) {
  fs.rmSync(dir, { recursive: true, force: true });
}

module.exports = {
  makeTempDir,
  writeConfigFile,
  baseConfig,
  startTestServers,
  httpRequest,
  removeDir,
};
