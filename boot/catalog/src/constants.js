'use strict';

// Fixed for every deployment and therefore compiled in instead of configured:
// the tekit package and the metadata of its catalog entry.

const SELF_PACKAGE = 'app.tekit';
const SELF_APP = { appId: 1922656, name: 'tekit', rating: 5 };

module.exports = { SELF_APP, SELF_PACKAGE };
