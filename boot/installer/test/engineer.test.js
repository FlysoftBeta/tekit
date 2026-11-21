'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');

const { center, decodeXml, parseBounds, parseNodes } = require('../src/engineer');

const XML = `<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="DEBUG&amp;LOG" resource-id="" class="android.widget.TextView" clickable="true" enabled="true" bounds="[40,200][600,260]" />
  <node index="1" text="" content-desc="Adb Shell" class="android.widget.Button" clickable="true" enabled="true" bounds="[40,300][600,360]" />
  <node index="2" text="" class="android.widget.EditText" clickable="true" enabled="true" bounds="[40,400][600,460]" />
  <node index="3" text="START" class="android.widget.Button" clickable="true" enabled="true" bounds="[40,500][600,560]" />
</hierarchy>`;

test('decodes the XML entities uiautomator emits', () => {
    assert.equal(decodeXml('DEBUG&amp;LOG'), 'DEBUG&LOG');
    assert.equal(decodeXml('&lt;x&gt;&quot;&apos;'), '<x>"\'');
    assert.equal(decodeXml('&#65;&#x42;'), 'AB');
});

test('parses node bounds and attributes', () => {
    assert.deepEqual(parseBounds('[40,200][600,260]'), { left: 40, top: 200, right: 600, bottom: 260 });
    assert.equal(parseBounds('nope'), null);
    const nodes = parseNodes(XML);
    assert.equal(nodes.length, 4);
    assert.equal(nodes[0].text, 'DEBUG&LOG');
    assert.equal(nodes[0].clickable, true);
    assert.deepEqual(center(nodes[0].bounds), { x: 320, y: 230 });
    assert.equal(nodes[1].description, 'Adb Shell');
    assert.match(nodes[2].className, /EditText/);
    assert.equal(nodes[3].text, 'START');
});
