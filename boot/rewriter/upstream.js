'use strict';

// Streams requests that do not match a mock route to the origin. The origin
// transport mirrors the intercepted request: an HTTPS listener forwards over
// HTTPS (default port 443), an HTTP listener over HTTP (default port 80). All
// hosts are forwarded; there is no host allowlist. Failures and timeouts answer
// 502 Bad Gateway. A caller-supplied rewrite buffers only the matched answers up
// to the rewrite body limit and streams larger ones through unchanged.

const http = require('node:http');
const https = require('node:https');
const net = require('node:net');

const { MAX_REWRITE_BODY_BYTES } = require('./rewrites');

const DEFAULT_TIMEOUT_MS = 30_000;
const TEXT_CONTENT_TYPE = 'text/plain; charset=utf-8';

const HOP_BY_HOP = new Set([
  'connection', 'keep-alive', 'proxy-connection', 'transfer-encoding',
  'upgrade', 'te', 'trailer', 'proxy-authorization', 'proxy-authenticate',
]);

function strippedHeaders(headers) {
  const blocked = new Set(HOP_BY_HOP);
  const connection = headers.connection;
  if (typeof connection === 'string') {
    for (const token of connection.split(',')) {
      const name = token.trim().toLowerCase();
      if (name !== '') {
        blocked.add(name);
      }
    }
  }

  const result = {};
  for (const [name, value] of Object.entries(headers)) {
    if (name.startsWith(':') || blocked.has(name.toLowerCase())) {
      continue;
    }
    result[name] = value;
  }
  return result;
}

function originTarget(url) {
  const secure = url.protocol === 'https:';
  const host = url.hostname.replace(/^\[|\]$/g, '');
  const defaultPort = secure ? 443 : 80;
  return {
    secure,
    host,
    port: url.port === '' ? defaultPort : Number(url.port),
    path: `${url.pathname}${url.search}`,
    servername: secure && net.isIP(host) === 0 ? host : undefined,
  };
}

function createUpstream({
  timeoutMs = DEFAULT_TIMEOUT_MS,
  ca = undefined,
  log = console.error,
} = {}) {
  const httpAgent = new http.Agent({ keepAlive: true });
  const httpsAgent = new https.Agent({
    keepAlive: true,
    ...(ca === undefined ? {} : { ca }),
  });
  let closed = false;

  function forward(req, res, url, { rewrite = null } = {}) {
    const target = originTarget(url);
    let responded = false;
    let failed = false;

    const fail = err => {
      if (responded) {
        res.destroy();
        return;
      }
      if (failed) {
        return;
      }
      failed = true;
      log(`[upstream] ${target.host}${target.path}: ${err.code ?? err.message}`);
      req.resume();
      if (res.headersSent) {
        res.destroy();
        return;
      }
      res.writeHead(502, { 'content-type': TEXT_CONTENT_TYPE });
      res.end('Bad Gateway');
    };

    let proxyRequest;
    try {
      proxyRequest = (target.secure ? https : http).request({
        host: target.host,
        port: target.port,
        method: req.method,
        path: target.path,
        headers: strippedHeaders(req.headers),
        servername: target.servername,
        agent: target.secure ? httpsAgent : httpAgent,
      });
    } catch (err) {
      fail(err);
      return;
    }

    proxyRequest.setTimeout(timeoutMs, () => {
      proxyRequest.destroy(Object.assign(
        new Error(`origin timeout after ${timeoutMs} ms`),
        { code: 'ETIMEDOUT' },
      ));
    });

    proxyRequest.on('response', upstreamResponse => {
      if (res.headersSent || res.destroyed) {
        upstreamResponse.destroy();
        return;
      }
      responded = true;
      const status = upstreamResponse.statusCode ?? 502;
      const headers = strippedHeaders(upstreamResponse.headers);
      upstreamResponse.on('error', () => res.destroy());
      if (typeof rewrite !== 'function') {
        res.writeHead(status, headers);
        upstreamResponse.pipe(res);
        return;
      }

      const chunks = [];
      let total = 0;
      let done = false;

      const send = answer => {
        if (done) {
          return;
        }
        done = true;
        upstreamResponse.removeListener('data', onData);
        upstreamResponse.removeListener('end', onEnd);
        res.writeHead(answer.status, answer.headers);
        res.end(answer.body);
      };

      const streamThrough = () => {
        if (done) {
          return;
        }
        done = true;
        upstreamResponse.removeListener('data', onData);
        upstreamResponse.removeListener('end', onEnd);
        res.writeHead(status, headers);
        for (const chunk of chunks) {
          res.write(chunk);
        }
        chunks.length = 0;
        upstreamResponse.pipe(res);
      };

      const onData = chunk => {
        total += chunk.length;
        chunks.push(chunk);
        if (total > MAX_REWRITE_BODY_BYTES) {
          streamThrough();
        }
      };
      const onEnd = () => {
        const raw = Buffer.concat(chunks);
        let rewritten = null;
        try {
          rewritten = rewrite({ status, headers, body: raw });
        } catch (err) {
          log(`[rewrite] ${target.host}${target.path}: ${err.message}`);
        }
        send(rewritten ?? { status, headers, body: raw });
      };

      upstreamResponse.on('data', onData);
      upstreamResponse.on('end', onEnd);
    });

    proxyRequest.on('error', fail);
    req.on('error', () => proxyRequest.destroy());
    res.on('close', () => {
      if (!res.writableEnded) {
        proxyRequest.destroy();
      }
    });
    req.pipe(proxyRequest);
  }

  function close() {
    if (closed) {
      return;
    }
    closed = true;
    httpAgent.destroy();
    httpsAgent.destroy();
  }

  return {
    forward(req, res, url, options = {}) {
      if (closed) {
        res.writeHead(502, { 'content-type': TEXT_CONTENT_TYPE });
        res.end('Bad Gateway');
        return;
      }
      forward(req, res, url, options);
    },
    close,
  };
}

/**
 * Buffered origin forward for the private passthrough. The frame is small (the V7 request) and the
 * response is bounded, so the private listener can answer with one JSON document instead of
 * streaming. Only HTTPS origins are accepted here; the private handler validates the URL before
 * calling this.
 */
function createBufferedUpstream({
  timeoutMs = DEFAULT_TIMEOUT_MS,
  ca = undefined,
  log = console.error,
  maxResponseBytes = 16 * 1024 * 1024,
} = {}) {
  function forward({ method, url, headers, body }) {
    return new Promise((resolve, reject) => {
      const target = new URL(url);
      if (target.protocol !== 'https:') {
        reject(new Error('the buffered upstream only forwards HTTPS URLs'));
        return;
      }
      const request = https.request({
        host: target.hostname,
        port: target.port === '' ? 443 : Number(target.port),
        method,
        path: `${target.pathname}${target.search}`,
        headers: strippedHeaders(headers),
        servername: net.isIP(target.hostname) === 0 ? target.hostname : undefined,
        agent: false,
        ...(ca === undefined ? {} : { ca }),
      }, response => {
        const chunks = [];
        let total = 0;
        response.on('data', chunk => {
          total += chunk.length;
          if (total > maxResponseBytes) {
            request.destroy(new Error(`origin response exceeds ${maxResponseBytes} bytes`));
            return;
          }
          chunks.push(chunk);
        });
        response.on('end', () => {
          resolve({
            status: response.statusCode ?? 502,
            headers: strippedHeaders(response.headers),
            body: Buffer.concat(chunks),
          });
        });
        response.on('error', reject);
      });
      request.setTimeout(timeoutMs, () => {
        request.destroy(Object.assign(
          new Error(`origin timeout after ${timeoutMs} ms`),
          { code: 'ETIMEDOUT' },
        ));
      });
      request.on('error', error => {
        log(`[passthrough] ${target.host}${target.path}: ${error.code ?? error.message}`);
        reject(error);
      });
      if (body !== null && body !== undefined) {
        request.write(body);
      }
      request.end();
    });
  }

  return { forward, close() {} };
}

module.exports = { DEFAULT_TIMEOUT_MS, createBufferedUpstream, createUpstream };
