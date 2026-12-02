'use strict';

const path = require('node:path');
const { spawnSync } = require('node:child_process');

// On Windows a Git Bash PATH puts GNU tar first, which delegates --zstd to a zstd binary that Git
// does not ship. The system bsdtar compresses zstd itself, so Windows always uses it.
const tar = process.platform === 'win32'
    ? path.join(process.env.SystemRoot ?? 'C:\Windows', 'System32', 'tar.exe')
    : 'tar';

/** Writes `<dir>/<entry>` into the zstd-compressed tarball `archive`. */
function createTarZst(archive, dir, entry) {
    const result = spawnSync(tar, ['--zstd', '-cf', archive, '-C', dir, entry], { stdio: 'inherit' });
    if (result.error) throw result.error;
    if (result.status !== 0) throw new Error(`${tar} exited with ${result.status}`);
}

module.exports = { createTarZst };
