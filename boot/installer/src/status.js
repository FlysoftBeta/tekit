'use strict';

// Polling of state/deploy.json. The file is rewritten atomically (temp + rename)
// by every process, so a missing or unparsable read only means "try again next
// poll"; only a well-formed record with a known phase is acted on. The record
// of an earlier installer run stays in place until tekadbd adopts this run's seed,
// so a record is this run's only when it carries this run's deployId.

const { shellQuote } = require('./adb');

const DEPLOY_PATH = '/data/local/tmp/tekit/state/deploy.json';
const DEFAULT_POLL_INTERVAL_MS = 1_000;

const PHASE_STARTING = 'starting';
const PHASE_COMPLETE = 'complete';
const PHASE_FAILED = 'failed';

/** Phases the installer keeps waiting on; tekadbd/tekboot own the transitions. */
const RUNNING_PHASES = new Set([
    PHASE_STARTING,
    'launching',
    'booting',
    'network_checked',
    'mdm_written',
    'installing',
    'app_installed',
]);

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

/** Extracts the status of one deploy record; null when the record is unusable. */
function parseDeployStatus(text) {
    let record;
    try {
        record = JSON.parse(text);
    } catch {
        return null;
    }
    if (record === null || typeof record !== 'object' || Array.isArray(record)) {
        return null;
    }
    const status = record.status;
    if (status === null || typeof status !== 'object' || Array.isArray(status)) {
        return null;
    }
    if (typeof status.phase !== 'string' || status.phase === '') {
        return null;
    }
    if (typeof record.deployId !== 'string' || record.deployId === '') {
        return null;
    }
    return {
        deployId: record.deployId,
        phase: status.phase,
        detail: typeof status.detail === 'string' ? status.detail : null,
        updatedAt: typeof status.updatedAt === 'number' ? status.updatedAt : null,
    };
}

/** The status of the record of run `deployId`; null while another run's record (or none) is in place. */
async function readDeployStatus(adb, deployId) {
    const result = await adb.shell(`cat ${shellQuote(DEPLOY_PATH)} 2>/dev/null`);
    if (result.code !== 0) {
        return null;
    }
    const text = result.stdout.trim();
    if (text === '') {
        return null;
    }
    const status = parseDeployStatus(text);
    return status !== null && status.deployId === deployId ? status : null;
}

function describe(status) {
    return `${status.phase}${status.detail ? `：${status.detail}` : ''}`;
}

/**
 * Polls state/deploy.json for run `deployId` until the deployment is complete, failed or the
 * deadline passes. Every status change is reported to `onStatus` (which may be
 * async) before it is acted on; `onPoll`, when given, runs on every iteration
 * with the last known status and may abort the wait by throwing.
 */
async function waitForDeployStatus(adb, {
    deployId,
    timeoutMs,
    pollIntervalMs = DEFAULT_POLL_INTERVAL_MS,
    onStatus = () => {},
    onPoll = null,
}) {
    if (!Number.isFinite(timeoutMs) || timeoutMs <= 0) {
        throw new Error('waitForDeployStatus 需要正的 timeoutMs');
    }
    const deadline = Date.now() + timeoutMs;
    let last = null;
    for (;;) {
        const status = await readDeployStatus(adb, deployId);
        if (status !== null &&
            (last === null || status.phase !== last.phase || status.detail !== last.detail)) {
            last = status;
            await onStatus(status);
            if (status.phase === PHASE_COMPLETE) {
                return status;
            }
            if (status.phase === PHASE_FAILED) {
                throw new Error(`部署失败：${status.detail ?? '没有细节'}`);
            }
            if (!RUNNING_PHASES.has(status.phase)) {
                throw new Error(`未知部署阶段 ${describe(status)}`);
            }
        }
        if (onPoll !== null) {
            await onPoll(last);
        }
        if (Date.now() >= deadline) {
            break;
        }
        await delay(pollIntervalMs);
    }
    if (last === null) {
        throw new Error(`等待部署状态超时（${Math.round(timeoutMs / 1000)} 秒），始终没有读到本次部署（${deployId}）的 ${DEPLOY_PATH}`);
    }
    throw new Error(
        `等待部署状态超时（${Math.round(timeoutMs / 1000)} 秒），最后状态 ${describe(last)}`,
    );
}

module.exports = {
    DEFAULT_POLL_INTERVAL_MS,
    DEPLOY_PATH,
    PHASE_COMPLETE,
    PHASE_FAILED,
    PHASE_STARTING,
    RUNNING_PHASES,
    parseDeployStatus,
    readDeployStatus,
    waitForDeployStatus,
};
