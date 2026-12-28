#!/usr/bin/env node
'use strict';

// Builds and packages the current App version, pushes the release branch and publishes the
// package to GitHub and Gitee. It never changes version numbers or creates commits. Credentials
// stay in the gh and gitee credential stores; this script reads no token files.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const projectRoot = path.join(__dirname, '..', '..');
const appBuildFile = path.join(projectRoot, 'app', 'build.gradle.kts');
const metadataFile = path.join(
    projectRoot, 'app', 'build', 'outputs', 'apk', 'release', 'output-metadata.json');
const releaseOutDir = path.join(projectRoot, 'develop', 'release', 'out');
const volumesDir = path.join(releaseOutDir, 'volumes');
const packageScript = path.join(__dirname, 'package.js');

const branch = 'v2';
const githubRepo = 'FlysoftBeta/tekit';
const giteeRepo = 'hi-flysoft/study';
const giteeApi = `https://gitee.com/api/v5/repos/${giteeRepo}`;
const giteeWebUrl = `https://gitee.com/${giteeRepo}/releases/tag`;

const usage = [
    'Usage: node tools/release/release.js [options]',
    '',
    'Builds and packages the version in app/build.gradle.kts, pushes the clean v2 branch, then',
    'publishes the archive to GitHub and the split volumes to Gitee. The command does not change',
    'version numbers or create commits.',
    '',
    'Options:',
    '  --skip-build   reuse the existing release APK; packaging and verification still run',
    '  --overwrite    replace the current version assets on both services',
    '  --dry-run      build and print the publication plan without changing git or either service',
    '  --help         show this message',
    '',
    'A release that already has all expected assets is kept as-is. A partial or different',
    'release for the current version stops the command unless --overwrite is given.',
    '',
].join('\n');

function fail(message) {
    throw new Error(message);
}

function parseOptions(argv) {
    const options = { skipBuild: false, overwrite: false, dryRun: false, help: false };
    for (const argument of argv) {
        if (argument === '--skip-build') {
            options.skipBuild = true;
        } else if (argument === '--overwrite') {
            options.overwrite = true;
        } else if (argument === '--dry-run') {
            options.dryRun = true;
        } else if (argument === '--help' || argument === '-h') {
            options.help = true;
        } else {
            fail(`unknown option: ${argument}\n\n${usage}`);
        }
    }
    return options;
}

function capture(executable, args, label) {
    const result = spawnSync(executable, args, {
        cwd: projectRoot,
        encoding: 'utf8',
        env: process.env,
        maxBuffer: 32 * 1024 * 1024,
    });
    if (result.error) {
        fail(`${label}: cannot run ${executable}: ${result.error.message}`);
    }
    return result;
}

function requireCommand(executable, args, label) {
    const result = capture(executable, args, label);
    if (result.status !== 0) {
        fail(`${label}: ${executable} ${args.join(' ')} exited with ${result.status}`);
    }
}

function git(args) {
    const result = capture('git', args, `git ${args[0]}`);
    if (result.status !== 0) {
        fail(`git ${args.join(' ')} failed: ${(result.stderr || result.stdout).trim()}`);
    }
    return result.stdout.trim();
}

function runInherited(executable, args, label) {
    const result = spawnSync(executable, args, {
        cwd: projectRoot,
        stdio: 'inherit',
        env: process.env,
    });
    if (result.error) {
        fail(`${label}: cannot run ${executable}: ${result.error.message}`);
    }
    if (result.status !== 0) {
        fail(`${label}: ${executable} exited with ${result.status}`);
    }
}

function sha256File(file) {
    return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
}

function redact(text, token) {
    return token ? String(text).split(token).join('[redacted]') : String(text);
}

function sleep(milliseconds) {
    return new Promise((resolve) => setTimeout(resolve, milliseconds));
}

function powershellExecutable() {
    const systemRoot = process.env.SystemRoot || 'C:\\Windows';
    const windowsPowerShell = path.join(
        systemRoot, 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe');
    if (fs.existsSync(windowsPowerShell)) {
        return windowsPowerShell;
    }
    const probe = spawnSync('pwsh', ['-NoProfile', '-NonInteractive', '-Command', 'exit 0'], {
        stdio: 'ignore',
    });
    if (!probe.error && probe.status === 0) {
        return 'pwsh';
    }
    fail('no PowerShell is available to run the gitee CLI');
}

const powershellArguments = ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command'];
let cachedGiteeToken = null;

function giteeToken() {
    if (cachedGiteeToken === null) {
        const result = capture(
            powershellExecutable(),
            [
                ...powershellArguments,
                "$ErrorActionPreference = 'Stop'; gitee auth token; exit $LASTEXITCODE",
            ],
            'gitee auth token',
        );
        if (result.status !== 0) {
            fail('Gitee CLI is not authenticated; run "gitee auth login" and retry');
        }
        const token = result.stdout.trim();
        if (token === '' || /\s/.test(token)) {
            fail('gitee auth token returned no usable token; run "gitee auth login" and retry');
        }
        cachedGiteeToken = token;
    }
    return cachedGiteeToken;
}

function curlRequest(method, url, label, token, extraArguments = []) {
    const args = [
        '-sS',
        '--connect-timeout', '20',
        '--max-time', '900',
        '-X', method,
        ...extraArguments,
        '-w', '%{http_code}',
        url,
    ];
    const result = spawnSync('curl.exe', args, {
        cwd: projectRoot,
        encoding: 'utf8',
        env: process.env,
        maxBuffer: 32 * 1024 * 1024,
    });
    if (result.error) {
        fail(`${label}: cannot run curl.exe: ${result.error.message}`);
    }
    if (result.status !== 0) {
        fail(`${label}: curl failed: ${redact((result.stderr || result.stdout || '').trim(), token)}`);
    }
    const output = result.stdout;
    const status = Number(output.slice(-3));
    if (!Number.isInteger(status) || status < 100 || status > 599) {
        fail(`${label}: curl returned no HTTP status`);
    }
    return { status, body: output.slice(0, -3) };
}

function giteeCall(method, endpoint, options = {}) {
    const token = giteeToken();
    const query = new URLSearchParams(options.query || {});
    if (options.queryToken !== false) {
        query.set('access_token', token);
    }
    const suffix = query.toString();
    const url = `${giteeApi}${endpoint}${suffix ? `?${suffix}` : ''}`;
    const extraArguments = typeof options.arguments === 'function'
        ? options.arguments(token)
        : (options.arguments || []);
    const label = options.label || `Gitee ${method} ${endpoint}`;
    const response = curlRequest(method, url, label, token, extraArguments);
    if (response.status < 200 || response.status >= 300) {
        let detail = response.body.trim();
        try {
            const parsed = JSON.parse(detail);
            detail = parsed.message || parsed.error || detail;
        } catch {
            // Keep the raw response when it is not JSON.
        }
        fail(
            `${label} failed with HTTP ${response.status}` +
                (detail ? `: ${redact(detail.slice(0, 500), token)}` : ''),
        );
    }
    return response.body;
}

function giteeJson(method, endpoint, options = {}) {
    const body = giteeCall(method, endpoint, options);
    if (body.trim() === '') {
        return null;
    }
    try {
        return JSON.parse(body);
    } catch {
        fail(`Gitee ${method} ${endpoint} returned invalid JSON`);
    }
}

function listGiteeReleases() {
    const releases = [];
    const seen = new Set();
    for (let page = 1; page <= 100; page += 1) {
        const batch = giteeJson('GET', '/releases', {
            query: { per_page: '100', page: String(page) },
            label: 'list Gitee releases',
        });
        if (!Array.isArray(batch)) {
            fail('Gitee releases response is not an array');
        }
        let added = 0;
        for (const release of batch) {
            if (!seen.has(release.id)) {
                seen.add(release.id);
                releases.push(release);
                added += 1;
            }
        }
        if (batch.length < 100 || added === 0) {
            return releases;
        }
    }
    fail('Gitee releases list did not end after 100 pages');
}

function listGiteeAttachments(releaseId) {
    const attachments = giteeJson('GET', `/releases/${releaseId}/attach_files`, {
        label: 'list Gitee release attachments',
    });
    if (!Array.isArray(attachments)) {
        fail('Gitee release attachments response is not an array');
    }
    return attachments;
}

function createGiteeRelease(tag, title, notes) {
    const environment = {
        ...process.env,
        TEKIT_RELEASE_TAG: tag,
        TEKIT_RELEASE_TITLE: title,
        TEKIT_RELEASE_NOTES: notes,
    };
    const script = [
        "$ErrorActionPreference = 'Stop'",
        "gitee release create -R 'hi-flysoft/study' --tag $env:TEKIT_RELEASE_TAG " +
            "--target 'master' -n $env:TEKIT_RELEASE_TITLE -b $env:TEKIT_RELEASE_NOTES",
        'exit $LASTEXITCODE',
    ].join('; ');
    const result = spawnSync(
        powershellExecutable(),
        [...powershellArguments, script],
        { cwd: projectRoot, stdio: 'inherit', env: environment },
    );
    if (result.error) {
        fail(`gitee release create: cannot run PowerShell: ${result.error.message}`);
    }
    if (result.status !== 0) {
        fail(`gitee release create exited with ${result.status}`);
    }
}

function ghJson(args, label) {
    const result = capture('gh', args, label);
    if (result.status !== 0) {
        fail(`${label} failed: ${(result.stderr || result.stdout).trim()}`);
    }
    try {
        return JSON.parse(result.stdout);
    } catch {
        fail(`${label} returned invalid JSON`);
    }
}

function getGithubRelease(tag) {
    const listed = ghJson(
        ['release', 'list', '-R', githubRepo, '--json', 'tagName', '--limit', '1000'],
        'list GitHub releases',
    );
    if (!Array.isArray(listed)) {
        fail('GitHub releases list is not an array');
    }
    if (!listed.some((release) => release.tagName === tag)) {
        return null;
    }
    return ghJson(
        ['release', 'view', tag, '-R', githubRepo, '--json', 'tagName,name,url,assets'],
        `view GitHub release ${tag}`,
    );
}

function compareAssets(actual, expected) {
    const problems = [];
    for (const wanted of expected) {
        const matches = actual.filter((asset) => asset.name === wanted.name);
        if (matches.length === 0) {
            problems.push(`missing ${wanted.name}`);
        } else if (matches.length > 1) {
            problems.push(`duplicate ${wanted.name}`);
        } else {
            const found = matches[0];
            if (Number(found.size) !== wanted.size) {
                problems.push(`${wanted.name}: size ${found.size}, expected ${wanted.size}`);
            }
            if (found.state !== undefined && found.state !== 'uploaded') {
                problems.push(`${wanted.name}: state ${found.state}`);
            }
        }
    }
    return problems;
}

function versionFromBuildFile() {
    const source = fs.readFileSync(appBuildFile, 'utf8');
    const nameMatch = /versionName\s*=\s*"([^"]+)"/.exec(source);
    const codeMatch = /versionCode\s*=\s*(\d+)/.exec(source);
    if (!nameMatch || !codeMatch) {
        fail('cannot read versionName and versionCode from app/build.gradle.kts');
    }
    const versionName = nameMatch[1];
    const versionCode = Number(codeMatch[1]);
    if (!Number.isInteger(versionCode) || /[\\/:*?"<>|]/.test(versionName)) {
        fail('the App version in app/build.gradle.kts is not a valid release version');
    }
    return { versionName, versionCode };
}

function versionFromBuildMetadata(version) {
    if (!fs.existsSync(metadataFile)) {
        fail(`missing ${metadataFile}; run without --skip-build or build the release APK first`);
    }
    const metadata = JSON.parse(fs.readFileSync(metadataFile, 'utf8'));
    const element = metadata.elements && metadata.elements[0];
    if (!element) {
        fail(`cannot read the release version from ${metadataFile}`);
    }
    if (
        element.versionName !== version.versionName ||
        Number(element.versionCode) !== version.versionCode
    ) {
        fail(
            `the built release is ${element.versionName} (${element.versionCode}), but ` +
                `app/build.gradle.kts is ${version.versionName} (${version.versionCode}); ` +
                'run without --skip-build',
        );
    }
}

function cleanWorktree(stage) {
    const changes = git(['status', '--porcelain']);
    if (changes !== '') {
        fail(`${stage} has uncommitted changes; commit or stash them before releasing:\n${changes}`);
    }
}

function checkBranchAndWorktree() {
    const current = git(['branch', '--show-current']);
    if (current !== branch) {
        fail(`releases are published from branch ${branch}; current branch is ${current || '(detached)'}`);
    }
    cleanWorktree('the worktree');
}

function remoteHead() {
    const output = git(['ls-remote', 'origin', `refs/heads/${branch}`]);
    if (output === '') {
        fail(`origin/${branch} does not exist`);
    }
    return output.split(/\s+/)[0];
}

function isAncestor(ancestor, descendant) {
    const result = capture('git', ['merge-base', '--is-ancestor', ancestor, descendant], 'check git history');
    if (result.error) {
        fail(`cannot compare git history: ${result.error.message}`);
    }
    if (result.status === 0) {
        return true;
    }
    if (result.status === 1) {
        return false;
    }
    fail(`git merge-base --is-ancestor exited with ${result.status}`);
}

function inspectPush() {
    const head = git(['rev-parse', 'HEAD']);
    const remote = remoteHead();
    if (!isAncestor(remote, head)) {
        fail(`origin/${branch} has commits that are not in the local branch; integrate them first`);
    }
    return { head, remote, needed: remote !== head };
}

function runPackage(skipBuild) {
    const args = [packageScript];
    if (skipBuild) {
        args.push('--skip-build');
    }
    const result = spawnSync(process.execPath, args, {
        cwd: projectRoot,
        stdio: 'inherit',
        env: process.env,
    });
    if (result.error) {
        fail(`cannot run package.js: ${result.error.message}`);
    }
    if (result.status !== 0) {
        fail(`package.js exited with ${result.status}`);
    }
}

function verifyOuterChecksum(archivePath) {
    const checksumFile = path.join(releaseOutDir, 'SHA256SUMS');
    if (!fs.existsSync(checksumFile)) {
        fail(`missing ${checksumFile}; run package.js first`);
    }
    const archiveName = path.basename(archivePath);
    const expected = `${sha256File(archivePath)}  ${archiveName}`;
    const lines = fs.readFileSync(checksumFile, 'utf8').split(/\r?\n/).filter(Boolean);
    if (lines.length !== 1 || lines[0] !== expected) {
        fail(`${checksumFile} does not match ${archiveName}`);
    }
    return checksumFile;
}

function collectVolumes(archivePath) {
    if (!fs.existsSync(volumesDir) || !fs.statSync(volumesDir).isDirectory()) {
        fail(`missing ${volumesDir}; run package.js first`);
    }
    const names = fs.readdirSync(volumesDir, { withFileTypes: true })
        .filter((entry) => entry.isFile())
        .map((entry) => entry.name)
        .sort();
    const archiveName = path.basename(archivePath);
    const partPattern = new RegExp(
        `^${archiveName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\.\\d{2}$`,
    );
    const parts = names.filter((name) => partPattern.test(name));
    if (parts.length === 0) {
        fail('the Gitee volumes directory has no archive parts');
    }
    if (!names.includes('SHA256SUMS') || !names.includes('README.txt')) {
        fail('the Gitee volumes directory is missing SHA256SUMS or README.txt');
    }
    const expectedNames = [...parts, 'README.txt', 'SHA256SUMS'];
    if (names.length !== expectedNames.length || names.some((name) => !expectedNames.includes(name))) {
        fail(`unexpected files in ${volumesDir}: ${names.join(', ')}`);
    }
    for (let index = 0; index < parts.length; index += 1) {
        const expectedPart = `${archiveName}.${String(index).padStart(2, '0')}`;
        if (parts[index] !== expectedPart) {
            fail(`Gitee volumes are not contiguous: found ${parts[index]}, expected ${expectedPart}`);
        }
    }
    const checksumLines = fs.readFileSync(path.join(volumesDir, 'SHA256SUMS'), 'utf8')
        .split(/\r?\n/)
        .filter(Boolean);
    if (checksumLines.length !== parts.length) {
        fail('Gitee volume SHA256SUMS does not list every part');
    }
    let totalSize = 0;
    for (const line of checksumLines) {
        const match = /^([0-9a-f]{64}) {2}(.+)$/.exec(line);
        if (!match || !parts.includes(match[2])) {
            fail(`invalid line in ${path.join(volumesDir, 'SHA256SUMS')}`);
        }
        const partPath = path.join(volumesDir, match[2]);
        if (sha256File(partPath) !== match[1]) {
            fail(`Gitee volume checksum mismatch: ${match[2]}`);
        }
        totalSize += fs.statSync(partPath).size;
    }
    if (totalSize !== fs.statSync(archivePath).size) {
        fail('the Gitee volumes do not add up to the release archive size');
    }
    const readme = fs.readFileSync(path.join(volumesDir, 'README.txt'), 'utf8');
    if (!readme.includes(sha256File(archivePath))) {
        fail('the Gitee volumes README does not contain the archive SHA-256');
    }
    return names.map((name) => ({
        name,
        path: path.join(volumesDir, name),
        size: fs.statSync(path.join(volumesDir, name)).size,
    }));
}

function collectAssets(version) {
    const archiveName = `tekit-${version.versionName}-${version.versionCode}.tar.zst`;
    const archivePath = path.join(releaseOutDir, archiveName);
    if (!fs.existsSync(archivePath)) {
        fail(`missing ${archivePath}; run package.js first`);
    }
    const checksumPath = verifyOuterChecksum(archivePath);
    const archive = {
        name: archiveName,
        path: archivePath,
        size: fs.statSync(archivePath).size,
    };
    const checksums = {
        name: path.basename(checksumPath),
        path: checksumPath,
        size: fs.statSync(checksumPath).size,
    };
    return {
        archive,
        checksum: checksums,
        github: [archive, checksums],
        gitee: collectVolumes(archivePath),
    };
}

function uploadGiteeAsset(releaseId, asset) {
    giteeCall('POST', `/releases/${releaseId}/attach_files`, {
        queryToken: false,
        arguments: (token) => [
            '--form-string', `access_token=${token}`,
            '-F', `file=@${asset.path}`,
        ],
        label: `upload Gitee asset ${asset.name}`,
    });
}

async function waitForGiteeRelease(tag) {
    for (let attempt = 0; attempt < 20; attempt += 1) {
        const release = listGiteeReleases().find((item) => item.tag_name === tag);
        if (release) {
            return release;
        }
        await sleep(1000);
    }
    fail(`Gitee release ${tag} was not visible after creation`);
}

async function waitForGiteeAttachments(releaseId, expected) {
    let problems = [];
    for (let attempt = 0; attempt < 20; attempt += 1) {
        problems = compareAssets(listGiteeAttachments(releaseId), expected);
        if (problems.length === 0) {
            return;
        }
        await sleep(1000);
    }
    fail(`Gitee release assets do not match the package: ${problems.join('; ')}`);
}

async function main() {
    const options = parseOptions(process.argv.slice(2));
    if (options.help) {
        process.stdout.write(usage);
        return;
    }

    requireCommand('git', ['--version'], 'check git');
    requireCommand('gh', ['--version'], 'check GitHub CLI');
    requireCommand('curl.exe', ['--version'], 'check curl');
    const githubAuth = capture('gh', ['auth', 'status'], 'check GitHub authentication');
    if (githubAuth.status !== 0) {
        fail('GitHub CLI is not authenticated; run "gh auth login" and retry');
    }
    giteeToken();
    checkBranchAndWorktree();

    const version = versionFromBuildFile();
    const tag = `tekit-${version.versionName}`;
    const title = `tekit ${version.versionName}`;
    const notes = `tekit ${version.versionName} (versionCode ${version.versionCode})`;
    console.log(`release: preparing ${version.versionName} (versionCode ${version.versionCode})`);

    runPackage(options.skipBuild);
    versionFromBuildMetadata(version);
    cleanWorktree('the build');
    const push = inspectPush();
    const assets = collectAssets(version);
    console.log(`release: archive SHA-256 ${sha256File(assets.archive.path)}`);

    const githubRelease = getGithubRelease(tag);
    const githubProblems = githubRelease
        ? compareAssets(githubRelease.assets || [], assets.github)
        : [];
    const giteeReleases = listGiteeReleases();
    const giteeRelease = giteeReleases.find((release) => release.tag_name === tag) || null;
    const giteeProblems = giteeRelease
        ? compareAssets(listGiteeAttachments(giteeRelease.id), assets.gitee)
        : [];
    const oldGiteeReleases = giteeReleases.filter((release) => release.tag_name !== tag);

    if (!options.overwrite) {
        if (githubRelease && githubProblems.length > 0) {
            fail(
                `GitHub release ${tag} does not match this package (${githubProblems.join('; ')}); ` +
                    'rerun with --overwrite to replace it',
            );
        }
        if (giteeRelease && giteeProblems.length > 0) {
            fail(
                `Gitee release ${tag} does not match this package (${giteeProblems.join('; ')}); ` +
                    'rerun with --overwrite to replace it',
            );
        }
    }

    const githubAction = !githubRelease ? 'create' : (options.overwrite ? 'refresh' : 'keep');
    const giteeAction = !giteeRelease ? 'create' : (options.overwrite ? 'refresh' : 'keep');

    if (options.dryRun) {
        console.log('');
        console.log(`dry run: git ${push.needed ? 'would push ' + branch : 'is already pushed'}`);
        console.log(`dry run: GitHub would ${githubAction} ${tag}`);
        console.log(`dry run: Gitee would ${giteeAction} ${tag}`);
        if (oldGiteeReleases.length > 0) {
            console.log(
                'dry run: Gitee would delete old releases ' +
                    oldGiteeReleases.map((release) => release.tag_name).join(', '),
            );
        }
        console.log('dry run: no git or publishing changes were made');
        return;
    }

    if (push.needed) {
        console.log(`release: pushing ${branch} to origin`);
        runInherited('git', ['push', 'origin', branch], `push ${branch}`);
        if (remoteHead() !== push.head) {
            fail(`origin/${branch} is not at ${push.head} after pushing`);
        }
    } else {
        console.log(`release: origin/${branch} is already at ${push.head}`);
    }

    if (githubAction === 'create') {
        runInherited(
            'gh',
            [
                'release', 'create', tag,
                '-R', githubRepo,
                '--target', branch,
                '--title', title,
                '--notes', notes,
                assets.archive.path,
                assets.checksum.path,
            ],
            `create GitHub release ${tag}`,
        );
    } else if (githubAction === 'refresh') {
        runInherited(
            'gh',
            [
                'release', 'upload', tag,
                assets.archive.path,
                assets.checksum.path,
                '-R', githubRepo,
                '--clobber',
            ],
            `refresh GitHub release ${tag}`,
        );
    }
    const publishedGithub = getGithubRelease(tag);
    if (!publishedGithub) {
        fail(`GitHub release ${tag} is not visible after publishing`);
    }
    const githubAfter = compareAssets(publishedGithub.assets || [], assets.github);
    if (githubAfter.length > 0) {
        fail(`GitHub release assets do not match the package: ${githubAfter.join('; ')}`);
    }
    console.log(`release: GitHub ${githubAction === 'keep' ? 'already published' : githubAction + 'd'} ${tag}: ${publishedGithub.url}`);

    for (const release of oldGiteeReleases) {
        giteeCall('DELETE', `/releases/${release.id}`, {
            label: `delete old Gitee release ${release.tag_name}`,
        });
        console.log(`release: Gitee deleted old release ${release.tag_name}`);
    }

    let targetGitee = giteeRelease;
    if (giteeAction === 'create') {
        createGiteeRelease(tag, title, notes);
        targetGitee = await waitForGiteeRelease(tag);
    }
    if (!targetGitee) {
        fail(`Gitee release ${tag} is not visible after creation`);
    }

    if (giteeAction !== 'keep') {
        if (giteeAction === 'refresh') {
            const existingAttachments = listGiteeAttachments(targetGitee.id);
            for (const attachment of existingAttachments) {
                giteeCall('DELETE', `/releases/${targetGitee.id}/attach_files/${attachment.id}`, {
                    label: `remove Gitee asset ${attachment.name}`,
                });
            }
        }
        for (const asset of assets.gitee) {
            console.log(`release: uploading ${asset.name} (${asset.size} bytes) to Gitee`);
            uploadGiteeAsset(targetGitee.id, asset);
        }
        await waitForGiteeAttachments(targetGitee.id, assets.gitee);
    } else {
        await waitForGiteeAttachments(targetGitee.id, assets.gitee);
    }

    const remainingGitee = listGiteeReleases();
    const unexpected = remainingGitee.filter((release) => release.tag_name !== tag);
    if (unexpected.length > 0) {
        fail(
            'Gitee still has non-current releases: ' +
                unexpected.map((release) => release.tag_name).join(', '),
        );
    }
    console.log(`release: Gitee ${giteeAction === 'keep' ? 'already published' : giteeAction + 'd'} ${tag}: ${giteeWebUrl}/${encodeURIComponent(tag)}`);
    console.log('');
    console.log(`published tekit ${version.versionName} (versionCode ${version.versionCode})`);
    console.log(`GitHub: ${publishedGithub.url}`);
    console.log(`Gitee:  ${giteeWebUrl}/${encodeURIComponent(tag)}`);
}

main().catch((error) => {
    console.error(`release: ${error.message}`);
    process.exitCode = 1;
});
