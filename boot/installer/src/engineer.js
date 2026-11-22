'use strict';

const { shellQuote } = require('./adb');

const POLL_MS = 100;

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

function isEngineeringPage(node) {
    const label = `${node.text} ${node.description}`;
    return node.className.includes('EditText') ||
        /DEBUG/i.test(label) ||
        /adb\s*shell/i.test(label) ||
        /^START$/i.test(node.text);
}

class EngineerUi {
    constructor(adb, log) {
        this.adb = adb;
        this.log = log;
    }

    async dump() {
        const remote = '/data/local/tmp/tekit-installer-ui.xml';
        const result = await this.adb.shell(
            `rm -f ${shellQuote(remote)}; ` +
                `uiautomator dump ${shellQuote(remote)} 2>&1; code=$?; ` +
                `if [ $code -ne 0 ]; then exit $code; fi; ` +
                `cat ${shellQuote(remote)}`,
            { timeoutMs: 20_000 },
        );
        if (result.code !== 0 || result.stdout.trim() === '') {
            throw new Error(
                `uiautomator dump 失败（exit ${result.code}）: ${(result.stderr || result.stdout).trim()}`,
            );
        }
        return parseNodes(result.stdout);
    }

    async waitForPage(timeoutMs = 5_000) {
        const deadline = Date.now() + timeoutMs;
        let lastError = null;
        while (Date.now() < deadline) {
            try {
                const nodes = await this.dump();
                if (nodes.some((node) => isEngineeringPage(node))) {
                    return nodes;
                }
            } catch (error) {
                lastError = error;
            }
            await delay(POLL_MS);
        }
        throw new Error(
            `工程模式界面没有出现${lastError === null ? '' : `（${lastError.message}）`}`,
        );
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
            await delay(POLL_MS);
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
        let current = field.text.trim();
        if (current === path) {
            this.log('命令行输入框已有启动脚本，跳过输入');
            return;
        }

        const originalIme = await this.inputMethod();
        const latinIme = await this.latinInputMethod();
        let switched = false;
        try {
            if (latinIme !== null && latinIme !== originalIme) {
                this.log(`临时切换输入法到 ${latinIme}`);
                const switchedResult = await this.adb.shell(`ime set ${shellQuote(latinIme)}`);
                if (switchedResult.code === 0) {
                    switched = true;
                    await delay(300);
                } else {
                    this.log(`切换输入法失败，继续使用隐藏键盘方式: ${(switchedResult.stderr || '').trim()}`);
                }
            }

            this.log('点击命令行输入框');
            await this.tap(field);
            await delay(150);
            if (!switched) {
                // Without a Latin IME, hide the soft keyboard before injecting text so a
                // Chinese IME cannot turn the path into a composition string.
                await this.adb.shell('input keyevent 111');
                await delay(100);
            }
            if (current !== '') {
                this.log(`命令行输入框 text 属性非空，先清空（${current.length} 字符）`);
                await this.adb.shell('input keyevent 123');
                const deletes = Math.min(current.length + 8, 128);
                await this.adb.shell(
                    `i=0; while [ $i -lt ${deletes} ]; do input keyevent 67; i=$((i+1)); done`,
                );
            }
            const result = await this.adb.shell(`input text ${shellQuote(path)}`);
            if (result.code !== 0) {
                throw new Error(`input text 失败（exit ${result.code}）: ${(result.stderr || '').trim()}`);
            }
            await delay(150);
            const after = await this.waitFor(
                (candidate) => candidate.className.includes('EditText'),
                '命令行输入框',
            );
            if (!after.text.includes(path)) {
                throw new Error('启动脚本没有写入命令行输入框');
            }
            await this.adb.shell('input keyevent 111');
            await delay(100);
        } finally {
            if (switched && originalIme !== null) {
                this.log(`恢复输入法到 ${originalIme}`);
                await this.adb.shell(`ime set ${shellQuote(originalIme)}`);
            }
        }
    }

    async inputMethod() {
        const result = await this.adb.shell('settings get secure default_input_method');
        if (result.code !== 0) return null;
        const value = result.stdout.trim();
        return value === '' || value === 'null' ? null : value;
    }

    async latinInputMethod() {
        const result = await this.adb.shell('ime list -s');
        if (result.code !== 0) return null;
        const methods = result.stdout
            .split(/\r?\n/)
            .map((value) => value.trim())
            .filter((value) => value !== '');
        return methods.find((value) => /latin|gboard/i.test(value)) ?? null;
    }

    async startBootstrap(activity, scriptPath) {
        const result = await this.adb.run(['shell', 'am', 'start', '-W', '-n', activity]);
        if (result.code !== 0) {
            throw new Error(`无法打开工程模式 ${activity}（exit ${result.code}）: ${(result.stderr || result.stdout).trim()}`);
        }
        await delay(300);

        let nodes = await this.waitForPage();
        const hasDebug = () => nodes.some((node) => matches(node, /DEBUG/i));
        const hasAdbShell = () => nodes.some((node) => matches(node, /adb\s*shell/i));
        const hasShellPage = () => nodes.some(
            (node) => node.className.includes('EditText') || matches(node, /^START$/i),
        );

        if (!hasDebug() && !hasAdbShell() && !hasShellPage()) {
            // EngineerMode keeps its previous sub-page when the Activity is reused.
            for (let attempt = 0; attempt < 3; attempt++) {
                await this.adb.shell('input keyevent 4');
                await delay(200);
                nodes = await this.dump();
                if (hasDebug()) break;
            }
        }

        if (hasDebug()) {
            await this.clickText(/DEBUG/i, 'DEBUG&LOG');
            await this.clickText(/adb\s*shell/i, 'Adb Shell');
        } else if (hasAdbShell()) {
            await this.clickText(/adb\s*shell/i, 'Adb Shell');
        } else if (hasShellPage()) {
            this.log('工程模式已在 Adb Shell 页面，跳过 DEBUG&LOG');
        } else {
            throw new Error('工程模式既不在主页面也不在 Adb Shell 页面');
        }

        await this.enterScript(scriptPath);
        await this.clickText(/^START$/i, 'START');
        await delay(300);
        await this.adb.shell('input keyevent 3');
    }
}

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

module.exports = { EngineerUi, center, decodeXml, matches, parseBounds, parseNodes };
