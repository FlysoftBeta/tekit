'use strict';

// Routes for the OEM MDM cloud API. They answer the same way as the App's
// built-in MITM routes: matching is case-insensitive host + exact path, first
// match wins, and a request that does not match is forwarded upstream.
//
// Every route is switched by config `mocks.<toggle>`, named like the App route
// for the same interface. A disabled toggle does not match, so the request goes
// upstream like any other unknown request.
//
// The five strategy/site bodies are embedded by boot/scripts/build-mocks.js
// in ./mock.data.js. A packaged release therefore needs no mock directory.

const JSON_CONTENT_TYPE = 'application/json;charset=utf-8';
const LEGACY_JSON_CONTENT_TYPE = 'application/json; charset=utf-8';
const MDM_OK = '{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}';
const BIGDATA_OK = '{"code":200,"message":"","data":""}';
const CSMP_OK = '{"code":0,"message":"success","traceId":"TRACE_ID","data":""}';
const METRIC_REPORT_OK = '{"code":200,"msg":"success","data":"{\\"batchResult\\":\\"OK\\",\\"groups\\":[]}"}';

const ROUTES = [
  // Legacy empty-success answers of the MDM client.
  { toggle: 'sendMessage', host: 'api.changyan.com', path: '/mdm/sendMessageV3', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: MDM_OK },
  { toggle: 'checkCode', host: 'api.changyan.com', path: '/mdm/checkCodeV3', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: MDM_OK },
  { toggle: 'insertViolationRecord', host: 'api.changyan.com', path: '/mdm/dev/insertViolationRecord', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: MDM_OK },
  { toggle: 'uploadViolation', host: 'api.changyan.com', path: '/mdm/uploadViolationV4', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: MDM_OK },
  { toggle: 'metricReport', host: 'api.changyan.com', path: '/tablet/v2/device/metricReport', action: 'mock', contentType: JSON_CONTENT_TYPE, body: METRIC_REPORT_OK },
  { toggle: 'queryApplication', host: 'api.changyan.com', path: '/mdm/dev/queryApplicationByConditionV7', action: 'forbidden' },

  // Rewrites the origin answer to force message login.
  { toggle: 'loginWay', host: 'api.changyan.com', path: '/mdm/loginWayV3', action: 'rewrite', rewrite: 'loginWay' },

  // Fixed strategy/site answers used during bootstrap.
  { toggle: 'teaManage', host: 'api.changyan.com', path: '/mdm/teaManage/getTeaManageData', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'teamanage' },
  { toggle: 'userStrategy', host: 'api.changyan.com', path: '/mdm/getUserStrategyListV4', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'user' },
  { toggle: 'devStrategy', host: 'api.changyan.com', path: '/mdm/getDevStrategyListV4', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'dev' },
  { toggle: 'wobSite', host: 'api.changyan.com', path: '/mdm/site/getLatestWOBSiteListV6', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'wob' },
  { toggle: 'appSite', host: 'api.changyan.com', path: '/mdm/site/getAppSiteV1', action: 'mock', contentType: JSON_CONTENT_TYPE, mock: 'appsite' },

  { toggle: 'dcpUpload', host: 'dcp.changyan.com', path: '/dcp-upload/upload', action: 'mock', contentType: LEGACY_JSON_CONTENT_TYPE, body: BIGDATA_OK },

  { toggle: 'csmpUpload', host: 'csmp.changyan.cn', path: '/admin/v3/log/upload', action: 'mock', contentType: JSON_CONTENT_TYPE, body: CSMP_OK },
];

const MOCK_TOGGLES = ROUTES.map(route => route.toggle);
const DEFAULT_MOCKS = Object.freeze(Object.fromEntries(MOCK_TOGGLES.map(name => [name, true])));

let mockBodies = null;

function loadMockBodies() {
  if (mockBodies === null) {
    try {
      mockBodies = require('./mock.data');
    } catch (err) {
      throw new Error(
        'mock.data.js is missing; run `node boot/scripts/build-mocks.js` '
        + `before starting the rewriter (${err.message})`,
      );
    }
  }
  return mockBodies;
}

/** Body of a route backed by an embedded mock/*.json body. */
function mockBody(name) {
  const bodies = loadMockBodies();
  const body = bodies[name];
  if (typeof body !== 'string') {
    throw new Error(
      `mock.data.js has no body for mock "${name}"; run node boot/scripts/build-mocks.js`,
    );
  }
  return body;
}

function matchRoute(hostname, pathname, mocks = DEFAULT_MOCKS) {
  if (typeof hostname !== 'string' || typeof pathname !== 'string') {
    return null;
  }
  const host = hostname.toLowerCase();
  for (const route of ROUTES) {
    if (route.host !== host || route.path !== pathname) {
      continue;
    }
    return mocks[route.toggle] === false ? null : route;
  }
  return null;
}

module.exports = {
  BIGDATA_OK,
  CSMP_OK,
  DEFAULT_MOCKS,
  JSON_CONTENT_TYPE,
  LEGACY_JSON_CONTENT_TYPE,
  MDM_OK,
  METRIC_REPORT_OK,
  MOCK_TOGGLES,
  ROUTES,
  matchRoute,
  mockBody,
};
