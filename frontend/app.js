'use strict';
const app = document.querySelector('#app');
const nav = document.querySelector('#nav');
const session = document.querySelector('#session');
const dialog = document.querySelector('#dialog');
const notice = document.querySelector('#notice');
let token = sessionStorage.getItem('tokenhub.jwt');
let current = '概览';
let view = 0;
let noticeTimer;
const pendingOrders = new Map();
const statuses = {WAIT_PAY:'待支付', USER_CANCELLED:'已取消', TIMEOUT_CANCELLED:'超时关闭', PAID:'已支付', GRANTING:'发放中', GRANTED:'已到账', COMPLETED:'已完成'};

function el(tag, value, className) {
  const node = document.createElement(tag);
  if (value !== undefined) node.textContent = value;
  if (className) node.className = className;
  return node;
}

function say(message) {
  clearTimeout(noticeTimer);
  notice.textContent = message;
  noticeTimer = setTimeout(() => { notice.textContent = ''; }, 5500);
}

async function api(path, {method = 'GET', body, key, credential = token} = {}) {
  const headers = {};
  if (credential) headers.Authorization = 'Bearer ' + credential;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (key) headers['Idempotency-Key'] = key;
  const response = await fetch(path, {method, headers, body: body === undefined ? undefined : JSON.stringify(body)});
  const payload = JSON.parse(await response.text(), (field, value, context) => {
    if (typeof value === 'number' && Number.isInteger(value) && !Number.isSafeInteger(value)) {
      if (!context?.source) throw Error('请使用最新版 Chrome 或 Edge，以准确读取长整型编号。');
      return context.source;
    }
    return value;
  });
  if (response.status === 401 && credential && credential === token) {
    setToken(null);
    open('登录');
    say('登录已过期，请重新登录。');
  }
  if (!response.ok || (payload.code && payload.code !== 'OK')) {
    throw Error(payload.error?.message || payload.message || '请求失败（' + response.status + '）');
  }
  return Object.hasOwn(payload, 'data') ? payload.data : payload;
}

function setToken(value) {
  token = value;
  pendingOrders.clear();
  if (value) sessionStorage.setItem('tokenhub.jwt', value);
  else sessionStorage.removeItem('tokenhub.jwt');
  session.textContent = value ? '退出登录' : '登录';
}

function button(label, action, primary = false) {
  const node = el('button', label, 'btn' + (primary ? ' primary' : ''));
  node.type = 'button';
  node.onclick = () => run(node, action);
  return node;
}

async function run(control, action) {
  control.disabled = true;
  try { await action(); }
  catch (error) { say(error.message); }
  finally { control.disabled = false; }
}

function confirmAction(title, text, label) {
  document.querySelector('#dialog-title').textContent = title;
  document.querySelector('#dialog-copy').textContent = text;
  document.querySelector('#confirm').textContent = label;
  dialog.returnValue = '';
  return new Promise(resolve => {
    dialog.addEventListener('close', () => resolve(dialog.returnValue === 'confirm'), {once:true});
    dialog.showModal();
  });
}

function card(...nodes) {
  const result = el('article', undefined, 'card');
  result.append(...nodes);
  return result;
}

function field(label, options = {}) {
  const input = Object.assign(el('input'), options);
  const wrapper = el('label', label, 'stack');
  wrapper.append(input);
  return [wrapper, input];
}

function form(container, fields, label, submit) {
  const node = el('form', undefined, 'stack');
  const control = el('button', label, 'btn primary');
  node.append(...fields, control);
  node.onsubmit = event => {
    event.preventDefault();
    run(control, submit);
  };
  container.append(card(node));
}

function format(value) {
  return BigInt(value).toLocaleString('zh-CN');
}

function keyId() {
  return crypto.randomUUID();
}

function packageCards(container, packages) {
  if (!packages.length) { container.append(card(el('p', '没有匹配的套餐。'))); return; }
  const grid = el('div', undefined, 'grid');
  for (const item of packages) {
    const purchase = button('创建订单', async () => {
      if (!token) { open('登录'); return; }
      if (!await confirmAction('创建订单', item.name + ' · ¥' + item.price, '创建订单')) return;
      const id = String(item.id);
      const key = pendingOrders.get(id) ?? keyId();
      pendingOrders.set(id, key);
      const order = await api('/api/orders', {method:'POST', key, body:{packageId:item.id}});
      pendingOrders.delete(id);
      open('我的订单', String(order.id));
    });
    const row = el('div', undefined, 'row');
    row.append(el('strong', '¥' + item.price, 'price'), purchase);
    grid.append(card(el('span', item.modelCode.slice(0, 1).toUpperCase(), 'model-icon'),
      el('h3', item.name), el('p', item.modelCode + ' · ' + format(item.tokenAmount) + ' Tokens', 'muted'),
      el('p', item.description || '', 'muted'), row));
  }
  container.append(grid);
}

const pageLoads = new WeakMap();

async function paged(container, path, draw, page = 1, size = 9) {
  const load = Symbol();
  pageLoads.set(container, load);
  const output = el('div', undefined, 'stack');
  const result = await api(path + (path.includes('?') ? '&' : '?') + 'page=' + page + '&size=' + size);
  if (pageLoads.get(container) !== load) return;
  const lastPage = Math.max(1, Math.ceil(result.total / result.size));
  if (page > lastPage) return paged(container, path, draw, lastPage, size);
  draw(output, result.records);
  const bar = el('div', undefined, 'row');
  const prev = button('上一页', () => paged(container, path, draw, page - 1, size));
  const next = button('下一页', () => paged(container, path, draw, page + 1, size));
  prev.disabled = page <= 1;
  next.disabled = page >= lastPage;
  bar.append(prev, el('span', '第 ' + page + ' / ' + lastPage + ' 页 · 共 ' + result.total + ' 条'), next);
  output.append(bar);
  container.replaceChildren(output);
}

const screens = {
  async '概览'(content) {
    const hero = el('section', undefined, 'hero');
    hero.append(el('h2','模型额度与调用管理'), el('p','购买模型额度、查看到账情况，再创建调用凭证。'),
      button('浏览套餐 →', () => open('Token 套餐')));
    content.append(hero, el('h2', '推荐套餐', 'section'));
    const result = await api('/api/packages?size=3');
    packageCards(content, result.records);
  },
  async 'Token 套餐'(content, keyword) {
    const [label, input] = field('套餐或模型关键词', {type:'search', placeholder:'例如 GPT'});
    const output = el('div', undefined, 'stack');
    const search = () => paged(output, '/api/packages/search?keyword=' + encodeURIComponent(input.value.trim()), packageCards, 1, 3);
    form(content, [label], '搜索套餐', search);
    content.append(output);
    if (keyword) {
      input.value = keyword;
      await search();
    } else await paged(output, '/api/packages', packageCards, 1, 3);
  },
  async '登录'(content) {
    const [userLabel, user] = field('用户名', {required:true, autocomplete:'username'});
    const [passLabel, pass] = field('密码', {required:true, type:'password', autocomplete:'current-password'});
    form(content, [userLabel, passLabel], '登录', async () => {
      const data = await api('/api/auth/login', {method:'POST', credential:null, body:{username:user.value.trim(), password:pass.value}});
      setToken(data.accessToken);
      open('概览');
    });
  },
  async '我的订单'(content, initialId) {
    const [label, input] = field('订单 ID', {required:true, pattern:'[0-9]+', inputMode:'numeric'});
    const output = el('div', undefined, 'stack');
    async function load() {
      output.replaceChildren();
      const order = await api('/api/orders/' + input.value.trim());
      const row = card(el('h3', order.orderNo), el('p','订单 ID ' + order.id + ' · ' + (statuses[order.status] ?? order.status)),
        el('p','¥' + order.payPrice + ' · ' + format(order.tokenAmount) + ' Tokens'));
      const actions = el('div', undefined, 'section');
      actions.append(button('刷新状态', load));
      if (order.status === 'WAIT_PAY') {
        for (const [action, label] of [['pay','确认支付'],['cancel','取消订单']]) {
          actions.append(button(label, async () => {
            if (!await confirmAction(label, '订单 ' + order.orderNo, label)) return;
            await api('/api/orders/' + order.id + '/' + action, {method:'POST'});
            await load();
          }, action === 'pay'));
        }
      }
      row.append(actions);
      output.replaceChildren(row);
    }
    form(content, [label], '查询订单', load);
    content.append(output);
    const history = el('div');
    content.append(el('h2', '订单记录', 'section'), history);
    if (initialId) { input.value = initialId; await load(); }
    await paged(history, '/api/orders', (target, rows) => {
      if (!rows.length) target.append(card(el('p', '暂无订单。')));
      for (const order of rows) target.append(card(el('strong', order.orderNo),
        el('p', (statuses[order.status] ?? order.status) + ' · ¥' + order.payPrice),
        button('查看订单', async () => {
          input.value = String(order.id);
          await load();
          output.scrollIntoView({block:'nearest'});
        })));
    });
  },
  async 'Token 钱包'(content) {
    const wallets = await api('/api/wallet');
    const grid = el('div', undefined, 'grid');
    for (const wallet of wallets) grid.append(card(el('h3', wallet.modelCode),
      el('p', '可用 ' + format(wallet.availableToken) + ' Tokens'), el('p', '冻结 ' + format(wallet.frozenToken) + ' Tokens','muted')));
    content.append(wallets.length ? grid : card(el('p','暂无模型余额。')), el('h2','额度流水','section'));
    const output = el('div');
    content.append(output);
    await paged(output, '/api/wallet/ledger', (target, rows) => {
      if (!rows.length) target.append(card(el('p','暂无流水。')));
      for (const entry of rows) target.append(card(el('strong', entry.modelCode + ' · ' + entry.type),
        el('p', format(entry.amount) + ' Tokens · 变动后余额 ' + format(entry.balanceAfter)), el('p', entry.createdAt,'muted')));
    });
  },
  async 'API Key'(content) {
    const [nameLabel, name] = field('Key 名称', {required:true});
    const [modelLabel, models] = field('允许调用的模型（逗号分隔）', {required:true, placeholder:'gpt-4o-mini'});
    const secret = el('div');
    const output = el('div', undefined, 'stack');
    async function load() {
      const keys = await api('/api/api-keys');
      output.replaceChildren();
      if (!keys.length) output.append(card(el('p','暂无 API Key。')));
      for (const key of keys) {
        const usage = el('p');
        const row = card(el('h3', key.name), el('p', key.keyPrefix + '… · ' + (key.status === 1 ? '有效' : '已撤销')),
          el('p', key.allowedModels.join('、'), 'muted'), usage);
        const actions = el('div', undefined, 'section');
        actions.append(button('最近 7 天用量', async () => {
          const data = await api('/api/api-keys/' + key.id + '/usage');
          usage.textContent = data.requestCount + ' 次调用 · ' + format(data.settledTokens) + ' Tokens';
        }));
        if (key.status === 1) actions.append(button('撤销', async () => {
          if (!await confirmAction('撤销 API Key', key.name, '撤销')) return;
          await api('/api/api-keys/' + key.id, {method:'DELETE'});
          secret.replaceChildren();
          await load();
        }));
        row.append(actions);
        output.append(row);
      }
    }
    form(content, [nameLabel, modelLabel], '创建 API Key', async () => {
      const allowedModels = models.value.split(',').map(model => model.trim()).filter(Boolean);
      if (!allowedModels.length || !name.value.trim()) throw Error('请输入名称和至少一个模型。');
      const created = await api('/api/api-keys', {method:'POST', body:{name:name.value.trim(), allowedModels}});
      const key = el('code', created.key);
      key.style.overflowWrap = 'anywhere';
      secret.replaceChildren(card(el('p','请立即保存。完整 Key 仅显示一次。'), key));
      name.value = '';
      await load();
    });
    content.append(secret, output);
    await load();
  },
  async '秒杀'(content) {
    const banner = el('section', undefined, 'hero');
    banner.append(el('p', '限时活动 · 展示'), el('h2', '精选模型额度，限时优惠'),
      el('p', '活动页面展示示例套餐，了解秒杀购买流程。'));
    const activity = card();
    activity.classList.add('seckill-card');
    const tag = el('span', '活动展示', 'seckill-tag');
    const title = el('h2', 'DeepSeek Flash 开发包');
    const description = el('p', 'deepseek-flash · 1,000,000 Tokens', 'muted');
    const details = el('p', '适合日常开发、代码补全与原型验证。', 'muted');
    const price = el('div', undefined, 'seckill-price');
    price.append(el('strong', '¥9.90'), el('del', '¥19.90'));
    const action = button('体验秒杀流程', async () => {
      const confirmed = await confirmAction('秒杀活动展示',
        '这是前端模拟活动。确认后可查看示例结果。', '确认体验');
      if (confirmed) {
        result.textContent = '示例结果：秒杀请求已提交。实际活动开始后可参与真实秒杀。';
      }
    }, true);
    const result = el('p', '', 'seckill-result');
    result.setAttribute('role', 'status');
    activity.append(tag, title, description, details, price, action, result);
    content.append(banner, activity);
  }
};

async function open(screen, value) {
  current = !token && !['概览','Token 套餐','登录'].includes(screen) ? '登录' : screen;
  const request = ++view;
  nav.replaceChildren();
  for (const name of Object.keys(screens).filter(name => name !== '登录')) {
    const entry = button(name, () => open(name));
    if (name === current) entry.setAttribute('aria-current', 'page');
    nav.append(entry);
  }
  const content = el('div', undefined, 'stack');
  app.replaceChildren(el('h1', current, 'title'), content);
  try { await screens[current](content, value); }
  catch (error) {
    if (request === view) content.append(card(el('p',error.message), button('重试', () => open(screen, value))));
  }
}

function mountGuide() {
  const ball = document.querySelector('#guide-ball');
  const panel = document.querySelector('#guide-panel');
  const close = document.querySelector('#guide-close');
  const log = document.querySelector('#guide-log');
  const form = document.querySelector('#guide-form');
  const input = document.querySelector('#guide-input');
  const send = form.querySelector('button');
  const turns = [];
  const gap = 8;
  let drag;
  let moved = false;
  let position;
  const clamp = (value, max) => Math.max(gap, Math.min(value, max - gap));

  function layout() {
    if (position) {
      position.x = clamp(position.x, innerWidth - ball.offsetWidth);
      position.y = clamp(position.y, innerHeight - ball.offsetHeight);
      Object.assign(ball.style, {left:position.x + 'px', top:position.y + 'px', right:'auto', bottom:'auto'});
    }
    if (panel.hidden) return;
    const anchor = ball.getBoundingClientRect();
    const width = panel.offsetWidth;
    const height = panel.offsetHeight;
    const above = anchor.top > innerHeight - anchor.bottom;
    const preferredY = above ? anchor.top - height - gap : anchor.bottom + gap;
    let x = anchor.right - width;
    if (preferredY < gap || preferredY + height > innerHeight - gap) {
      x = anchor.left >= width + gap * 2 ? anchor.left - width - gap :
        anchor.right + width + gap * 2 <= innerWidth ? anchor.right + gap : x;
    }
    panel.style.left = clamp(x, innerWidth - width) + 'px';
    panel.style.top = clamp(preferredY, innerHeight - height) + 'px';
  }

  function toggle(expand) {
    panel.hidden = !expand;
    ball.setAttribute('aria-expanded', String(expand));
    if (expand) { layout(); input.focus(); }
    else ball.focus();
  }

  ball.addEventListener('pointerdown', event => {
    if (!event.isPrimary || event.button !== 0) return;
    moved = false;
    const rect = ball.getBoundingClientRect();
    drag = {id:event.pointerId, x:event.clientX, y:event.clientY, left:rect.left, top:rect.top};
    ball.setPointerCapture(event.pointerId);
  });
  ball.addEventListener('pointermove', event => {
    if (drag?.id !== event.pointerId) return;
    const dx = event.clientX - drag.x;
    const dy = event.clientY - drag.y;
    if (!moved && Math.hypot(dx, dy) < 5) return;
    moved = true;
    position = {x:drag.left + dx, y:drag.top + dy};
    layout();
  });
  ball.addEventListener('lostpointercapture', () => { drag = undefined; });
  ball.addEventListener('click', event => {
    if (!moved || event.detail === 0) toggle(panel.hidden);
    moved = false;
  });
  close.onclick = () => toggle(false);
  panel.addEventListener('keydown', event => {
    if (event.key === 'Escape') toggle(false);
  });
  window.addEventListener('resize', layout);

  function message(text, fromUser = false) {
    const node = el('p', text, 'guide-message' + (fromUser ? ' user' : ''));
    log.append(node);
    log.scrollTop = log.scrollHeight;
    return node;
  }

  form.onsubmit = async event => {
    event.preventDefault();
    const text = input.value.trim();
    if (!text || send.disabled) return;
    input.value = '';
    send.disabled = true;
    message(text, true);
    const reply = message('正在查找适合的套餐…');
    try {
      const requirement = [...turns.slice(-3), text].join('\n');
      const data = await api('/ai/recommend', {method:'POST', body:{requirement}});
      turns.push(text);
      reply.textContent = data.needsClarification ? data.clarificationQuestion : data.recommendation;
      if (data.candidates?.length) {
        const recommendations = el('div', undefined, 'stack');
        for (const item of data.candidates) {
          recommendations.append(button(item.name + ' · ¥' + item.price, () => {
            toggle(false);
            open('Token 套餐', item.name);
          }));
        }
        log.append(recommendations);
      }
    } catch (error) {
      reply.textContent = '暂时无法获取推荐。' + error.message;
      if (!input.value) input.value = text;
    } finally {
      send.disabled = false;
      log.scrollTop = log.scrollHeight;
    }
  };
}

session.textContent = token ? '退出登录' : '登录';
session.onclick = () => {
  if (token) { setToken(null); open('概览'); }
  else open('登录');
};
if (location.protocol === 'file:') {
  app.replaceChildren(card(el('h1','TokenHub 控制台'), el('p','请启动 Spring Boot 后打开控制台。'),
    Object.assign(el('a','打开本地控制台'), {href:'http://localhost:8080/console/index.html'})));
} else {
  mountGuide();
  open('概览');
}
