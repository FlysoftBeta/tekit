'use strict';

// Device-side snapshot of a failed or stalled deployment: the deploy record, the daemon processes
// and the matching logcat lines. The installer appends it to the error it prints, so a failure can
// be read without a separate logcat session.

const { shellQuote } = require('./adb');

const DEPLOY_PATH = '/data/local/tmp/tekit/state/deploy.json';
const DEPLOY_SEED_PATH = '/data/local/tmp/tekit/state/deploy-seed.json';
const PROCESS_PATTERN = /(teksystemd|tekrootd|tekadbd|cmd_services)/;
const LOG_PATTERN = /(teksystemd|tekrootd|tekadbd|cmd_services|cmd_skt)/;
const MAX_LOG_LINES = 40;
const MAX_CHARS = 4000;

async function readText(adb, command) {
    const result = await adb.shell(command, { timeoutMs: 20_000 });
    return result.code === 0 ? result.stdout.trim() : '';
}

async function readProcesses(adb) {
    const text = await readText(adb, 'ps -A -o USER,PID,PPID,NAME');
    return text
        .split(/\r?\n/)
        .filter((line) => PROCESS_PATTERN.test(line))
        .join('\n');
}

async function readLogcat(adb) {
    const text = await readText(adb, 'logcat -d -v threadtime -t 1500');
    return text
        .split(/\r?\n/)
        .filter((line) => LOG_PATTERN.test(line))
        .slice(-MAX_LOG_LINES)
        .join('\n');
}

/** True while the bootstrap helper runs; unknown answers count as running so a probe never aborts a deployment. */
async function isTekadbdRunning(adb) {
    const text = await readText(adb, 'ps -A -o NAME');
    const names = text
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter((line) => line !== '');
    if (names.length <= 1) {
        return true;
    }
    return names.includes('tekadbd');
}

/**
 * Multi-line snapshot for an error message; empty sections are omitted. A section that could not be
 * read says why instead of disappearing.
 */
async function collectDiagnostics(adb) {
    const unreadable = (error) => `（读取失败：${error instanceof Error ? error.message : String(error)}）`;
    const [record, seed, processes, logcat] = await Promise.all([
        readText(adb, `cat ${shellQuote(DEPLOY_PATH)} 2>/dev/null`).catch(unreadable),
        readText(adb, `cat ${shellQuote(DEPLOY_SEED_PATH)} 2>/dev/null`).catch(unreadable),
        readProcesses(adb).catch(unreadable),
        readLogcat(adb).catch(unreadable),
    ]);
    const sections = [];
    if (record !== '') {
        sections.push(`deploy.json: ${record}`);
    }
    if (seed !== '') {
        sections.push(`deploy-seed.json（tekadbd 尚未采纳）: ${seed}`);
    }
    if (processes !== '') {
        sections.push(`进程:\n${processes}`);
    }
    if (logcat !== '') {
        sections.push(`相关日志:\n${logcat}`);
    }
    const snapshot = sections.join('\n');
    return snapshot.length <= MAX_CHARS ? snapshot : snapshot.slice(-MAX_CHARS);
}

module.exports = {
    DEPLOY_PATH,
    DEPLOY_SEED_PATH,
    collectDiagnostics,
    isTekadbdRunning,
};
