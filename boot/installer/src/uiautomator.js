'use strict';

const fs = require('node:fs');
const path = require('node:path');

const REMOTE_JAR = '/data/local/tmp/tekit/ui.jar';
const UI_COMMAND_CLASS = 'app.tekit.bootstrap.BootstrapUi';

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
    throw new Error('找不到 uiautomator helper；先运行 node boot/installer/scripts/build-uiautomator.js');
}

function shellQuote(value) {
    return `'${value.replace(/'/g, "'\\''")}'`;
}

/** Opens the engineer mode activity and runs the pushed helper with `commandText`. */
async function runBootstrap(adb, activity, commandText, log) {
    log(`启动工程模式 ${activity}`);
    const started = await adb.run(['shell', 'am', 'start', '-W', '-n', activity]);
    if (started.code !== 0) {
        throw new Error(`无法打开工程模式 ${activity}（exit ${started.code}）: ${(started.stderr || started.stdout).trim()}`);
    }

    const command =
        `uiautomator runtest ${REMOTE_JAR} ` +
        `-c ${UI_COMMAND_CLASS} ` +
        `-e command ${shellQuote(commandText)}`;
    log('在设备内写入短启动命令并回读校验');
    const result = await adb.shell(command, { timeoutMs: 120_000 });
    const output = `${result.stdout || ''}\n${result.stderr || ''}`.trim();
    for (const line of output.split(/\r?\n/).filter((value) => value !== '')) {
        log(`uiautomator: ${line}`);
    }
    const failed = result.code !== 0 ||
        /FAILURES!!!/.test(output) ||
        !/OK \(\d+ test/.test(output);
    if (failed) {
        throw new Error(`engineering-mode uiautomator failed (exit ${result.code}): ${output.slice(-1200)}`);
    }
    log('工程模式已执行 START，helper 已按 Home');
}

module.exports = { REMOTE_JAR, UI_COMMAND_CLASS, helperJar, runBootstrap };
