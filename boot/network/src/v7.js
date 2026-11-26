'use strict';

// Recording of the queryApplicationByConditionV7 form body. The boot network
// always answers the endpoint with 403; the recorded body is what the App's
// network module later reads to refresh the application list.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

/** `data/network/v7` next to the config file's data root. */
function v7Directory(configPath) {
    return path.resolve(path.dirname(configPath), '..', 'network', 'v7');
}

/** Writes one `<timestamp>-<random>.form` file and returns its path. */
function recordV7Form(directory, body) {
    fs.mkdirSync(directory, { recursive: true });
    const file = path.join(directory, `${Date.now()}-${crypto.randomBytes(4).toString('hex')}.form`);
    fs.writeFileSync(file, body);
    return file;
}

module.exports = { recordV7Form, v7Directory };
