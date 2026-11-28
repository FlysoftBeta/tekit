'use strict';

// Everything here is fixed for every deployment and therefore compiled in
// instead of configured: the tekit package and the
// MDM VPN packages.

const SELF_PACKAGE = 'app.tekit';
const SELF_APP = { appId: 1922656, name: 'tekit', rating: 5 };
const VPN_PACKAGES = ['com.iflytek.mdmstore', 'com.iflytek.mdmservice'];
const SELF_APP_SERVER = 'http://127.0.0.1:18080';

/** The eng-local APK URL written into the MDM database during bootstrap. */
function selfAppDownloadUrl(md5) {
    return `${SELF_APP_SERVER}/${md5}.apk`;
}

module.exports = { SELF_APP, SELF_PACKAGE, VPN_PACKAGES, selfAppDownloadUrl };
