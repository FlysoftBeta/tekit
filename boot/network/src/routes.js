'use strict';

// Routes for the OEM MDM cloud API. They are built in and answer the same way
// as the App's BuiltinMitm routes: matching is case-insensitive host + exact
// path, first match wins; a request that does not match is forwarded upstream.
//
// Every route is switched by data/config/network.json `mocks.<toggle>`, named
// like the App's MockToggles field for the same interface. When a toggle is off
// the route does not match and the request goes upstream like any other.
//
// The five strategy/site endpoints are mocked from <repo>/mock/*.json.
// queryApplicationByConditionV7 is answered 403 and never forwarded; the boot
// network is stateless, so nothing is recorded.

const JSON_CONTENT_TYPE = 'application/json;charset=utf-8';
const LEGACY_JSON_CONTENT_TYPE = 'application/json; charset=utf-8';
const MDM_OK = '{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}';
const BIGDATA_OK = '{"code":200,"message":"","data":""}';

const ROUTES = [
  // Legacy empty-success answers of the MDM client.
  { toggle: 'sendMessage', host: 'api.changyan.com', path: '/mdm/sendMessageV3', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: MDM_OK },
  { toggle: 'checkCode', host: 'api.changyan.com', path: '/mdm/checkCodeV3', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: MDM_OK },
  { toggle: 'insertViolationRecord', host: 'api.changyan.com', path: '/mdm/dev/insertViolationRecord', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: MDM_OK },
  { toggle: 'uploadViolation', host: 'api.changyan.com', path: '/mdm/uploadViolationV4', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: MDM_OK },
  { toggle: 'queryApplication', host: 'api.changyan.com', path: '/mdm/dev/queryApplicationByConditionV7', action: 'forbidden' },

  // Fixed strategy/site answers used during bootstrap.
  { toggle: 'teaManage', host: 'api.changyan.com', path: '/mdm/teaManage/getTeaManageData', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'teaManage' },
  { toggle: 'userStrategy', host: 'api.changyan.com', path: '/mdm/getUserStrategyListV4', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'userStrategy' },
  { toggle: 'devStrategy', host: 'api.changyan.com', path: '/mdm/getDevStrategyListV4', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'devStrategy' },
  { toggle: 'wobSite', host: 'api.changyan.com', path: '/mdm/site/getLatestWOBSiteListV6', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'wobSite' },
  { toggle: 'appSite', host: 'api.changyan.com', path: '/mdm/site/getAppSiteV1', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'appSite' },

  { toggle: 'dcpUpload', host: 'dcp.changyan.com', path: '/dcp-upload/upload', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: BIGDATA_OK },
];

const MOCK_TOGGLES = ROUTES.map(route => route.toggle);

const DEFAULT_MOCKS = Object.fromEntries(MOCK_TOGGLES.map(name => [name, true]));

let mockBodies = null;

function loadMockBodies() {
  if (mockBodies === null) {
    mockBodies = require('./mock.data');
  }
  return mockBodies;
}

/** Body of a route backed by mock/<name>.json; throws when the generated module is stale. */
function mockBody(name) {
  const bodies = loadMockBodies();
  const body = bodies[name];
  if (typeof body !== 'string') {
    throw new Error(`mock.data.js has no body for mock "${name}"`);
  }
  return body;
}

function matchRoute(hostname, pathname, mocks = DEFAULT_MOCKS) {
  const host = hostname.toLowerCase();
  for (const route of ROUTES) {
    if (route.host !== host || route.path !== pathname) {
      continue;
    }
    if (mocks[route.toggle] === false) {
      return null;
    }
    return route;
  }
  return null;
}

module.exports = {
  BIGDATA_OK,
  DEFAULT_MOCKS,
  JSON_CONTENT_TYPE,
  LEGACY_JSON_CONTENT_TYPE,
  MDM_OK,
  MOCK_TOGGLES,
  ROUTES,
  matchRoute,
  mockBody,
};
