'use strict';

// Everything here is fixed for every deployment and therefore compiled in
// instead of configured: the tekit package, the MDM download prefix, the MDM
// VPN packages, the MITM certificate. `cert.data.js` is generated at build
// time from the local PEM and is not committed.

const SELF_PACKAGE = 'app.tekit';
const SELF_APP = { appId: 1922656, name: 'tekit', rating: 5 };
const DOWNLOAD = { scheme: 'https', host: 'api.changyan.com', pathPrefix: '/tekit/apk/' };
const VPN_PACKAGES = ['com.iflytek.mdmstore', 'com.iflytek.mdmservice'];
const MITM_HOST_PATTERN = '*.changyan.com';
const SELF_APP_SERVER = 'http://127.0.0.1:18080';

let CERT_PEM;
try {
    CERT_PEM = require('./cert.data');
} catch (error) {
    throw new Error(
        `cannot load src/cert.data.js: ${error.message} (it is generated at build time and is not committed)`,
    );
}
if (typeof CERT_PEM !== 'string' || !CERT_PEM.includes('-----BEGIN CERTIFICATE-----')) {
    throw new Error('invalid src/cert.data.js: expected a PEM certificate string');
}

const MITM = { certs: [{ hostPattern: MITM_HOST_PATTERN, pem: CERT_PEM }] };

/** The eng-local APK URL written into the MDM database during bootstrap. */
function selfAppDownloadUrl(md5) {
    return `${SELF_APP_SERVER}/${md5}.apk`;
}

module.exports = { CERT_PEM, DOWNLOAD, MITM, SELF_APP, SELF_PACKAGE, VPN_PACKAGES, selfAppDownloadUrl };
