'use strict';

const fs = require('node:fs');
const path = require('node:path');

const REMOTE_JAR = '/data/local/tmp/tekit-uiautomator.jar';

/** Locate the helper both from src/ during development and next to the bundled installer. */
function helperJar() {
    const candidates = [
        path.join(__dirname, 'tekit-uiautomator.jar'),
        path.join(__dirname, '..', 'uiautomator', 'out', 'tekit-uiautomator.jar'),
        path.join(__dirname, '..', '..', 'uiautomator', 'out', 'tekit-uiautomator.jar'),
    ];
    for (const candidate of candidates) {
        if (fs.existsSync(candidate)) return candidate;
    }
    throw new Error(`找不到 uiautomator helper；先运行 node boot/installer/scripts/build-uiautomator.js`);
}

function shellQuote(value) {
    return `'${value.replace(/'/g, "'\\''")}'`;
}

async function runBootstrap(adb, activity, scriptPath, log) {
    log(`启动工程模式 ${activity}`);
    const started = await adb.run(['shell', 'am', 'start', '-W', '-n', activity]);
    if (started.code !== 0) {
        throw new Error(`无法打开工程模式 ${activity}（exit ${started.code}）: ${(started.stderr || started.stdout).trim()}`);
    }

    const jar = helperJar();
    log(`推送 uiautomator helper ${path.basename(jar)}`);
    await adb.push(jar, REMOTE_JAR);

    const command =
        `uiautomator runtest ${REMOTE_JAR} ` +
        `-c app.tekit.bootstrap.BootstrapUi ` +
        `-e script ${shellQuote(scriptPath)}`;
    log('在设备内执行 setText / START');
    const result = await adb.shell(command, { timeoutMs: 120_000 });
    const output = `${result.stdout || ''}\n${result.stderr || ''}`.trim();
    for (const line of output.split(/\r?\n/).filter((value) => value !== '')) {
        log(`uiautomator: ${line}`);
    }
    const failed = result.code !== 0 ||
        /FAILURES!!!|INSTRUMENTATION_STATUS_CODE:\s*-[1-9]/.test(output) ||
        (!/OK \(\d+ test/.test(output) && !/INSTRUMENTATION_STATUS_CODE:\s*0/.test(output));
    if (failed) {
        throw new Error(`engineering-mode uiautomator failed (exit ${result.code}): ${output.slice(-1200)}`);
    }
    log(`工程模式已执行 START，helper 已按 Home`);
}

module.exports = { helperJar, runBootstrap };
