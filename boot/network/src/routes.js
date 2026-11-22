'use strict';

// Routes for the OEM MDM cloud API. They are built in and answer the same way
// as the App's BuiltinMitm routes: matching is case-insensitive host + exact
// path, first match wins; a request that does not match is forwarded upstream.

const JSON_CONTENT_TYPE = 'application/json; charset=utf-8';
const MDM_OK = '{"message":"","class":"com.iflytek.edu.mdm.model.ResultModel","status":"200"}';
const BIGDATA_OK = '{"code":200,"message":"","data":""}';

const ROUTES = [
  { host: 'api.changyan.com', path: '/mdm/sendMessageV3', action: 'mock', body: MDM_OK },
  { host: 'api.changyan.com', path: '/mdm/checkCodeV3', action: 'mock', body: MDM_OK },
  { host: 'api.changyan.com', path: '/mdm/dev/insertViolationRecord', action: 'mock', body: MDM_OK },
  { host: 'api.changyan.com', path: '/mdm/uploadViolationV4', action: 'mock', body: MDM_OK },
  { host: 'api.changyan.com', path: '/mdm/dev/queryApplicationByConditionV7', action: 'reject' },
  { host: 'dcp.changyan.com', path: '/dcp-upload/upload', action: 'mock', body: BIGDATA_OK },
];

function matchRoute(hostname, pathname) {
  const host = hostname.toLowerCase();
  for (const route of ROUTES) {
    if (route.host === host && route.path === pathname) {
      return route;
    }
  }
  return null;
}

module.exports = { JSON_CONTENT_TYPE, MDM_OK, BIGDATA_OK, matchRoute };
