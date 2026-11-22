'use strict';

const { shellQuote } = require('./adb');

/** Decode the five XML entities uiautomator emits. */
function decodeXml(value) {
    return value
        .replace(/&lt;/g, '<')
        .replace(/&gt;/g, '>')
        .replace(/&quot;/g, '"')
        .replace(/&apos;/g, "'")
        .replace(/&#(\d+);/g, (_, code) => String.fromCharCode(Number(code)))
        .replace(/&#x([0-9a-f]+);/gi, (_, code) => String.fromCharCode(parseInt(code, 16)))
        .replace(/&amp;/g, '&');
}

/** Parse the `<node>` elements of a uiautomator dump into text/class/bounds records. */
function parseNodes(xml) {
    const nodes = [];
    const pattern = /<node\b([^>]*?)\/?>/g;
    for (const match of xml.matchAll(pattern)) {
        const attributes = {};
        for (const attribute of match[1].matchAll(/([\w:-]+)="([^"]*)"/g)) {
            attributes[attribute[1]] = decodeXml(attribute[2]);
        }
        const bounds = parseBounds(attributes.bounds);
        if (bounds === null) {
            continue;
        }
        nodes.push({
            text: attributes.text || '',
            description: attributes['content-desc'] || '',
            className: attributes.class || '',
            resourceId: attributes['resource-id'] || '',
            clickable: attributes.clickable === 'true',
            enabled: attributes.enabled !== 'false',
            bounds,
        });
    }
    return nodes;
}

function parseBounds(value) {
    if (typeof value !== 'string') {
        return null;
    }
    const match = /^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$/.exec(value);
    if (match === null) {
        return null;
    }
    return {
        left: Number(match[1]),
        top: Number(match[2]),
        right: Number(match[3]),
        bottom: Number(match[4]),
    };
}

function center(bounds) {
    return {
        x: Math.round((bounds.left + bounds.right) / 2),
        y: Math.round((bounds.top + bounds.bottom) / 2),
    };
}

function matches(node, pattern) {
    return pattern.test(node.text) || pattern.test(node.description);
}

class EngineerUi {
    constructor(adb, log) {
        this.adb = adb;
        this.log = log;
    }

    async dump() {
        const remote = '/data/local/tmp/tekit-installer-ui.xml';
        const result = await this.adb.shell(
            `uiautomator dump ${shellQuote(remote)} >/dev/null 2>&1 && cat ${shellQuote(remote)}`,
            { timeoutMs: 20_000 },
        );
        if (result.code !== 0 || result.stdout.trim() === '') {
            throw new Error(`uiautomator dump 失败（exit ${result.code}）: ${(result.stderr || '').trim()}`);
        }
        return parseNodes(result.stdout);
    }

    async waitFor(predicate, description, timeoutMs = 20_000) {
        const deadline = Date.now() + timeoutMs;
        let lastError = null;
        while (Date.now() < deadline) {
            try {
                const node = (await this.dump()).find(predicate);
                if (node !== undefined) {
                    return node;
                }
            } catch (error) {
                lastError = error;
            }
            await delay(400);
        }
        throw new Error(
            `在工程模式界面找不到 ${description}${lastError === null ? '' : `（${lastError.message}）`}`,
        );
    }

    async tap(node) {
        const point = center(node.bounds);
        const result = await this.adb.shell(`input tap ${point.x} ${point.y}`);
        if (result.code !== 0) {
            throw new Error(`input tap ${point.x} ${point.y} 失败（exit ${result.code}）`);
        }
    }

    async clickText(pattern, description, timeoutMs) {
        const node = await this.waitFor((candidate) => matches(candidate, pattern), description, timeoutMs);
        this.log(`点击 ${description}（${node.text || node.description}）`);
        await this.tap(node);
    }

    async enterScript(path) {
        const field = await this.waitFor(
            (candidate) => candidate.className.includes('EditText'),
            '命令行输入框',
        );
        if (field.text.trim() === path) {
            this.log('命令行输入框已有启动脚本，跳过输入');
            return;
        }
        if (field.text.trim() !== '') {
            throw new Error('命令行输入框已有其他内容；请回到工程模式主页面后重试');
        }
        this.log('点击命令行输入框');
        await this.tap(field);
        await delay(400);
        const result = await this.adb.shell(`input text ${shellQuote(path)}`);
        if (result.code !== 0) {
            throw new Error(`input text 失败（exit ${result.code}）: ${(result.stderr || '').trim()}`);
        }
        // Hide the soft keyboard without leaving the engineering-mode screen.
        await this.adb.shell('input keyevent 111');
        await delay(400);
    }

    async startBootstrap(activity, scriptPath) {
        const result = await this.adb.run(['shell', 'am', 'start', '-W', '-n', activity]);
        if (result.code !== 0) {
            throw new Error(`无法打开工程模式 ${activity}（exit ${result.code}）: ${(result.stderr || result.stdout).trim()}`);
        }
        await delay(1_000);

        let nodes = await this.dump();
        const hasDebug = () => nodes.some((node) => matches(node, /DEBUG/i));
        const hasAdbShell = () => nodes.some((node) => matches(node, /adb\s*shell/i));
        const hasShellPage = () => nodes.some(
            (node) => node.className.includes('EditText') || matches(node, /^START$/i),
        );

        if (!hasDebug() && !hasAdbShell() && !hasShellPage()) {
            // EngineerMode keeps its previous sub-page when the Activity is reused.
            for (let attempt = 0; attempt < 3; attempt++) {
                await this.adb.shell('input keyevent 4');
                await delay(500);
                nodes = await this.dump();
                if (hasDebug()) break;
            }
        }

        if (hasDebug()) {
            await this.clickText(/DEBUG/i, 'DEBUG&LOG');
            await delay(800);
            await this.clickText(/adb\s*shell/i, 'Adb Shell');
            await delay(800);
        } else if (hasAdbShell()) {
            await this.clickText(/adb\s*shell/i, 'Adb Shell');
            await delay(800);
        } else if (hasShellPage()) {
            this.log('工程模式已在 Adb Shell 页面，跳过 DEBUG&LOG');
        } else {
            throw new Error('工程模式既不在主页面也不在 Adb Shell 页面');
        }

        await this.enterScript(scriptPath);
        await this.clickText(/^START$/i, 'START');
        await delay(500);
        await this.adb.shell('input keyevent 3');
    }
}

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

module.exports = { EngineerUi, center, decodeXml, matches, parseBounds, parseNodes };
