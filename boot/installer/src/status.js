'use strict';

const { shellQuote } = require('./adb');

const STATUS_PATH = '/data/local/tmp/tekit/state/state.json';
const DEFAULT_POLL_INTERVAL_MS = 1_000;

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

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
 * `onStatus` may be async; it is awaited before the next poll. Returns the last
 * observed status, or null when it never appeared.
 */
async function waitForPhase(adb, {
    accept = () => true,
    onStatus = () => {},
    timeoutMs,
    pollIntervalMs = DEFAULT_POLL_INTERVAL_MS,
}) {
    const deadline = Date.now() + timeoutMs;
    let last = null;
    while (Date.now() < deadline) {
        const status = await readStatus(adb);
        if (status !== null && (last === null || status.phase !== last.phase || status.detail !== last.detail)) {
            last = status;
            await onStatus(status);
            if (accept(status)) {
                return status;
            }
        }
        if (Date.now() >= deadline) {
            break;
        }
        await delay(pollIntervalMs);
    }
    return last;
}

module.exports = { STATUS_PATH, readStatus, waitForPhase };
