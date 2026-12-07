import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const BRIDGE_PATH = path.resolve(import.meta.dirname, '../../packages/editor-bridge/bridge.js');
const BRIDGE_SRC = fs.readFileSync(BRIDGE_PATH, 'utf8');

interface PostedMessage {
  channel: string;
  type: string;
  [k: string]: unknown;
}

function createMockElement(tagName: string, attrs: Record<string, string> = {}, text = '') {
  const attributes: Record<string, string> = { ...attrs };
  let textContent = text;
  const el: Record<string, unknown> = {
    nodeType: 1,
    tagName: tagName.toUpperCase(),
    isConnected: true,
    style: {} as Record<string, string>,
    childNodes: text ? [{ nodeType: 3, textContent: text }] : [],
    parentElement: null,
    contentEditable: 'inherit',
    get textContent() {
      return textContent;
    },
    set textContent(v: string) {
      textContent = String(v);
    },
    get outerHTML() {
      const attrStr = Object.entries(attributes)
        .map(([k, v]) => ` ${k}="${v}"`)
        .join('');
      return `<${tagName.toLowerCase()}${attrStr}>${textContent}</${tagName.toLowerCase()}>`;
    },
    getAttribute(k: string) {
      return Object.prototype.hasOwnProperty.call(attributes, k) ? attributes[k] : null;
    },
    setAttribute(k: string, v: string) {
      attributes[k] = String(v);
    },
    removeAttribute(k: string) {
      delete attributes[k];
      if (k === 'contenteditable') el.contentEditable = 'inherit';
    },
    closest(sel: string) {
      if (sel === '[data-zhiye-editor-ui]') return attributes['data-zhiye-editor-ui'] ? el : null;
      if (sel === '[data-loc]') return attributes['data-loc'] ? el : null;
      return null;
    },
    contains(node: unknown) {
      return node === el;
    },
    appendChild(child: Record<string, unknown>) {
      child.isConnected = true;
      child.parentElement = el;
      return child;
    },
    getBoundingClientRect() {
      return { left: 10, top: 20, width: 120, height: 32 };
    },
    focus() {
      /* noop */
    },
    blur() {
      /* noop */
    },
  };
  return el;
}

function mountBridge(opts: {
  fetchImpl?: (input: unknown, init?: unknown) => Promise<unknown>;
  pathname?: string;
  hash?: string;
} = {}) {
  const posted: PostedMessage[] = [];
  const winListeners = new Map<string, Array<{ fn: (ev: unknown) => void; capture: boolean }>>();
  const docListeners = new Map<string, Array<{ fn: (ev: unknown) => void; capture: boolean }>>();
  const locEl = createMockElement('h1', { 'data-loc': 'src/App.tsx:12', 'data-zt': 's' }, 'Hello Pallas');

  const head = createMockElement('head');
  const body = createMockElement('body');
  const documentElement = createMockElement('html');

  const doc = {
    readyState: 'complete',
    head,
    body,
    documentElement,
    createElement(tag: string) {
      return createMockElement(tag);
    },
    createRange() {
      return { selectNodeContents() {} };
    },
    querySelector(sel: string) {
      if (sel === '[data-loc]') return locEl;
      return null;
    },
    querySelectorAll(sel: string) {
      if (sel.includes('src/App.tsx:12')) return [locEl];
      return [];
    },
    addEventListener(type: string, fn: (ev: unknown) => void, capture?: boolean | { capture?: boolean }) {
      const cap = typeof capture === 'boolean' ? capture : Boolean(capture?.capture);
      const arr = docListeners.get(type) ?? [];
      arr.push({ fn, capture: cap });
      docListeners.set(type, arr);
    },
  };

  class MockXHR {
    status = 200;
    readyState = 4;
    responseType = '';
    responseText = '';
    response: unknown = null;
    responseURL = '';
    private listeners = new Map<string, Array<() => void>>();
    addEventListener(type: string, fn: () => void) {
      const arr = this.listeners.get(type) ?? [];
      arr.push(fn);
      this.listeners.set(type, arr);
    }
    open(_method: string, url: string) {
      this.responseURL = url;
    }
    send() {
      /* controlled by test via finish() */
    }
    finish(status: number, bodyText = '') {
      this.status = status;
      this.responseText = bodyText;
      this.readyState = 4;
      for (const fn of this.listeners.get('loadend') ?? []) fn();
    }
    abort() {
      this.status = 0;
      this.readyState = 4;
      for (const fn of this.listeners.get('abort') ?? []) fn();
      for (const fn of this.listeners.get('loadend') ?? []) fn();
    }
  }

  const parentWin = {
    postMessage(msg: PostedMessage) {
      posted.push(msg);
    },
  };

  const consoleErrors: unknown[][] = [];
  const mockConsole = {
    error(...args: unknown[]) {
      consoleErrors.push(args);
    },
  };

  const sandboxWindow: Record<string, unknown> = {
    parent: parentWin,
    document: doc,
    location: {
      href: `https://preview.example.com${opts.pathname ?? '/dashboard'}${opts.hash ?? '#/orders'}`,
      pathname: opts.pathname ?? '/dashboard',
      hash: opts.hash ?? '#/orders',
    },
    fetch: opts.fetchImpl ?? (async () => ({ status: 200, ok: true, clone: () => ({ text: async () => '' }) })),
    XMLHttpRequest: MockXHR,
    getComputedStyle: () => ({
      fontSize: '16px',
      fontWeight: '600',
      fontStyle: 'normal',
      textDecoration: 'none',
      textAlign: 'left',
      color: '#0f172a',
      backgroundColor: 'transparent',
      borderRadius: '0px',
      padding: '0px',
      lineHeight: '24px',
      opacity: '1',
      display: 'block',
    }),
    getSelection: () => ({ removeAllRanges() {}, addRange() {} }),
    addEventListener(type: string, fn: (ev: unknown) => void, capture?: boolean | { capture?: boolean }) {
      const cap = typeof capture === 'boolean' ? capture : Boolean(capture?.capture);
      const arr = winListeners.get(type) ?? [];
      arr.push({ fn, capture: cap });
      winListeners.set(type, arr);
    },
  };
  sandboxWindow.window = sandboxWindow;

  const ctx = vm.createContext({
    window: sandboxWindow,
    document: doc,
    console: mockConsole,
    URL,
    Map,
    Array,
    String,
    Object,
    Date,
    Error,
    JSON,
    MutationObserver: class {
      observe() {}
      disconnect() {}
    },
    requestAnimationFrame: (fn: () => void) => {
      fn();
      return 1;
    },
    cancelAnimationFrame: () => {},
    setTimeout: () => 1,
    getComputedStyle: sandboxWindow.getComputedStyle,
  });

  vm.runInContext(BRIDGE_SRC, ctx);

  return {
    window: sandboxWindow,
    doc,
    locEl,
    parentWin,
    posted,
    consoleErrors,
    mockConsole,
    MockXHR: sandboxWindow.XMLHttpRequest as typeof MockXHR,
    dispatchWin(type: string, ev: unknown) {
      for (const h of winListeners.get(type) ?? []) h.fn(ev);
    },
    dispatchDoc(type: string, ev: unknown) {
      for (const h of docListeners.get(type) ?? []) h.fn(ev);
    },
    postFromParent(data: Record<string, unknown>) {
      for (const h of winListeners.get('message') ?? []) {
        h.fn({ source: parentWin, data: { channel: 'zhiye-editor', ...data } });
      }
    },
  };
}

test('editor-bridge intercepts /api/, /cloud/, and /__zhiye/ fetch & XHR errors with sanitized snippet and route', async () => {
  const responses: Record<string, { status: number; body: string }> = {
    '/api/orders': {
      status: 500,
      body: JSON.stringify({ error: { message: 'DB failed with Bearer secret_abc123 token=topsecret' } }),
    },
    '/cloud/db/tasks': {
      status: 401,
      body: JSON.stringify({ message: 'Preview token expired' }),
    },
    '/__zhiye/storage/upload': {
      status: 403,
      body: 'Forbidden upload',
    },
    '/assets/logo.png': {
      status: 404,
      body: 'Not Found',
    },
  };

  const env = mountBridge({
    pathname: '/app',
    hash: '#/reports',
    fetchImpl: async (input) => {
      const u = String(input);
      const r = responses[u] ?? { status: 200, body: '' };
      return {
        status: r.status,
        ok: r.status < 400,
        clone: () => ({ text: async () => r.body }),
      };
    },
  });

  const wrappedFetch = env.window.fetch as (u: string, init?: { method?: string }) => Promise<unknown>;
  await wrappedFetch('/api/orders', { method: 'POST' });
  await wrappedFetch('/cloud/db/tasks', { method: 'GET' });
  await wrappedFetch('/__zhiye/storage/upload', { method: 'POST' });
  await wrappedFetch('/assets/logo.png', { method: 'GET' });
  await new Promise((r) => setTimeout(r, 10));

  const runtimeErrs = env.posted.filter((m) => m.type === 'runtime-error');
  assert.equal(runtimeErrs.length, 3, 'matches /api/, /cloud/, and /__zhiye/ while ignoring /assets/');

  assert.equal(runtimeErrs[0].kind, 'api');
  assert.equal(runtimeErrs[0].method, 'POST');
  assert.equal(runtimeErrs[0].url, '/api/orders');
  assert.equal(runtimeErrs[0].status, 500);
  assert.equal(runtimeErrs[0].route, '/app#/reports');
  assert.match(String(runtimeErrs[0].responseSnippet), /DB failed with Bearer \[REDACTED\]/);
  assert.doesNotMatch(String(runtimeErrs[0].responseSnippet), /secret_abc123|topsecret/);

  assert.equal(runtimeErrs[1].url, '/cloud/db/tasks');
  assert.equal(runtimeErrs[1].status, 401);
  assert.equal(runtimeErrs[1].responseSnippet, 'Preview token expired');

  assert.equal(runtimeErrs[2].url, '/__zhiye/storage/upload');
  assert.equal(runtimeErrs[2].status, 403);
  assert.equal(runtimeErrs[2].responseSnippet, 'Forbidden upload');

  // Verify XHR interception as well
  const xhr = new env.MockXHR();
  xhr.open('DELETE', '/__zhiye/fn/cleanup');
  xhr.send();
  xhr.finish(502, JSON.stringify({ detail: 'Upstream timeout' }));

  const xhrErr = env.posted.filter((m) => m.type === 'runtime-error' && m.url === '/__zhiye/fn/cleanup')[0];
  assert.ok(xhrErr, 'XHR error on /__zhiye/ should be reported');
  assert.equal(xhrErr.method, 'DELETE');
  assert.equal(xhrErr.status, 502);
  assert.equal(xhrErr.responseSnippet, 'Upstream timeout');
  assert.equal(xhrErr.route, '/app#/reports');
});

test('editor-bridge captures resource errors, console.error, and resets dedupe on reset-errors', () => {
  const env = mountBridge({ pathname: '/home', hash: '' });

  // Capture-phase resource error
  env.dispatchWin('error', {
    target: { tagName: 'IMG', src: 'https://cdn.example.com/missing.png' },
  });
  const resErr = env.posted.find((m) => m.type === 'runtime-error' && m.kind === 'resource');
  assert.ok(resErr, 'resource load error should be captured');
  assert.equal(resErr.url, 'https://cdn.example.com/missing.png');
  assert.equal(resErr.route, '/home');

  // console.error interception + dedupe
  env.mockConsole.error('Chart render failed', { code: 'E_DATA' });
  const beforeResetCount = env.posted.filter((m) => m.type === 'runtime-error' && m.kind === 'console').length;
  assert.equal(beforeResetCount, 1);

  // Reset dedupe via host message -> identical resource error can be reported again
  env.postFromParent({ type: 'reset-errors' });
  env.dispatchWin('error', {
    target: { tagName: 'IMG', src: 'https://cdn.example.com/missing.png' },
  });
  const resourceErrCount = env.posted.filter((m) => m.type === 'runtime-error' && m.kind === 'resource').length;
  assert.equal(resourceErrCount, 2, 'reset-errors should clear errSent/errSeen deduplication');
});

test('editor-bridge blocks contentEditable on double-click in chat mode and allows it in visual mode', () => {
  const env = mountBridge();

  // Enable in chat mode
  env.postFromParent({ type: 'toggle', enabled: true, mode: 'chat' });
  let prevented = false;
  let stopped = false;
  env.dispatchDoc('dblclick', {
    target: env.locEl,
    preventDefault: () => { prevented = true; },
    stopImmediatePropagation: () => { stopped = true; },
  });

  assert.equal(prevented, true);
  assert.equal(stopped, true);
  assert.notEqual(env.locEl.contentEditable, 'true', 'chat mode must NEVER enable contentEditable on double-click');
  assert.equal(env.posted.some((m) => m.type === 'inline-edit'), false);

  // Switch to visual mode -> double-click enables inline edit
  env.postFromParent({ type: 'toggle', enabled: true, mode: 'visual' });
  env.dispatchDoc('dblclick', {
    target: env.locEl,
    preventDefault: () => {},
    stopImmediatePropagation: () => {},
  });
  assert.equal(env.locEl.contentEditable, 'true', 'visual mode should allow inline contentEditable');
});

test('editor-bridge ignores aborted fetch rejections and xhr.abort() while still reporting genuine network failures', async () => {
  const env = mountBridge({
    pathname: '/orders',
    hash: '',
    fetchImpl: async (input) => {
      const u = String(input);
      if (u === '/api/abort-name') {
        const err = new Error('The user aborted a request.');
        err.name = 'AbortError';
        throw err;
      }
      if (u === '/api/abort-code') {
        throw Object.assign(new Error('Aborted'), { code: 20 });
      }
      if (u === '/api/abort-signal') {
        throw 'route-changed';
      }
      throw new TypeError('Failed to fetch');
    },
  });

  const wrappedFetch = env.window.fetch as (u: string, init?: { method?: string; signal?: { aborted: boolean } }) => Promise<unknown>;

  await assert.rejects(() => wrappedFetch('/api/abort-name', { method: 'GET' }), /aborted/i);
  await assert.rejects(() => wrappedFetch('/api/abort-code', { method: 'POST' }), /Aborted/);
  await assert.rejects(() => wrappedFetch('/api/abort-signal', { method: 'GET', signal: { aborted: true } }));

  assert.equal(
    env.posted.filter((m) => m.type === 'runtime-error').length,
    0,
    'aborted fetch requests must NOT emit runtime-error',
  );

  // Genuine network error on watched URL IS still reported
  await assert.rejects(() => wrappedFetch('/api/network-down', { method: 'GET' }), /Failed to fetch/);
  const fetchNetErrs = env.posted.filter((m) => m.type === 'runtime-error' && m.url === '/api/network-down');
  assert.equal(fetchNetErrs.length, 1);
  assert.equal(fetchNetErrs[0].status, 0);

  // Aborted XHR must NOT emit runtime-error
  const xhr = new env.MockXHR();
  xhr.open('GET', '/api/search?q=abc');
  xhr.send();
  xhr.abort();

  assert.equal(
    env.posted.filter((m) => m.type === 'runtime-error' && String(m.url ?? '').includes('/api/search')).length,
    0,
    'xhr.abort() must NOT emit runtime-error',
  );

  // Reusing the same XHR via open() resets __zhiyeAborted so a real status=0 network failure IS reported
  xhr.open('POST', '/cloud/db/items');
  xhr.send();
  xhr.finish(0);

  const xhrNetErrs = env.posted.filter((m) => m.type === 'runtime-error' && m.url === '/cloud/db/items');
  assert.equal(xhrNetErrs.length, 1, 'reused XHR after open() should report genuine status=0 network failure');
  assert.equal(xhrNetErrs[0].status, 0);
});
