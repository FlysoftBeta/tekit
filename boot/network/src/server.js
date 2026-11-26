'use strict';

const http = require('node:http');
const http2 = require('node:http2');
const https = require('node:https');
const tls = require('node:tls');

const { matchRoute, mockBody } = require('./routes');
const { createUpstream } = require('./upstream');
const { createPassthroughUpgradeHandler, createPrivateHandler } = require('./private');
const { recordV7Form, v7Directory } = require('./v7');

const TEXT_CONTENT_TYPE = 'text/plain; charset=utf-8';
const MAX_V7_FORM_BYTES = 32 * 1024 * 1024;

function sendText(res, status, text) {
  res.writeHead(status, { 'content-type': TEXT_CONTENT_TYPE });
  res.end(text);
}

function sendMock(res, route) {
  const body = route.mock === undefined ? route.body : mockBody(route.mock);
  res.writeHead(200, { 'content-type': route.contentType });
  res.end(body);
}

function failRequest(res, err) {
  console.error('[handler]', err?.code ?? err?.message ?? err);
  if (res.headersSent) {
    res.destroy();
    return;
  }
  sendText(res, 500, 'Internal Server Error');
}

function readRequestBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let length = 0;
    req.on('data', (chunk) => {
      length += chunk.length;
      if (length > MAX_V7_FORM_BYTES) {
        req.destroy(new Error('v7 form body is too big'));
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

async function recordV7Request(req, res, formDirectory, log) {
  let body = Buffer.alloc(0);
  try {
    body = await readRequestBody(req);
  } catch (error) {
    log(`[v7] cannot read form body: ${error.message}`);
  }
  try {
    const file = recordV7Form(formDirectory, body);
    log(`[v7] recorded ${body.length} bytes to ${file}`);
  } catch (error) {
    log(`[v7] cannot record form body: ${error.code ?? error.message}`);
  }
  sendText(res, 403, 'Forbidden');
}

function createRequestHandler({ passthrough, mocks, formDirectory, log = console.log }) {
  return function handleFor(scheme) {
    return function handleRequest(req, res) {
      const authority = req.headers[':authority'] || req.headers.host || req.socket.servername || '';
      let url;
      try {
        url = new URL(req.url, `${scheme}://${authority}`);
      } catch {
        sendText(res, 400, 'Bad Request');
        return;
      }

      const host = url.hostname.replace(/^\[|\]$/g, '');
      const route = matchRoute(host, url.pathname, mocks);
      const action = route === null ? 'passthrough' : route.action;
      log(`${scheme} h${req.httpVersionMajor} ${req.method} ${host}${url.pathname} -> ${action}`);

      try {
        if (route === null) {
          Promise.resolve(passthrough(req, res, url)).catch(err => failRequest(res, err));
        } else if (route.action === 'mock') {
          sendMock(res, route);
        } else if (route.action === 'record') {
          recordV7Request(req, res, formDirectory, log).catch(err => failRequest(res, err));
        } else {
          throw new Error(`unknown route action ${route.action}`);
        }
      } catch (err) {
        failRequest(res, err);
      }
    };
  };
}

function createSecureServer(certPem, handler) {
  let defaultContext;
  try {
    defaultContext = tls.createSecureContext({ cert: certPem, key: certPem });
  } catch (err) {
    throw new Error(`cert: invalid PEM: ${err.message}`);
  }

  // The PEM carries a single key and certificate chain, so every SNI name
  // selects the default certificate.
  const sniCallback = (servername, callback) => callback(null, defaultContext);

  return http2.createSecureServer({
    cert: certPem,
    key: certPem,
    allowHTTP1: true,
    SNICallback: sniCallback,
  }, handler);
}

function createPrivateServer(certPem, handler) {
  try {
    tls.createSecureContext({ cert: certPem, key: certPem });
  } catch (err) {
    throw new Error(`cert: invalid PEM: ${err.message}`);
  }
  return https.createServer({ cert: certPem, key: certPem }, handler);
}

function listen(server, port, label) {
  return new Promise((resolve, reject) => {
    const onError = err => {
      server.off('listening', onListening);
      reject(new Error(`cannot listen on ${label} port ${port}: ${err.code ?? err.message}`));
    };
    const onListening = () => {
      server.off('error', onError);
      resolve();
    };
    server.once('error', onError);
    server.once('listening', onListening);
    server.listen(port);
  });
}

function closeServer(server, sockets) {
  return new Promise(resolve => {
    if (server === null) {
      resolve();
      return;
    }
    server.close(() => resolve());
    for (const socket of sockets) {
      socket.destroy();
    }
    server.closeIdleConnections?.();
    server.closeAllConnections?.();
  });
}

async function startServers(config, {
  certPem = null,
  createUpstreamImpl = createUpstream,
  log = console.log,
} = {}) {
  if (typeof config.configPath !== 'string' || config.configPath === '') {
    throw new Error('config: configPath is required to record V7 bodies');
  }
  const needsTls = config.httpsPort !== null || config.privatePort !== null;
  if (needsTls && certPem === null) {
    throw new Error('cert: a certificate PEM is required when listen.httpsPort or listen.privatePort is set');
  }

  const upstream = createUpstreamImpl();
  const formDirectory = v7Directory(config.configPath);
  const handle = createRequestHandler({
    passthrough: upstream.passthrough,
    mocks: config.mocks,
    formDirectory,
    log,
  });
  const privateHandler = createPrivateHandler({ log });
  const upgradeHandler = createPassthroughUpgradeHandler({ relay: upstream.relay, log });

  const sockets = new Set();
  const servers = [];
  const track = (server) => {
    server.on('connection', (socket) => {
      sockets.add(socket);
      socket.on('close', () => sockets.delete(socket));
    });
  };

  let httpServer = null;
  let httpsServer = null;
  let privateServer = null;
  try {
    if (config.httpPort !== null) {
      httpServer = http.createServer(handle('http'));
      track(httpServer);
      servers.push(httpServer);
      await listen(httpServer, config.httpPort, 'http');
    }
    if (config.httpsPort !== null) {
      httpsServer = createSecureServer(certPem, handle('https'));
      track(httpsServer);
      servers.push(httpsServer);
      await listen(httpsServer, config.httpsPort, 'https');
    }
    if (config.privatePort !== null) {
      privateServer = createPrivateServer(certPem, privateHandler);
      privateServer.on('upgrade', upgradeHandler);
      track(privateServer);
      servers.push(privateServer);
      await listen(privateServer, config.privatePort, 'private');
    }
  } catch (err) {
    upstream.close();
    await Promise.all(servers.map(server => closeServer(server, sockets)));
    throw err;
  }

  async function close() {
    upstream.close();
    await Promise.all(servers.map(server => closeServer(server, sockets)));
  }

  return { httpServer, httpsServer, privateServer, close };
}

module.exports = { startServers };
