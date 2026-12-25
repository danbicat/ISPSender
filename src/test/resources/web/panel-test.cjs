'use strict';

/*
 * Runs the real app.js on a tiny stand-in for the browser and submits its two forms.
 * Usage: node panel-test.cjs path/to/app.js
 */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

class Element {
  constructor(tag) {
    Object.assign(this, { tag, children: [], attributes: {}, listeners: {}, dataset: {}, style: {} });
    Object.assign(this, { className: '', textContent: '', value: '', checked: false, parent: null });
    this.classList = { toggle() {}, add() {}, remove() {} };
  }
  get name() { return this.attributes.name; }
  get type() { return this.attributes.type; }
  setAttribute(name, value) { this.attributes[name] = value; }
  removeAttribute(name) { delete this.attributes[name]; }
  append(...nodes) {
    for (const node of nodes) {
      this.children.push(node);
      if (node instanceof Element) node.parent = this;
    }
  }
  replaceChildren(...nodes) { this.children = []; this.append(...nodes); }
  remove() { this.parent.children = this.parent.children.filter((child) => child !== this); }
  addEventListener(type, listener) { this.listeners[type] = listener; }
  focus() {}
  all() { return this.children.filter((c) => c instanceof Element).flatMap((c) => [c, ...c.all()]); }
  matches(selector) {
    if (selector === '[name]') return this.name !== undefined;
    assert.match(selector, /^\.[\w-]+$/);
    return this.className.split(' ').includes(selector.slice(1));
  }
  querySelectorAll(selector) { return this.all().filter((element) => element.matches(selector)); }
  querySelector(selector) { return this.querySelectorAll(selector)[0] ?? null; }
}

/** Opens the panel against a server with these settings and returns handles to drive it. */
async function open(config) {
  const byId = new Map();
  const $ = (id) => {
    for (const root of [...byId.values()]) {
      const found = root.all().find((element) => element.attributes.id === id);
      if (found) return found;
    }
    if (!byId.has(id)) byId.set(id, new Element('div'));
    return byId.get(id);
  };
  const server = { revision: 1, config, puts: [] };
  const answer = (status, data) => ({ ok: status < 400, status, json: async () => structuredClone(data) });
  const intervals = [];
  const context = vm.createContext({
    document: {
      getElementById: $,
      createElement: (tag) => new Element(tag),
      querySelectorAll: () => [],
      querySelector: () => null,
      hidden: false,
    },
    window: { addEventListener() {} },
    setInterval: (task) => intervals.push(task),
    setTimeout,
    clearTimeout,
    fetch: async (path, options) => {
      if (path === '/api/state') {
        return answer(200, { csrf: 'x', revision: server.revision, config: server.config, servers: [] });
      }
      assert.equal(path, '/api/config');
      const { revision, ...changes } = JSON.parse(options.body);
      server.puts.push(JSON.parse(options.body));
      if (revision !== undefined && revision !== server.revision) return answer(409, { error: 'conflict' });
      server.change(changes);
      return answer(200, { saved: true, revision: server.revision });
    },
  });
  server.change = (changes) => {
    server.config = { ...server.config, ...changes };
    server.revision += 1;
  };
  vm.runInContext(fs.readFileSync(process.argv[2], 'utf8'), context);
  const settle = () => new Promise((resolve) => setTimeout(resolve, 5));
  await settle();
  return {
    $,
    server,
    notice: () => $('notice').textContent,
    lastPut: () => server.puts.at(-1),
    async submit(form) {
      $(form).listeners.submit({ preventDefault() {}, submitter: null });
      await settle();
    },
    async toggleFallback(on) {
      $('fallback-toggle').checked = on;
      $('fallback-toggle').listeners.change({ currentTarget: $('fallback-toggle') });
      await settle();
    },
    async backgroundRefresh() {
      intervals.forEach((task) => task());
      await settle();
    },
  };
}

const CONFIG = {
  'fallback-enabled': false,
  'connection-log-retention-days': 30,
  'health-check-mode': 'MINECRAFT',
  'log-lookups': true,
  'default-server': 'one.example:25565',
  'fallback-servers': [],
  'asn-servers': { AS1: ['a.example'] },
  'country-servers': { KR: 'kr.example' },
};
const RETENTION = 'field-connection-log-retention-days';
const FALLBACK = 'field-fallback-enabled';

const tests = {
  async 'the settings form sends only what was changed'() {
    const panel = await open(CONFIG);
    panel.$(RETENTION).value = '7';
    await panel.submit('settings-form');
    assert.deepEqual(panel.lastPut(), { 'connection-log-retention-days': 7, revision: 1 });
    // The form was rebuilt after the save, so the next save is compared with the new values.
    panel.$('field-token').value = 'new-token';
    await panel.submit('settings-form');
    assert.deepEqual(panel.lastPut(), { token: 'new-token', revision: 2 });
  },

  async 'the routing form sends only the lists that were changed'() {
    const panel = await open(CONFIG);
    panel.$('default-servers').value = 'one.example:25565\ntwo.example';
    await panel.submit('routing-form');
    assert.deepEqual(panel.lastPut(), { 'default-server': ['one.example:25565', 'two.example'], revision: 1 });
    panel.$('rules').querySelectorAll('.rule-servers')[1].value = 'kr2.example';
    await panel.submit('routing-form');
    assert.deepEqual(panel.lastPut(), { 'country-servers': { KR: ['kr2.example'] }, revision: 2 });
    panel.$('rules').querySelector('.destructive').listeners.click();
    await panel.submit('routing-form');
    assert.deepEqual(panel.lastPut(), { 'asn-servers': {}, revision: 3 });
  },

  async 'a change made elsewhere is kept, and both forms reload and say so'() {
    for (const [form, field, value] of [
      ['settings-form', RETENTION, '7'],
      ['routing-form', 'default-servers', 'mine.example'],
    ]) {
      const panel = await open(CONFIG);
      panel.server.change({ 'fallback-enabled': true, 'default-server': ['theirs.example'] });
      await panel.backgroundRefresh();
      panel.$(field).value = value;
      await panel.submit(form);
      assert.equal(panel.server.config['fallback-enabled'], true);
      assert.deepEqual(panel.server.config['default-server'], ['theirs.example']);
      assert.equal(panel.server.config['connection-log-retention-days'], 30);
      assert.match(panel.notice(), /다른 곳에서 설정이 먼저 변경되어/);
      assert.equal(panel.$(FALLBACK).checked, true);
      assert.equal(panel.$('default-servers').value, 'theirs.example');
      panel.$(field).value = value;
      await panel.submit(form);
      assert.match(panel.notice(), /^저장했습니다/);
    }
  },

  async 'the fallback switch always works and does not make this page outdated'() {
    const panel = await open(CONFIG);
    panel.$(RETENTION).value = '7';
    await panel.toggleFallback(true);
    assert.deepEqual(panel.lastPut(), { 'fallback-enabled': true });
    assert.equal(panel.$(FALLBACK).checked, true);
    await panel.submit('settings-form');
    assert.deepEqual(panel.lastPut(), { 'connection-log-retention-days': 7, revision: 2 });

    // With somebody else's change in between, the switch still works but the forms are outdated.
    panel.server.change({ 'log-lookups': false });
    await panel.toggleFallback(false);
    assert.equal(panel.server.config['fallback-enabled'], false);
    panel.$(RETENTION).value = '8';
    await panel.submit('settings-form');
    assert.match(panel.notice(), /다른 곳에서 설정이 먼저 변경되어/);
    assert.equal(panel.server.config['connection-log-retention-days'], 7);
  },
};

(async () => {
  let failed = 0;
  for (const [name, test] of Object.entries(tests)) {
    try {
      await test();
      console.log(`ok   ${name}`);
    } catch (error) {
      failed += 1;
      console.log(`FAIL ${name}\n${error.stack}`);
    }
  }
  process.exitCode = failed ? 1 : 0;
})();
