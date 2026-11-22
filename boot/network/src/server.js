'use strict';

const http = require('node:http');
const http2 = require('node:http2');
const tls = require('node:tls');
const { matchRoute, JSON_CONTENT_TYPE } = require('./routes');
const { createUpstream } = require('./upstream');

const TEXT_CONTENT_TYPE = 'text/plain; charset=utf-8';

function sendText(res, status, text) {
  res.writeHead(status, { 'content-type': TEXT_CONTENT_TYPE });
  res.end(text);
}

function sendMock(res, route) {
  res.writeHead(200, { 'content-type': JSON_CONTENT_TYPE });
  res.end(route.body);
}

function failRequest(res, err) {
  console.error('[handler]', err?.code ?? err?.message ?? err);
  if (res.headersSent) {
    res.destroy();
    return;
  }
  sendText(res, 500, 'Internal Server Error');
}

function createRequestHandler({ passthrough }) {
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
      const route = matchRoute(host, url.pathname);
      const action = route ? route.action : 'passthrough';
      console.log(`${scheme} h${req.httpVersionMajor} ${req.method} ${host}${url.pathname} -> ${action}`);

      try {
        if (route?.action === 'mock') {
          sendMock(res, route);
        } else if (route?.action === 'reject') {
          sendText(res, 403, 'Forbidden');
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

async function startServers(config, { certPem = null } = {}) {
  if (config.httpsPort !== null && certPem === null) {
    throw new Error('cert: a certificate PEM is required when listen.httpsPort is set');
  }

  const upstream = createUpstream();
  const handle = createRequestHandler({ passthrough: upstream.passthrough });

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
      httpsServer = createSecureServer(certPem, handle('https'));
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
