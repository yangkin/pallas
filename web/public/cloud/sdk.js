// Pallas 云服务 SDK（唯一副本）：页面注入 window.__ZHIYE_CLOUD__ 后加载本文件；Vite 复制到 dist/cloud/sdk.js，由 /cloud/sdk.js 和发布站点的 /__zhiye/sdk.js 提供。
/* 两种模式：
   - 预览：带有时效的应用令牌（30 分钟，过期刷新页面即可）调用 api 域的 /cloud/{appId}
   - 发布站点：同源 /__zhiye/*，不放令牌，身份来自站点登录会话 */
(function () {
  var cfg = window.__ZHIYE_CLOUD__;
  if (!cfg) return;
  var site = !!cfg.site;

  async function call(method, path, body, headers, url) {
    var h = cfg.token ? { Authorization: 'Bearer ' + cfg.token } : {};
    if (site) h['X-Zhiye-Request'] = '1';
    var opt = { method: method, headers: Object.assign(h, headers || {}), credentials: site ? 'same-origin' : 'omit' };
    if (body !== undefined && body !== null && !(body instanceof Blob) && !(body instanceof FormData) && !(body instanceof ArrayBuffer) && !ArrayBuffer.isView(body)) {
      opt.headers['Content-Type'] = 'application/json';
      opt.body = JSON.stringify(body);
    } else if (body !== undefined && body !== null) {
      opt.body = body;
    }
    var res = await fetch(url || cfg.api + path, opt);
    if (res.status === 204) return null;
    var text = await res.text();
    var data = text;
    try { data = JSON.parse(text); } catch (e) { /* 文件下载返回二进制/文本 */ }
    if (!res.ok) {
      var err = new Error((data && data.message) || ('请求失败（' + res.status + '）'));
      err.code = data && data.code;
      err.status = res.status;
      throw err;
    }
    return data;
  }

  function qs(params) {
    if (!params) return '';
    var sp = new URLSearchParams();
    Object.keys(params).forEach(function (k) {
      var v = params[k];
      if (v === undefined || v === null) return;
      sp.append(k, String(v));
    });
    var s = sp.toString();
    return s ? '?' + s : '';
  }

  function normalizeUser(u) {
    if (!u || typeof u !== 'object') return null;
    return Object.assign({}, u, {
      roles: Array.isArray(u.roles) ? u.roles.slice() : [],
      menus: Array.isArray(u.menus) ? u.menus.slice() : [],
    });
  }

  window.zhiye = window.zhiye || {};
  /* 当前用户：{id, loginName, name, email, admin, roles, menus}；内网公开且没登录时为 null。
     预览里是工作台选择的模拟身份（作者 / 普通员工 / 指定成员 / 未登录）。 */
  window.zhiye.user = normalizeUser(cfg.user);
  window.zhiye.auth = {
    login: function () {
      if (!site) return console.info('[Pallas] 预览里请用工作台的「预览身份」切换登录状态');
      location.href = '/__zhiye/auth/login?next=' + encodeURIComponent(location.pathname + location.search + location.hash);
    },
    logout: function () {
      if (!site) return console.info('[Pallas] 预览里请用工作台的「预览身份」切换登录状态');
      location.href = '/__zhiye/auth/logout';
    },
    hasMenu: function (key) {
      var u = window.zhiye.user;
      if (!u || !key) return false;
      if (u.admin === true) return true;
      var ms = Array.isArray(u.menus) ? u.menus : [];
      return ms.indexOf('*') >= 0 || ms.indexOf(key) >= 0;
    },
    hasRole: function (role) {
      var u = window.zhiye.user;
      if (!u || !role) return false;
      if (u.admin === true) return true;
      var rs = Array.isArray(u.roles) ? u.roles : [];
      return rs.indexOf(role) >= 0;
    },
    menus: function () {
      var u = window.zhiye.user;
      return u && Array.isArray(u.menus) ? u.menus.slice() : [];
    },
    roles: function () {
      var u = window.zhiye.user;
      return u && Array.isArray(u.roles) ? u.roles.slice() : [];
    },
    me: async function () {
      var out = await call('GET', '/me');
      window.zhiye.user = normalizeUser(out && out.user);
      return window.zhiye.user;
    },
  };
  /* 数据源：平台代理调用已绑定的只读接口，返回接口原始 JSON。 */
  window.zhiye.source = {
    query: async function (key, params) {
      var url = cfg.source ? cfg.source + '/' + encodeURIComponent(key) : cfg.api + '/source/' + encodeURIComponent(key);
      var out = await call('POST', '', { params: params || {} }, null, url);
      return out ? out.data : null;
    },
  };
  /* 应用内 AI：平台代为调用模型，密钥不在页面里。
     chat('一句话') 或 chat({ messages: [{role:'user', content}], system, images: [dataURL], json: true, maxTokens }) → 回复文本 */
  window.zhiye.ai = {
    chat: async function (input) {
      var body = typeof input === 'string' ? { messages: [{ role: 'user', content: input }] } : Object.assign({}, input || {});
      if (!body.messages && body.prompt) body.messages = [{ role: 'user', content: body.prompt }];
      var out = await call('POST', '/ai/chat', body);
      return out ? out.content : '';
    },
  };
  /* 云函数：执行应用源码里的 functions/{name}.ts（服务端运行，身份由平台传入），返回函数的返回值 */
  window.zhiye.fn = {
    call: async function (name, args) {
      var out = await call('POST', '/fn/' + encodeURIComponent(name), { args: args || {} });
      if (out && out.logs && out.logs.length) console.info('[Pallas 云函数 ' + name + ']', out.logs.join('\n'));
      return out ? out.result : null;
    },
  };
  /* 飞书群机器人卡片推送（免后端、免开云服务、密钥全由平台代理托管）：
     sendCard({ connectorId?, title, content, templateColor?: 'blue'|'green'|'orange'|'red', fields?: [{label, value}], buttons?: [...] }) */
  window.zhiye.feishu = {
    sendCard: async function (opts) {
      return call('POST', '/feishu/send-card', opts || {});
    },
  };
  /* 飞书多维表格安全代理读写（免后端、免开云服务、仅限访问工作区已绑定的表格连接器，密钥与个人 OAuth 令牌绝不暴露前端）：
     list(connectorId?, { pageSize?, pageToken? }) / create(connectorId, fields) / update(connectorId, recordId, fields) */
  window.zhiye.bitable = {
    list: async function (connectorIdOrOpts, opts) {
      var body = {};
      if (connectorIdOrOpts && typeof connectorIdOrOpts === 'object') {
        body = Object.assign({}, connectorIdOrOpts);
      } else {
        body = Object.assign({}, opts || {});
        if (typeof connectorIdOrOpts === 'string' && connectorIdOrOpts) body.connectorId = connectorIdOrOpts;
      }
      return call('POST', '/feishu/bitable/list', body);
    },
    create: async function (connectorIdOrOpts, fields) {
      var body = {};
      if (connectorIdOrOpts && typeof connectorIdOrOpts === 'object' && fields === undefined) {
        body = Object.assign({}, connectorIdOrOpts);
      } else {
        body = { connectorId: connectorIdOrOpts || '', fields: fields || {} };
      }
      return call('POST', '/feishu/bitable/create', body);
    },
    update: async function (connectorIdOrOpts, recordId, fields) {
      var body = {};
      if (connectorIdOrOpts && typeof connectorIdOrOpts === 'object' && recordId === undefined) {
        body = Object.assign({}, connectorIdOrOpts);
      } else {
        body = { connectorId: connectorIdOrOpts || '', recordId: recordId || '', fields: fields || {} };
      }
      return call('POST', '/feishu/bitable/update', body);
    },
  };
  /* 应用内悬浮 AI 助手扩展口：高级应用可主动注册结构化上下文提供器，或以代码唤起助手提问 */
  var assistantProviders = [];
  window.__ZHIYE_ASSISTANT_HOOKS__ = {
    providers: assistantProviders,
    controller: null,
  };
  window.zhiye.assistant = {
    registerContext: function (provider) {
      if (typeof provider === 'function' && assistantProviders.indexOf(provider) < 0) {
        assistantProviders.push(provider);
      }
      return function unregister() {
        var idx = assistantProviders.indexOf(provider);
        if (idx >= 0) assistantProviders.splice(idx, 1);
      };
    },
    open: function (prompt) {
      var ctrl = window.__ZHIYE_ASSISTANT_HOOKS__ && window.__ZHIYE_ASSISTANT_HOOKS__.controller;
      if (ctrl && typeof ctrl.open === 'function') ctrl.open(prompt);
    },
    close: function () {
      var ctrl = window.__ZHIYE_ASSISTANT_HOOKS__ && window.__ZHIYE_ASSISTANT_HOOKS__.controller;
      if (ctrl && typeof ctrl.close === 'function') ctrl.close();
    },
  };
  var storage = {
    upload: function (path, data) {
      var payload = typeof data === 'string' ? new Blob([data], { type: 'text/plain;charset=utf-8' })
        : (ArrayBuffer.isView(data) ? new Blob([data]) : data);
      return call('POST', '/storage?path=' + encodeURIComponent(path), payload);
    },
    uploadFile: function (file, path) {
      var form = new FormData();
      form.append('file', file);
      var name = path || file.name || 'file';
      return call('POST', '/storage/upload?path=' + encodeURIComponent(name), form);
    },
    /** 返回可直接给 img/a 用的 blob URL */
    download: async function (path) {
      var res = await fetch(cfg.api + '/storage?path=' + encodeURIComponent(path), {
        headers: cfg.token ? { Authorization: 'Bearer ' + cfg.token } : {},
        credentials: site ? 'same-origin' : 'omit',
      });
      if (!res.ok) {
        var errMsg = res.status === 404 ? '文件不存在' : ('下载失败（' + res.status + '）');
        try {
          var errData = JSON.parse(await res.text());
          if (errData && errData.message) errMsg = errData.message;
        } catch (e) { /* 非 JSON 响应体 */ }
        var err = new Error(errMsg);
        err.status = res.status;
        throw err;
      }
      return URL.createObjectURL(await res.blob());
    },
    list: function () { return call('GET', '/storage'); },
    remove: function (path) { return call('DELETE', '/storage?path=' + encodeURIComponent(path)); },
  };
  window.zhiye.storage = storage;
  if (cfg.cloud === false || (!site && !cfg.token)) {
    window.zhiye.cloud = { appId: cfg.appId, storage: storage };
    return;
  }
  window.zhiye.cloud = {
    appId: cfg.appId,
    db: {
      /** 列表：{limit, offset, order: 'id'|'-col'|多列（逗号分隔、每列可加 '-' 前缀，如 '-report_date,line'）, after, 字段: 值, 字段__gte/__lte/__gt/__lt/__ne/__like/__in} → {rows, total, next} */
      list: function (table, params) { return call('GET', '/db/' + encodeURIComponent(table) + qs(params)); },
      get: function (table, id) { return call('GET', '/db/' + encodeURIComponent(table) + '/' + encodeURIComponent(id)); },
      insert: function (table, row) { return call('POST', '/db/' + encodeURIComponent(table), row); },
      update: function (table, id, row) { return call('PATCH', '/db/' + encodeURIComponent(table) + '/' + encodeURIComponent(id), row); },
      remove: function (table, id) { return call('DELETE', '/db/' + encodeURIComponent(table) + '/' + encodeURIComponent(id)); },
      /** 原子加减（库存、计数）：opts = {min, max}，越界时报错不改 */
      increment: function (table, id, column, delta, opts) {
        return call('POST', '/db/' + encodeURIComponent(table) + '/' + encodeURIComponent(id) + '/increment', Object.assign({ column: column, delta: delta }, opts || {}));
      },
      /** 聚合：{groupBy:[列], count:true, sum:[列], avg:[列], min:[列], max:[列], where:{同 list 的过滤}} → 行数组 */
      aggregate: async function (table, spec) {
        var out = await call('POST', '/db/' + encodeURIComponent(table) + '/aggregate', spec || {});
        return out ? out.rows : [];
      },
    },
    storage: storage,
  };
})();
