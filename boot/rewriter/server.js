'use strict';

// HTTP, HTTPS and private TLS listeners for the rewriter. HTTPS and the private
// listener serve the combined PEM as both key and certificate; every SNI name
// selects that default context.
//
// The public listeners answer the mock routes or forward to upstream. The
// private listener serves only the Boot Network status document; it never
// matches a mock route and never forwards.

const http = require('node:http');
const https = require('node:https');
const tls = require('node:tls');

const { createPrivateHandler } = require('./private');
const { matchRoute, mockBody } = require('./routes');
const { createBufferedUpstream: createDefaultPassthrough, createUpstream: createDefaultUpstream } = require('./upstream');

const TEXT_CONTENT_TYPE = 'text/plain; charset=utf-8';
const SHUTDOWN_GRACE_MS = 3_000;

function sendText(res, status, text) {
  res.writeHead(status, { 'content-type': TEXT_CONTENT_TYPE });
  res.end(text);
}

function sendMock(res, route) {
  const body = route.body === undefined ? mockBody(route.mock) : route.body;
  res.writeHead(200, { 'content-type': route.contentType });
  res.end(body);
}

function failRequest(res, err, log) {
  log(`[handler] ${err.code ?? err.message}`);
  if (res.headersSent) {
    res.destroy();
    return;
  }
  sendText(res, 500, 'Internal Server Error');
}

function requestAuthority(req) {
  return req.headers.host || req.socket.servername || '';
}

function createRequestHandler({ config, upstream, log = console.log }) {
  return function handleRequest(req, res) {
    const scheme = req.socket.encrypted ? 'https' : 'http';
    let url;
    try {
      url = new URL(req.url, `${scheme}://${requestAuthority(req) || 'localhost'}`);
    } catch {
      req.resume();
      sendText(res, 400, 'Bad Request');
      return;
    }

    const host = url.hostname.replace(/^\[|\]$/g, '');
    const route = matchRoute(host, url.pathname, config.mocks);
    const action = route === null
      ? (config.upstream ? 'upstream' : 'not-found')
      : (route.action === 'forbidden' ? 'forbidden' : `mock:${route.mock ?? 'inline'}`);
    log(`${scheme} ${req.method} ${host}${url.pathname} -> ${action}`);

    try {
      if (route !== null) {
        req.resume();
        if (route.action === 'forbidden') {
          sendText(res, 403, 'Forbidden');
        } else if (route.action === 'mock') {
          sendMock(res, route);
        } else {
          throw new Error(`unknown route action ${route.action}`);
        }
        return;
      }

      if (!config.upstream) {
        req.resume();
        sendText(res, 404, 'Not Found');
        return;
      }
      upstream.forward(req, res, url);
    } catch (err) {
      failRequest(res, err, log);
    }
  };
}

function createSecureServer(certPem, handler) {
  let defaultContext;
  try {
    defaultContext = tls.createSecureContext({ key: certPem, cert: certPem });
  } catch (err) {
    throw new Error(`cert: invalid PEM: ${err.message}`);
  }

  return https.createServer({
    key: certPem,
    cert: certPem,
    SNICallback: (_servername, callback) => callback(null, defaultContext),
  }, handler);
}

function listen(server, port, label, log) {
  return new Promise((resolve, reject) => {
    const onError = err => {
      server.off('listening', onListening);
      reject(new Error(`cannot listen on ${label} port ${port}: ${err.message}`));
    };
    const onListening = () => {
      server.off('error', onError);
      server.on('error', err => log(`[${label}] server error: ${err.message}`));
      resolve();
    };
    server.once('error', onError);
    server.once('listening', onListening);
    server.listen(port);
  });
}

function closeServer(server) {
  return new Promise(resolve => {
    if (server === null || !server.listening) {
      resolve();
      return;
    }
    let done = false;
    const finish = () => {
      if (done) {
        return;
      }
      done = true;
      clearTimeout(timer);
      resolve();
    };
    const timer = setTimeout(() => {
      server.closeAllConnections?.();
    }, SHUTDOWN_GRACE_MS);
    timer.unref();
    server.close(finish);
    server.closeIdleConnections?.();
  });
}

async function startServers(config, {
  certPem = null,
  createUpstream = createDefaultUpstream,
  createPassthrough = createDefaultPassthrough,
  log = console.log,
} = {}) {
  if ((config.httpsPort !== null || config.privatePort !== null) && certPem === null) {
    throw new Error(
      'cert: a certificate PEM is required when listen.httpsPort or listen.privatePort is set',
    );
  }

  const upstream = createUpstream();
  if (upstream === null || typeof upstream.forward !== 'function') {
    throw new Error('upstream: createUpstream() must return an object with forward()');
  }
  const passthrough = createPassthrough({ log });
  if (passthrough === null || typeof passthrough.forward !== 'function') {
    throw new Error('passthrough: createPassthrough() must return an object with forward()');
  }

  const handler = createRequestHandler({ config, upstream, log });
  const servers = [];
  let httpServer = null;
  let httpsServer = null;
  let privateServer = null;

  try {
    if (config.httpPort !== null) {
      httpServer = http.createServer(handler);
      servers.push(httpServer);
      await listen(httpServer, config.httpPort, 'http', log);
    }
    if (config.httpsPort !== null) {
      httpsServer = createSecureServer(certPem, handler);
      servers.push(httpsServer);
      await listen(httpsServer, config.httpsPort, 'https', log);
    }
    if (config.privatePort !== null) {
      privateServer = createSecureServer(certPem, createPrivateHandler({ log, passthrough }));
      servers.push(privateServer);
      await listen(privateServer, config.privatePort, 'private', log);
    }
  } catch (err) {
    upstream.close?.();
    passthrough.close?.();
    await Promise.all(servers.map(closeServer));
    throw err;
  }

  let closing = null;
  function close() {
    if (closing !== null) {
      return closing;
    }
    closing = (async () => {
      upstream.close?.();
      passthrough.close?.();
      await Promise.all(servers.map(closeServer));
    })();
    return closing;
  }

  return { httpServer, httpsServer, privateServer, close };
}

module.exports = { createRequestHandler, createSecureServer, startServers };
