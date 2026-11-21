'use strict';

const fs = require('node:fs');
const http = require('node:http');
const http2 = require('node:http2');
const tls = require('node:tls');
const { matchRoute, matchApkRequest } = require('./routes');
const { createHandlers } = require('./handlers');
const { createUpstream } = require('./upstream');

const APK_CONTENT_TYPE = 'application/vnd.android.package-archive';
const TEXT_CONTENT_TYPE = 'text/plain; charset=utf-8';

function sendText(res, status, text) {
  res.writeHead(status, { 'content-type': TEXT_CONTENT_TYPE });
  res.end(text);
}

function sendMock(res, mock) {
  const json = typeof mock === 'object';
  res.writeHead(200, {
    'content-type': json ? 'application/json; charset=utf-8' : TEXT_CONTENT_TYPE,
  });
  res.end(json ? JSON.stringify(mock) : mock);
}

function failRequest(res, err) {
  console.error('[handler]', err?.code ?? err?.message ?? err);
  if (res.headersSent) {
    res.destroy();
    return;
  }
  sendText(res, 500, 'Internal Server Error');
}

async function serveApk(res, file) {
  let stat;
  try {
    stat = await fs.promises.stat(file);
    if (!stat.isFile()) {
      throw Object.assign(new Error('not a regular file'), { code: 'ENOENT' });
    }
  } catch (err) {
    console.error(`[apk] ${file}: ${err.code ?? err.message}`);
    sendText(res, 404, 'Not Found');
    return;
  }

  res.writeHead(200, {
    'content-type': APK_CONTENT_TYPE,
    'content-length': String(stat.size),
  });
  const stream = fs.createReadStream(file);
  stream.on('error', err => {
    console.error(`[apk] ${file}: ${err.code ?? err.message}`);
    res.destroy();
  });
  res.on('close', () => stream.destroy());
  stream.pipe(res);
}

function createRequestHandler({ routes, apk, handlers, passthrough }) {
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
      const apkRequest = matchApkRequest(apk, host, url.pathname);
      if (apkRequest) {
        if (!apkRequest.md5) {
          console.log(`${scheme} h${req.httpVersionMajor} ${req.method} ${host}${url.pathname} -> apk malformed`);
          sendText(res, 404, 'Not Found');
          return;
        }
        console.log(`${scheme} h${req.httpVersionMajor} ${req.method} ${host}${url.pathname} -> apk ${apkRequest.md5}`);
        serveApk(res, apk.file).catch(err => failRequest(res, err));
        return;
      }

      const route = matchRoute(routes, host, url.pathname);
      const action = route
        ? (route.action === 'handler' ? route.handler : route.action)
        : 'passthrough';
      console.log(`${scheme} h${req.httpVersionMajor} ${req.method} ${host}${url.pathname} -> ${action}`);

      try {
        if (route?.action === 'reject') {
          sendText(res, 403, 'Forbidden');
        } else if (route?.action === 'mock') {
          sendMock(res, route.mock);
        } else if (route?.action === 'handler') {
          Promise.resolve(handlers[route.handler](req, res, url))
            .catch(err => failRequest(res, err));
        } else {
          Promise.resolve(passthrough(req, res, url))
            .catch(err => failRequest(res, err));
        }
      } catch (err) {
        failRequest(res, err);
      }
    };
  };
}

function createSecureServer(config, handler) {
  let pem;
  try {
    pem = fs.readFileSync(config.certPath);
  } catch (err) {
    throw new Error(`config: cannot read cert ${config.certPath}: ${err.code ?? err.message}`);
  }
  let defaultContext;
  try {
    defaultContext = tls.createSecureContext({ cert: pem, key: pem });
  } catch (err) {
    throw new Error(`config: invalid cert ${config.certPath}: ${err.message}`);
  }

  // The config carries a single PEM, so every SNI name selects the default
  // certificate.
  const sniCallback = (servername, callback) => callback(null, defaultContext);

  return http2.createSecureServer({
    cert: pem,
    key: pem,
    allowHTTP1: true,
    SNICallback: sniCallback,
  }, handler);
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

function closeServer(server) {
  return new Promise(resolve => {
    server.close(() => resolve());
    server.closeIdleConnections?.();
  });
}

async function startServers(config) {
  const upstream = createUpstream(config.dns);
  const handlers = createHandlers({ passthrough: upstream.passthrough });
  const handle = createRequestHandler({
    routes: config.routes,
    apk: config.apk,
    handlers,
    passthrough: upstream.passthrough,
  });

  const servers = [];
  let httpServer = null;
  let httpsServer = null;
  try {
    if (config.httpPort !== null) {
      httpServer = http.createServer(handle('http'));
      servers.push(httpServer);
      await listen(httpServer, config.httpPort, 'http');
    }
    if (config.httpsPort !== null) {
      httpsServer = createSecureServer(config, handle('https'));
      servers.push(httpsServer);
      await listen(httpsServer, config.httpsPort, 'https');
    }
  } catch (err) {
    upstream.close();
    await Promise.all(servers.map(server => closeServer(server)));
    throw err;
  }

  async function close() {
    upstream.close();
    await Promise.all(servers.map(server => closeServer(server)));
  }

  return { httpServer, httpsServer, close };
}

module.exports = { startServers };
