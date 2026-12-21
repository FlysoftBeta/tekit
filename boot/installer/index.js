#!/usr/bin/env node
'use strict';

// Host-side entry point of the boot installer. Parses --config, handles SIGINT and prints the result.

const { DEFAULT_CONFIG_PATH, ConfigError, loadConfig } = require('./config');
const {
    APP_PACKAGE,
    InstallerError,
    formatFailureReport,
    runInstaller,
} = require('./pipeline');

const USAGE = `Usage: node boot/installer/index.js [options]

Unlock Main User and authorize this host over ADB. The installer pushes the App APK and any
optional appConfig. Bootstrap creates a managed profile when Android permits it, or verifies
an existing unlocked tekit-managed profile. It checks the Primary page's readiness and reports
optional daemon assistance separately. The installer checks the reported APK digest against the
local file. Existing profiles are never pruned.

Options:
  --config <path>   Installer config. Default: boot/config/installer.json.
  --help, -h        Show this help and exit.

Config fields:
  "apk"             Optional APK path. Default: <package root>/update/tekit.apk.
  "serial"          Optional adb serial; required when more than one device is online.
  "installCompanion" Optional boolean. Defaults to true. Set to false to skip automatic
                    Companion setup on first install. Reinstalling preserves the saved choice.
  "appConfig"       Optional opaque JSON value passed to the App unchanged; the device helper
                    starts app.tekit/.SettingsActivity as the managed Primary and hands it the
                    value.
  "timeouts"        Optional { deviceSec, unlockSec, pushSec, bootstrapSec, daemonSec }.

Exit status 0 indicates verified Primary deployment. Required phase failures return 1 with the
failed phase, error, helper output and a filtered logcat tail. Ctrl+C stops the run when the host
can resume from any current ADB call, then attempts staging cleanup and exits 130. The Daemon
phase reports whether Primary observed a ready session for the deployed profile.`;

class UsageError extends Error {}

function parseArgs(argv) {
    const options = { config: DEFAULT_CONFIG_PATH, help: false };
    for (let index = 0; index < argv.length; index += 1) {
        const argument = argv[index];
        const separator = argument.indexOf('=');
        const name = separator >= 0 ? argument.slice(0, separator) : argument;
        const inlineValue = separator >= 0 ? argument.slice(separator + 1) : null;
        const value = () => {
            if (inlineValue !== null) {
                return inlineValue;
            }
            index += 1;
            if (index >= argv.length) {
                throw new UsageError(`${name} needs a value`);
            }
            return argv[index];
        };
        switch (name) {
            case '--help':
            case '-h':
                options.help = true;
                break;
            case '--config':
                options.config = value();
                break;
            default:
                throw new UsageError(`unknown option: ${argument}`);
        }
    }
    if (!options.help && options.config.trim() === '') {
        throw new UsageError('--config needs a non-empty path');
    }
    return options;
}

function printSuccess(run) {
    console.log('');
    console.log(`installer: Primary deployed on ${run.serial}`);
    console.log(`  ${APP_PACKAGE} ${run.productVersion} (versionCode ${run.versionCode})`);
    if (Number.isSafeInteger(run.profileUserId) && run.profileUserId > 0) {
        console.log(`  managed profile user ${run.profileUserId}`);
    }
    if (run.daemonAssist === 'session-ready') {
        console.log('  Primary observed a ready Daemon session');
    } else {
        console.log(`  daemon assistance ${run.daemonAssist}; daemon session status unknown`);
    }
}

function printFailure(error) {
    console.error('');
    console.error(formatFailureReport(error.run));
}

async function main(argv, signal) {
    let options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        console.error(`installer: ${error instanceof Error ? error.message : String(error)}`);
        console.error('');
        console.error(USAGE);
        return 1;
    }
    if (options.help) {
        console.log(USAGE);
        return 0;
    }
    let config;
    try {
        config = loadConfig(options.config);
    } catch (error) {
        if (error instanceof ConfigError) {
            console.error(`installer: ${error.message}`);
            return 1;
        }
        throw error;
    }
    try {
        const run = await runInstaller({ config, signal });
        printSuccess(run);
        return 0;
    } catch (error) {
        if (error instanceof InstallerError) {
            printFailure(error);
            return error.run.interrupted ? 130 : 1;
        }
        console.error(error instanceof Error ? error.stack ?? error.message : String(error));
        return 1;
    }
}

if (require.main === module) {
    const controller = new AbortController();
    const interrupt = () => controller.abort();
    process.on('SIGINT', interrupt);
    main(process.argv.slice(2), controller.signal).then((code) => {
        process.exitCode = code;
    }).finally(() => process.removeListener('SIGINT', interrupt));
}

module.exports = {
    main,
    parseArgs,
    printFailure,
    printSuccess,
};
