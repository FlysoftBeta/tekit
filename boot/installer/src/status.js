'use strict';

const { shellQuote } = require('./adb');

const STATUS_PATH = '/data/local/tmp/tekit-bootstrap-status.json';

async function readStatus(adb) {
    const result = await adb.shell(`cat ${shellQuote(STATUS_PATH)} 2>/dev/null`);
    if (result.code !== 0 || result.stdout.trim() === '') {
        return null;
    }
    try {
        const status = JSON.parse(result.stdout);
        if (typeof status.phase !== 'string') {
            return null;
        }
        return status;
    } catch {
        // The file can be observed between the rename and a reader; retry next poll.
        return null;
    }
}

/**
 * Poll the status file until `accept` returns true or the deadline passes.
 * Returns the last observed status, or null when it never appeared.
 */
async function waitForPhase(adb, { accept, onStatus, timeoutMs }) {
    const deadline = Date.now() + timeoutMs;
    let last = null;
    while (Date.now() < deadline) {
        const status = await readStatus(adb);
        if (status !== null) {
            if (last === null || status.phase !== last.phase || status.detail !== last.detail) {
                onStatus(status);
                last = status;
            }
            if (accept(status)) {
                return status;
            }
        }
        await new Promise((resolve) => setTimeout(resolve, 1_000));
    }
    return last;
}

module.exports = { readStatus, waitForPhase };
