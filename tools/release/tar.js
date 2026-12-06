'use strict';

const path = require('node:path');
const { spawnSync } = require('node:child_process');

// The APK stores its native libraries and dex uncompressed, so the archive's zstd level decides
// most of the release size: level 19 keeps each asset under Gitee's 100 MB attachment limit.
const ZSTD_LEVEL = 19;

// On Windows a Git Bash PATH puts GNU tar first, which delegates --zstd to a zstd binary that Git
// does not ship. The system bsdtar compresses zstd itself, so Windows always uses it.
const [tar, compressArgs] = process.platform === 'win32'
    ? [
        path.join(process.env.SystemRoot ?? 'C:\\Windows', 'System32', 'tar.exe'),
        ['--zstd', '--options', `zstd:compression-level=${ZSTD_LEVEL},zstd:threads=0`],
    ]
    : ['tar', [`--use-compress-program=zstd -${ZSTD_LEVEL} -T0`]];

/** Writes `<dir>/<entry>` into the zstd-compressed tarball `archive`. */
function createTarZst(archive, dir, entry) {
    const result = spawnSync(tar, [...compressArgs, '-cf', archive, '-C', dir, entry], { stdio: 'inherit' });
    if (result.error) throw result.error;
    if (result.status !== 0) throw new Error(`${tar} exited with ${result.status}`);
}

module.exports = { createTarZst };
