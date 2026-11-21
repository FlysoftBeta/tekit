'use strict';

const HANDLERS = new Set(['logStrategy']);
const ROUTE_FIELDS = new Set(['host', 'path', 'mock', 'reject', 'handler', 'passthrough']);
const APK_FILE_NAME = /^([0-9a-f]{32})\.apk$/i;

function configError(message) {
  return new Error(`config: ${message}`);
}

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

// glob: '*' matches any run of characters, everything else is literal.
function glob(pattern, flags) {
  const body = pattern
    .split('*')
    .map(part => part.replace(/[.+?^${}()|[\]\\]/g, '\\$&'))
    .join('.*');
  return new RegExp(`^${body}$`, flags);
}

function compileRoutes(rawRoutes) {
  if (!Array.isArray(rawRoutes)) {
    throw configError('routes must be an array');
  }
  return rawRoutes.map((raw, index) => compileRoute(raw, index));
}

function compileRoute(raw, index) {
  const where = `routes[${index}]`;
  if (!isPlainObject(raw)) {
    throw configError(`${where} must be an object`);
  }
  for (const key of Object.keys(raw)) {
    if (!ROUTE_FIELDS.has(key)) {
      throw configError(`${where} has unknown field "${key}"`);
    }
  }
  if (typeof raw.host !== 'string' || raw.host.length === 0) {
    throw configError(`${where}.host must be a non-empty glob string`);
  }
  if (typeof raw.path !== 'string' || raw.path.length === 0) {
    throw configError(`${where}.path must be a non-empty glob string`);
  }

  const actions = ['mock', 'reject', 'handler', 'passthrough'].filter(key =>
    Object.prototype.hasOwnProperty.call(raw, key));
  if (actions.length !== 1) {
    throw configError(`${where} must have exactly one action of: mock, reject, handler, passthrough`);
  }
  const action = actions[0];
  const route = {
    host: raw.host,
    path: raw.path,
    action,
    hostRe: glob(raw.host, 'i'),
    pathRe: glob(raw.path, ''),
  };

  if (action === 'mock') {
    if (typeof raw.mock !== 'string' && !isPlainObject(raw.mock)) {
      throw configError(`${where}.mock must be a JSON object or a string`);
    }
    route.mock = raw.mock;
  } else if (action === 'reject') {
    if (raw.reject !== true) {
      throw configError(`${where}.reject must be true`);
    }
  } else if (action === 'handler') {
    if (typeof raw.handler !== 'string' || !HANDLERS.has(raw.handler)) {
      throw configError(`${where}.handler must be one of: ${[...HANDLERS].join(', ')}`);
    }
    route.handler = raw.handler;
  } else if (raw.passthrough !== true) {
    throw configError(`${where}.passthrough must be true`);
  }

  return route;
}

// Routes are ordered: the first host+path match wins.
function matchRoute(routes, hostname, pathname) {
  for (const route of routes) {
    if (route.hostRe.test(hostname) && route.pathRe.test(pathname)) {
      return route;
    }
  }
  return null;
}

// Returns null when the request is not an APK request (host or prefix mismatch),
// { md5 } for a well-formed <32 hex>.apk request, { md5: null } for a malformed one.
function matchApkRequest(apk, hostname, pathname) {
  if (!apk) {
    return null;
  }
  if (hostname.toLowerCase() !== apk.host || !pathname.startsWith(apk.pathPrefix)) {
    return null;
  }
  const match = APK_FILE_NAME.exec(pathname.slice(apk.pathPrefix.length));
  return { md5: match ? match[1].toLowerCase() : null };
}

module.exports = {
  glob,
  compileRoutes,
  matchRoute,
  matchApkRequest,
};
