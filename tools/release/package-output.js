'use strict';

const fs = require('node:fs');
const path = require('node:path');

function releaseEntry(entry) {
    return entry.name === 'SHA256SUMS' || entry.name === 'volumes' ||
        (entry.isFile() && /^tekit.*\.(?:zip|apk|tar\.zst|tar\.zst\.\d+)$/.test(entry.name));
}

function isDirectoryOrMissing(directory) {
    try {
        return fs.lstatSync(directory).isDirectory();
    } catch (error) {
        if (error.code === 'ENOENT') return true;
        throw error;
    }
}

function removeOutputDirectory(parent, directory) {
    if (path.dirname(path.resolve(directory)) !== parent || !isDirectoryOrMissing(directory)) {
        throw new Error(`invalid release output directory: ${directory}`);
    }
    fs.rmSync(directory, { recursive: true, force: true, maxRetries: 3, retryDelay: 100 });
}

/** A newly written archive can be held briefly by a Windows file scanner. */
function moveOutputDirectory(parent, source, destination) {
    if ([source, destination].some((directory) => path.dirname(path.resolve(directory)) !== parent)) {
        throw new Error(`release directory move must remain in ${parent}`);
    }
    const pause = new Int32Array(new SharedArrayBuffer(4));
    for (let attempt = 0; ; attempt += 1) {
        try {
            fs.renameSync(source, destination);
            return;
        } catch (error) {
            if (attempt === 20 || !['EPERM', 'EBUSY', 'EACCES'].includes(error.code)) throw error;
            Atomics.wait(pause, 0, 0, 200);
        }
    }
}

function acquireReleaseLock(lockPath) {
    let lock;
    try {
        lock = fs.openSync(lockPath, 'wx');
    } catch (error) {
        if (error.code !== 'EEXIST') throw error;
        throw new Error(`release work is locked at ${lockPath}`, { cause: error });
    }
    const release = () => {
        fs.closeSync(lock);
        fs.unlinkSync(lockPath);
    };
    try {
        fs.writeFileSync(lock, `${process.pid}\n`);
        return release;
    } catch (error) {
        release();
        throw error;
    }
}

/** Publishes one verified output set, with its previous set available for rollback. */
function buildPackageOutput(outDir, prepare, sharedLockPath) {
    const outputName = path.basename(path.resolve(outDir));
    fs.mkdirSync(path.dirname(outDir), { recursive: true });
    const parent = fs.realpathSync(path.dirname(outDir));
    const output = path.join(parent, outputName);
    const backup = path.join(parent, `${outputName}.previous`);
    const release = acquireReleaseLock(sharedLockPath ?? path.join(parent, `${outputName}.package-lock`));
    let candidate;
    try {
        for (const target of [output, backup]) {
            if (!isDirectoryOrMissing(target)) throw new Error(`invalid release output directory: ${target}`);
        }
        if (fs.existsSync(backup)) {
            if (fs.existsSync(output)) removeOutputDirectory(parent, backup);
            else moveOutputDirectory(parent, backup, output);
        }

        candidate = fs.mkdtempSync(path.join(parent, `.${outputName}-candidate-`));
        const result = prepare(candidate);
        if (fs.existsSync(output)) {
            for (const entry of fs.readdirSync(output, { withFileTypes: true })) {
                if (!releaseEntry(entry)) {
                    fs.cpSync(path.join(output, entry.name), path.join(candidate, entry.name), {
                        recursive: true, verbatimSymlinks: true, force: false, errorOnExist: true,
                    });
                }
            }
            moveOutputDirectory(parent, output, backup);
        }

        try {
            moveOutputDirectory(parent, candidate, output);
        } catch (error) {
            if (fs.existsSync(backup)) {
                try {
                    moveOutputDirectory(parent, backup, output);
                } catch (restoreError) {
                    throw new AggregateError([error, restoreError], `the previous package is at ${backup}`);
                }
            }
            throw error;
        }

        candidate = undefined;
        removeOutputDirectory(parent, backup);
        return result;
    } finally {
        try {
            if (candidate !== undefined) removeOutputDirectory(parent, candidate);
        } finally {
            release();
        }
    }
}

module.exports = { acquireReleaseLock, buildPackageOutput };
