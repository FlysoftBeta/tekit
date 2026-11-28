'use strict';

const http = require('node:http');
const http2 = require('node:http2');
const https = require('node:https');
const tls = require('node:tls');
const net = require('node:net');
const dns = require('node:dns');

// Public resolvers for upstream connections, same as the prototype proxy. The
// network config only describes the listeners, so DNS is not configurable.
const DNS_SERVERS = ['1.1.1.1', '8.8.8.8', '114.114.114.114'];

const HOP_BY_HOP = new Set([
  'connection', 'keep-alive', 'proxy-connection', 'transfer-encoding',
  'upgrade', 'te', 'trailer', 'proxy-authorization', 'proxy-authenticate',
  'http2-settings',
]);

function stripHeaders(headers) {
  const result = {};
  for (const [name, value] of Object.entries(headers)) {
    if (!HOP_BY_HOP.has(name) && !name.startsWith(':')) {
      result[name] = value;
    }
  }
  return result;
}

// The WebSocket passthrough only exists so the App can fetch the real MDM application list
// past the boot network's own mocks; it relays to no other host.
const RELAY_HOSTS = new Set(['api.changyan.com']);

// passthrough talks to the real origin. DNS goes through the built-in public
// resolvers; TLS upstream reuses an HTTP/2 session when the origin supports it.
// relayHosts exists for tests that relay to a local origin; production uses RELAY_HOSTS.
function createUpstream({ relayHosts = RELAY_HOSTS } = {}) {
  const resolver = new dns.promises.Resolver({ timeout: 2000, tries: 2 });
  resolver.setServers(DNS_SERVERS);
  const dnsCache = new Map();
  const sessions = new Map();

  async function resolveAll(host) {
    const hit = dnsCache.get(host);
    if (hit && hit.exp > Date.now()) {
      return hit.addrs;
    }

    const [v4, v6] = await Promise.all([
      resolver.resolve4(host, { ttl: true }).catch(() => []),
      resolver.resolve6(host, { ttl: true }).catch(() => []),
    ]);
    const addrs = [];
    for (let i = 0; i < Math.max(v4.length, v6.length); i++) {
      if (v6[i]) addrs.push({ address: v6[i].address, family: 6, ttl: v6[i].ttl });
      if (v4[i]) addrs.push({ address: v4[i].address, family: 4, ttl: v4[i].ttl });
    }
    if (addrs.length === 0) {
      throw Object.assign(new Error(`DNS no result: ${host}`), { code: 'ENOTFOUND' });
    }

    const ttl = Math.max(30, Math.min(...addrs.map(addr => addr.ttl)));
    dnsCache.set(host, { exp: Date.now() + ttl * 1000, addrs });
    return addrs;
  }

  function lookup(host, options, callback) {
    if (typeof options === 'function') {
      [callback, options] = [options, {}];
    }
    const family = net.isIP(host);
    const pending = family
      ? Promise.resolve([{ address: host, family }])
      : resolveAll(host);
    pending.then(list => {
      let filtered = list;
      if (options.family === 4 || options.family === 6) {
        filtered = list.filter(addr => addr.family === options.family);
      }
      if (filtered.length === 0) {
        callback(Object.assign(new Error(`no IPv${options.family} for ${host}`), { code: 'ENOTFOUND' }));
        return;
      }
      if (options.all) {
        callback(null, filtered.map(({ address, family: addrFamily }) => ({ address, family: addrFamily })));
      } else {
        callback(null, filtered[0].address, filtered[0].family);
      }
    }, callback);
  }

  const agentOptions = {
    keepAlive: true,
    lookup,
    autoSelectFamily: true,
    autoSelectFamilyAttemptTimeout: 250,
  };
  const httpAgent = new http.Agent(agentOptions);
  const httpsAgent = new https.Agent(agentOptions);

  function getSession(host) {
    const cached = sessions.get(host);
    if (cached) {
      return cached;
    }

    const pending = new Promise((resolve, reject) => {
      const socket = tls.connect({
        host,
        port: 443,
        servername: net.isIP(host) ? undefined : host,
        ALPNProtocols: ['h2', 'http/1.1'],
        lookup,
        autoSelectFamily: true,
        autoSelectFamilyAttemptTimeout: 250,
      });
      socket.once('error', reject);
      socket.once('secureConnect', () => {
        socket.off('error', reject);
        if (socket.alpnProtocol !== 'h2') {
          socket.destroy();
          setTimeout(() => sessions.delete(host), 600e3).unref();
          resolve(null);
          return;
        }
        const session = http2.connect(`https://${host}`, { createConnection: () => socket });
        const drop = () => {
          if (sessions.get(host) === pending) {
            sessions.delete(host);
          }
        };
        session.on('error', drop).on('close', drop).on('goaway', drop);
        session.setTimeout(120e3, () => session.close());
        resolve(session);
      });
    });
    sessions.set(host, pending);
    pending.catch(() => sessions.delete(host));
    return pending;
  }

  function hasHeader(headers, name) {
    return Object.keys(headers).some(key => key.toLowerCase() === name);
  }

  function headerPairs(headers) {
    const pairs = [];
    for (const [name, value] of Object.entries(headers)) {
      if (HOP_BY_HOP.has(name) || name.startsWith(':')) {
        continue;
      }
      if (Array.isArray(value)) {
        for (const item of value) {
          pairs.push([name, item]);
        }
      } else {
        pairs.push([name, value]);
      }
    }
    return pairs;
  }

  function responseHeaderPairs(res) {
    const pairs = [];
    const raw = res.rawHeaders ?? [];
    for (let i = 0; i + 1 < raw.length; i += 2) {
      if (HOP_BY_HOP.has(raw[i].toLowerCase())) {
        continue;
      }
      pairs.push([raw[i], raw[i + 1]]);
    }
    return pairs;
  }

  /**
   * Issues one request to the origin and buffers the answer. Used by the private
   * API's WebSocket passthrough; `headers` is a [[name, value]] list as received.
   */
  function relay({ method = 'GET', url, headers = [], body = null, timeoutMs = 120e3 }) {
    let target;
    try {
      target = new URL(url);
    } catch {
      return Promise.reject(new Error(`invalid URL: ${url}`));
    }
    if (target.protocol !== 'http:' && target.protocol !== 'https:') {
      return Promise.reject(new Error(`unsupported URL protocol: ${target.protocol}`));
    }
    const host = target.hostname.replace(/^\[|\]$/g, '');
    if (!relayHosts.has(host.toLowerCase())) {
      return Promise.reject(new Error(`relay to ${host} is not allowed`));
    }
    const requestHeaders = {};
    for (const pair of Array.isArray(headers) ? headers : []) {
      if (!Array.isArray(pair) || pair.length !== 2) {
        continue;
      }
      const [name, value] = pair;
      if (typeof name !== 'string' || typeof value !== 'string' || name === '') {
        continue;
      }
      const lower = name.toLowerCase();
      if (HOP_BY_HOP.has(lower) || lower === 'host') {
        continue;
      }
      if (requestHeaders[name] === undefined) {
        requestHeaders[name] = value;
      } else if (Array.isArray(requestHeaders[name])) {
        requestHeaders[name].push(value);
      } else {
        requestHeaders[name] = [requestHeaders[name], value];
      }
    }
    if (body !== null && !hasHeader(requestHeaders, 'content-length')) {
      requestHeaders['Content-Length'] = String(body.length);
    }
    const secure = target.protocol === 'https:';
    const library = secure ? https : http;
    return new Promise((resolve, reject) => {
      const request = library.request({
        host,
        port: target.port === '' ? (secure ? 443 : 80) : target.port,
        method,
        path: `${target.pathname}${target.search}`,
        headers: requestHeaders,
        servername: net.isIP(host) ? undefined : host,
        agent: secure ? httpsAgent : httpAgent,
        lookup,
        autoSelectFamily: true,
        autoSelectFamilyAttemptTimeout: 250,
      }, response => {
        const chunks = [];
        response.on('data', chunk => chunks.push(chunk));
        response.on('end', () => resolve({
          status: response.statusCode,
          headers: responseHeaderPairs(response),
          body: Buffer.concat(chunks),
        }));
        response.on('error', error => reject(new Error(`read response failed: ${error.message}`)));
      });
      request.setTimeout(timeoutMs, () => {
        request.destroy(new Error(`request timeout (${timeoutMs} ms)`));
      });
      request.on('error', error => reject(new Error(`request failed: ${error.message}`)));
      if (body !== null) {
        request.write(body);
      }
      request.end();
    });
  }

  async function passthrough(req, res, url) {
    const host = url.hostname.replace(/^\[|\]$/g, '');
    let upstreamRequest;
    const fail = err => {
      console.error(`[upstream] ${host}${url.pathname}: ${err.code ?? err.message}`);
      if (res.headersSent) {
        req.destroy();
        return;
      }
      res.writeHead(502, { 'content-type': 'text/plain; charset=utf-8' });
      res.end(`Bad Gateway: ${err.code ?? err.message}`);
    };

    const secure = url.protocol === 'https:';
    let session = null;
    if (secure) {
      try {
        session = await getSession(host);
        if (session && (session.closed || session.destroyed)) {
          sessions.delete(host);
          session = await getSession(host);
        }
      } catch (err) {
        fail(err);
        return;
      }
    }

    if (session) {
      try {
        const { host: ignored, ...headers } = stripHeaders(req.headers);
        upstreamRequest = session.request({
          ...headers,
          ':method': req.method,
          ':path': req.url,
          ':authority': url.hostname,
          ':scheme': 'https',
        });
      } catch (err) {
        fail(err);
        return;
      }
      upstreamRequest.on('response', headers => {
        res.writeHead(headers[':status'], stripHeaders(headers));
        upstreamRequest.pipe(res);
      });
    } else {
      upstreamRequest = (secure ? https : http).request({
        host,
        port: secure ? 443 : 80,
        method: req.method,
        path: req.url,
        headers: { ...stripHeaders(req.headers), host: url.hostname },
        servername: net.isIP(host) ? undefined : host,
        agent: secure ? httpsAgent : httpAgent,
      }, upstreamResponse => {
        res.writeHead(upstreamResponse.statusCode, stripHeaders(upstreamResponse.headers));
        upstreamResponse.pipe(res);
      });
    }

    upstreamRequest.on('error', fail);
    res.on('close', () => {
      if (!res.writableEnded) {
        upstreamRequest.destroy();
      }
    });
    req.pipe(upstreamRequest);
  }

  function close() {
    for (const pending of sessions.values()) {
      Promise.resolve(pending)
        .then(session => session?.close())
        .catch(() => {});
    }
    sessions.clear();
    dnsCache.clear();
    httpAgent.destroy();
    httpsAgent.destroy();
  }

  return { passthrough, relay, close };
}

module.exports = { RELAY_HOSTS, createUpstream };
