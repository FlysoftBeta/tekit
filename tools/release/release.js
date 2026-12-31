#!/usr/bin/env node
'use strict';

// Builds and packages the current App version, pushes the release branch and publishes the
// package to GitHub and Gitee. It never changes version numbers or creates commits. Credentials
// stay in the gh and gitee credential stores; this script reads no token files.

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { compareAssets, digestNote, planGiteePublication, publishGitee } = require('./gitee-publication');
const { acquireReleaseLock } = require('./package-output');

const projectRoot = path.join(__dirname, '..', '..');
const appBuildFile = path.join(projectRoot, 'app', 'build.gradle.kts');
const metadataFile = path.join(
    projectRoot, 'app', 'build', 'outputs', 'apk', 'release', 'output-metadata.json');
const releaseOutDir = path.join(projectRoot, 'develop', 'release', 'out');
const packageLock = path.join(releaseOutDir, '..', 'package.lock');
const publicationLock = path.join(releaseOutDir, '..', 'publication.lock');
const publicationReceipt = path.join(releaseOutDir, '..', 'publication-attempt.json');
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
    '  --overwrite    replace GitHub assets and conflicting incomplete Gitee releases',
    '  --dry-run      build and print the publication plan without changing git or either service',
    '  --help         show this message',
    '',
    'An interrupted upload can resume from the same verified package. A conflicting release',
    'requires --overwrite. Gitee retains complete packages until verification succeeds.',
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
    const combined = crypto.createHash('sha256');
    for (const [index, line] of checksumLines.entries()) {
        const match = /^([0-9a-f]{64}) {2}(.+)$/.exec(line);
        if (!match || match[2] !== parts[index]) {
            fail(`invalid line in ${path.join(volumesDir, 'SHA256SUMS')}`);
        }
        const partPath = path.join(volumesDir, match[2]);
        const bytes = fs.readFileSync(partPath);
        if (crypto.createHash('sha256').update(bytes).digest('hex') !== match[1]) {
            fail(`Gitee volume checksum mismatch: ${match[2]}`);
        }
        combined.update(bytes);
    }
    if (combined.digest('hex') !== sha256File(archivePath)) {
        fail('the Gitee volumes do not reassemble to the release archive');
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

function readPublicationReceipt(file, head, tag) {
    if (!fs.existsSync(file)) return null;
    const receipt = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (receipt.head !== head || receipt.tag !== tag) return null;
    if (!/^[0-9a-f]{64}$/.test(receipt.digest)) fail("invalid saved release archive digest");
    return receipt;
}

function savePublicationReceipt(file, head, tag, digest) {
    const temporary = file + '.tmp';
    fs.writeFileSync(temporary, JSON.stringify({ head, tag, digest }) + '\n');
    fs.renameSync(temporary, file);
}

function githubPublication(release, assets, resuming, overwrite, tag) {
    if (!release) return { action: 'create', upload: assets };
    const actual = release.assets || [];
    const problems = compareAssets(actual, assets);
    if (overwrite) return { action: 'refresh', upload: assets };
    if (problems.length === 0) return { action: 'keep', upload: [] };
    const missing = assets.filter((asset) => !actual.some((item) => item.name === asset.name));
    if (resuming && missing.length === problems.length) return { action: 'resume', upload: missing };
    fail(`GitHub release ${tag} does not match this package (${problems.join('; ')}); rerun with --overwrite to replace it`);
}

function publishGithub(plan, tag, title, notes, assets) {
    const uploads = plan.upload.map((asset) => asset.path);
    if (plan.action === 'create') {
        runInherited('gh', [
            'release', 'create', tag, '-R', githubRepo, '--target', branch,
            '--title', title, '--notes', notes, ...uploads,
        ], `create GitHub release ${tag}`);
    } else if (uploads.length > 0) {
        const flags = plan.action === 'refresh' ? ['--clobber'] : [];
        runInherited('gh', [
            'release', 'upload', tag, ...uploads, '-R', githubRepo, ...flags,
        ], `${plan.action} GitHub release ${tag}`);
    }
    const published = getGithubRelease(tag);
    if (!published) fail(`GitHub release ${tag} is not visible after publishing`);
    const pending = compareAssets(published.assets || [], assets);
    if (pending.length > 0) fail(`GitHub release assets do not match the package: ${pending.join('; ')}`);
    return published;
}

async function publishPreparedRelease(options, { version, head, tag, title, notes, receipt }) {
    const assets = collectAssets(version);
    const digest = sha256File(assets.archive.path);
    if (receipt && receipt.digest !== digest) {
        fail(`restore the verified archive for ${tag} (${receipt.digest}) in ${releaseOutDir} before retrying`);
    }
    const push = inspectPush();
    if (push.head !== head) fail(`local ${branch} changed while preparing ${tag}`);
    console.log(`release: archive SHA-256 ${digest}`);

    const githubPlan = githubPublication(getGithubRelease(tag), assets.github, receipt !== null, options.overwrite, tag);
    const giteePlan = planGiteePublication(
        listGiteeReleases(), tag, assets.gitee, digest, options.overwrite, listGiteeAttachments,
    );

    if (options.dryRun) {
        console.log(`dry run: git ${push.needed ? 'would push ' + branch : 'is already pushed'}`);
        console.log(`dry run: GitHub would ${githubPlan.action} ${tag}`);
        console.log(`dry run: Gitee would ${giteePlan.action} ${tag}`);
        if (giteePlan.previous.length > 0) {
            const previousTags = giteePlan.previous.map((release) => release.tag_name);
            console.log(`dry run: Gitee would prune ${previousTags.join(', ')} after verifying ${tag}`);
        }
        return;
    }

    savePublicationReceipt(publicationReceipt, head, tag, digest);
    if (push.needed) {
        console.log(`release: pushing ${branch} to origin`);
        runInherited('git', ['push', 'origin', branch], `push ${branch}`);
        if (remoteHead() !== push.head) fail(`origin/${branch} is not at ${push.head} after pushing`);
    } else {
        console.log(`release: origin/${branch} is already at ${push.head}`);
    }

    const publishedGithub = publishGithub(githubPlan, tag, title, notes, assets.github);
    console.log(`release: GitHub verified ${tag}: ${publishedGithub.url}`);
    await publishGitee(giteePlan, {
        create: async () => {
            createGiteeRelease(tag, title, `${notes}\n\n${digestNote(digest)}`);
            return waitForGiteeRelease(tag);
        },
        upload: (releaseId, asset) => {
            console.log(`release: uploading ${asset.name} (${asset.size} bytes) to Gitee`);
            uploadGiteeAsset(releaseId, asset);
        },
        verify: (releaseId) => waitForGiteeAttachments(releaseId, assets.gitee),
        remove: (release) => {
            giteeCall('DELETE', `/releases/${release.id}`, {
                label: `delete Gitee release ${release.tag_name}`,
            });
            console.log(`release: Gitee deleted release ${release.tag_name}`);
        },
    });

    const remaining = listGiteeReleases();
    if (remaining.length !== 1 || remaining[0].tag_name !== tag) {
        fail(`Gitee release retention is unverified: ${remaining.map((release) => release.tag_name).join(', ')}`);
    }
    fs.unlinkSync(publicationReceipt);
    console.log(`published tekit ${version.versionName} (versionCode ${version.versionCode})`);
    console.log(`GitHub: ${publishedGithub.url}`);
    console.log(`Gitee:  ${giteeWebUrl}/${encodeURIComponent(tag)}`);
}

async function preparePublication(options) {
    requireCommand('git', ['--version'], 'check git');
    requireCommand('gh', ['--version'], 'check GitHub CLI');
    requireCommand('curl.exe', ['--version'], 'check curl');
    const githubAuth = capture('gh', ['auth', 'status'], 'check GitHub authentication');
    if (githubAuth.status !== 0) {
        fail('GitHub CLI is not authenticated; run "gh auth login" and retry');
    }
    giteeToken();
    checkBranchAndWorktree();

    const head = git(['rev-parse', 'HEAD']);
    const version = versionFromBuildFile();
    const tag = `tekit-${version.versionName}`;
    const title = `tekit ${version.versionName}`;
    const notes = `tekit ${version.versionName} (versionCode ${version.versionCode})`;
    const receipt = readPublicationReceipt(publicationReceipt, head, tag);
    if (receipt) {
        console.log(`release: resuming publication of ${tag}`);
    } else {
        console.log(`release: preparing ${version.versionName} (versionCode ${version.versionCode})`);
        runPackage(options.skipBuild);
        versionFromBuildMetadata(version);
        cleanWorktree('the build');
    }

    const unlockOutput = acquireReleaseLock(packageLock);
    try {
        await publishPreparedRelease(options, { version, head, tag, title, notes, receipt });
    } finally {
        unlockOutput();
    }
}

async function main() {
    const options = parseOptions(process.argv.slice(2));
    if (options.help) {
        process.stdout.write(usage);
        return;
    }
    const unlockPublication = acquireReleaseLock(publicationLock);
    try {
        await preparePublication(options);
    } finally {
        unlockPublication();
    }
}

if (require.main === module) {
    main().catch((error) => {
        console.error(`release: ${error.message}`);
        process.exitCode = 1;
    });
}

module.exports = { githubPublication, readPublicationReceipt, savePublicationReceipt };
