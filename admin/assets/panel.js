/* BabyOnTV 家长管理面板 — 极简 3 页（控制 / 规则 / 设置），零依赖 ES5 */
(function () {
  'use strict';

  var TOKEN_KEY = 'botv_admin_token';
  var SUBJECTS = ['识字', '英语', '书写'];
  var NAV = [
    { id: 'control', label: '控制' },
    { id: 'rules', label: '规则' },
    { id: 'settings', label: '设置' }
  ];

  var app = {
    token: '',
    page: 'control',
    hello: null,
    state: null,
    device: null
  };

  function loadToken() {
    try { return window.localStorage.getItem(TOKEN_KEY) || ''; } catch (e) { return ''; }
  }
  function saveToken(t) {
    app.token = t || '';
    try {
      if (t) window.localStorage.setItem(TOKEN_KEY, t);
      else window.localStorage.removeItem(TOKEN_KEY);
    } catch (e) {}
  }

  function el(tag, attrs, children) {
    var node = document.createElement(tag);
    if (attrs) {
      Object.keys(attrs).forEach(function (k) {
        var v = attrs[k];
        if (v === undefined || v === null || v === false) return;
        if (k === 'class') node.className = v;
        else if (k === 'checked' || k === 'disabled' || k === 'value') node[k] = v;
        else if (k.indexOf('on') === 0 && typeof v === 'function') node.addEventListener(k.slice(2).toLowerCase(), v);
        else node.setAttribute(k, v === true ? '' : String(v));
      });
    }
    if (children) {
      children.forEach(function (c) {
        if (c === undefined || c === null || c === false) return;
        node.appendChild(typeof c === 'string' || typeof c === 'number' ? document.createTextNode(String(c)) : c);
      });
    }
    return node;
  }

  function toast(msg, kind) {
    var host = document.getElementById('toasts');
    if (!host) return;
    var item = el('div', { class: 'toast ' + (kind || '') }, [msg]);
    host.appendChild(item);
    setTimeout(function () {
      item.className = 'toast out ' + (kind || '');
      setTimeout(function () { if (item.parentNode) item.parentNode.removeChild(item); }, 220);
    }, 2400);
  }

  function apiError(status, message) {
    var e = new Error(message || ('请求失败（' + status + '）'));
    e.status = status;
    return e;
  }

  function request(method, path, body, opts) {
    opts = opts || {};
    var headers = { 'Content-Type': 'application/json' };
    if (app.token) headers['X-Admin-Token'] = app.token;
    return fetch(window.location.origin + path, {
      method: method,
      headers: headers,
      body: body === undefined ? undefined : JSON.stringify(body)
    }).then(function (res) {
      var ct = (res.headers && res.headers.get('content-type')) || '';
      if (ct.indexOf('json') < 0) {
        return res.text().then(function () { throw apiError(res.status, '设备返回了非预期内容'); });
      }
      return res.json().then(function (data) {
        if (res.status === 401) {
          var msg = (data && data.message) || '登录已过期，请重新输入管理密码';
          if (!opts.noAuthRedirect) { saveToken(''); renderLogin(msg); }
          throw apiError(401, msg);
        }
        if (!res.ok || (data && data.error)) {
          throw apiError(res.status, (data && data.message) || ('请求失败（' + res.status + '）'));
        }
        return data;
      });
    }, function () {
      throw apiError(0, '连接设备失败，请确认手机与电视在同一 Wi-Fi');
    });
  }

  function get(p) { return request('GET', p); }
  function put(p, b) { return request('PUT', p, b); }
  function post(p, b) { return request('POST', p, b === undefined ? {} : b); }

  /* ==================== 登录页 ==================== */

  function renderLogin(errMsg) {
    var root = document.getElementById('root');
    root.innerHTML = '';
    var input = el('input', { class: 'input', type: 'password', placeholder: '请输入管理密码', autocomplete: 'current-password' });
    var remember = el('input', { type: 'checkbox', checked: true });
    var err = el('div', { class: 'form-err' }, [errMsg || '']);
    var submit = el('button', { class: 'btn primary block', type: 'submit' }, ['进入家长管理']);

    var form = el('form', {
      class: 'login-form',
      onsubmit: function (e) {
        e.preventDefault();
        var pass = input.value;
        if (!pass) { err.textContent = '请输入管理密码'; return; }
        submit.disabled = true;
        submit.textContent = '验证中…';
        err.textContent = '';
        request('POST', '/api/auth', { passphrase: pass, remember: !!remember.checked }, { noAuthRedirect: true })
          .then(function (d) {
            saveToken(d.token);
            mountShell();
          }, function (e2) {
            submit.disabled = false;
            submit.textContent = '进入家长管理';
            err.textContent = e2.message || '密码错误';
            input.value = '';
            input.focus();
          });
      }
    }, [
      el('div', { class: 'field' }, [el('label', { class: 'label' }, ['管理密码']), input]),
      el('label', { class: 'check-row' }, [remember, el('span', {}, ['30 天内免输密码'])]),
      err,
      submit
    ]);

    var sub = app.hello ? ((app.hello.name || '这台设备') + ' · v' + (app.hello.version || '')) : '局域网本地管理';
    root.appendChild(el('div', { class: 'login-wrap' }, [
      el('div', { class: 'login-card' }, [
        el('div', { class: 'login-head' }, [
          el('img', { class: 'login-logo', src: './assets/logo.png', alt: '' }),
          el('h1', { class: 'login-title' }, ['宝宝请听题']),
          el('div', { class: 'login-sub' }, [sub])
        ]),
        form
      ])
    ]));
    setTimeout(function () { try { input.focus(); } catch (e) {} }, 30);
  }

  /* ==================== 主框架（3 页） ==================== */

  function mountShell() {
    var root = document.getElementById('root');
    root.innerHTML = '';

    var navList = el('nav', { class: 'nav' });
    NAV.forEach(function (item) {
      navList.appendChild(el('button', {
        type: 'button',
        class: 'nav-item' + (app.page === item.id ? ' active' : ''),
        'data-page': item.id,
        onclick: function () { navigate(item.id); }
      }, [item.label]));
    });

    var foot = el('div', { class: 'side-foot' }, [
      el('div', { class: 'side-meta' }, [
        (app.hello && app.hello.name) || '宝宝请听题',
        ' · v' + ((app.hello && app.hello.version) || '')
      ]),
      el('button', {
        type: 'button',
        class: 'btn ghost sm',
        onclick: function () {
          post('/api/logout', {}).then(function () {}, function () {}).then(function () {
            saveToken('');
            renderLogin('');
          });
        }
      }, ['退出登录'])
    ]);

    var sidebar = el('aside', { class: 'sidebar' }, [
      el('div', { class: 'brand' }, [
        el('img', { class: 'brand-logo', src: './assets/logo.png', alt: '' }),
        el('span', { class: 'brand-name' }, ['宝宝请听题'])
      ]),
      navList,
      foot
    ]);

    var mobileNav = el('div', { class: 'mobile-nav' });
    NAV.forEach(function (item) {
      mobileNav.appendChild(el('button', {
        type: 'button',
        class: 'chip' + (app.page === item.id ? ' active' : ''),
        'data-page': item.id,
        onclick: function () { navigate(item.id); }
      }, [item.label]));
    });
    mobileNav.appendChild(el('button', {
      type: 'button',
      class: 'chip logout-chip',
      onclick: function () {
        post('/api/logout', {}).then(function () {}, function () {}).then(function () {
          saveToken('');
          renderLogin('');
        });
      }
    }, ['退出']));

    var main = el('main', { class: 'main', id: 'main' });
    root.appendChild(el('div', { class: 'shell' }, [sidebar, el('div', { class: 'content-wrap' }, [mobileNav, main])]));
    root.appendChild(el('div', { class: 'toasts', id: 'toasts' }));
    renderPage();
  }

  function navigate(page) {
    app.page = page;
    Array.prototype.forEach.call(document.querySelectorAll('[data-page]'), function (btn) {
      var active = btn.getAttribute('data-page') === page;
      if (btn.classList.contains('nav-item')) btn.className = 'nav-item' + (active ? ' active' : '');
      if (btn.classList.contains('chip')) btn.className = 'chip' + (active ? ' active' : '');
    });
    renderPage();
  }

  function renderPage() {
    var host = document.getElementById('main');
    if (!host) return;
    host.innerHTML = '<div class="card"><div class="card-b"><div class="muted">加载中…</div></div></div>';
    if (app.page === 'control') loadControl(host);
    else if (app.page === 'rules') loadRules(host);
    else loadSettings(host);
  }

  /* ==================== 页面 1：控制 ==================== */

  function statusSummary(st) {
    if (!st) return { title: '读取中', desc: '' };
    if (st.free) {
      if (st.override && st.override.mode === 'indefinite') return { title: '管控已关闭', desc: '当前不限制观看时间，随时可点「恢复规则」。' };
      if (st.override && st.override.mode === 'unlock') return { title: '临时解锁中', desc: '家长已临时放行，到期后自动恢复管控。' };
      return { title: '自由时段', desc: '当前处于自由使用时段，不限制观看时间。' };
    }
    if (st.reason === 'locked') return { title: '已手动锁定', desc: '电视已锁定，点击解锁或恢复规则即可解除。' };
    if (st.reason === 'quota') return { title: '今日时长已用完', desc: '今天已达到设定上限，可临时解锁放行。' };
    if (st.reason === 'schedule') return { title: '非允许观看时段', desc: '当前不在设定的可用时间内。' };
    if (st.reason === 'rounds') return { title: '今日任务已完成', desc: '今天的答题组数已全部完成。' };
    if (st.remainingSeconds > 0 || st.freeQuotaSeconds > 0) return { title: '正常观看中', desc: '余额用完后会自动弹出题目。' };
    return { title: '等待答题解锁', desc: '答对题目即可获得观看时间。' };
  }

  function loadControl(host, notifyRefreshed) {
    get('/api/state').then(function (data) {
      if (notifyRefreshed) toast('已刷新', 'ok');
      app.state = data;
      host.innerHTML = '';
      var st = data.learning || {};
      var cfg = data.config || {};
      var today = data.today || {};
      var info = statusSummary(st);
      var remMin = Math.ceil(((st.remainingSeconds || 0) + (st.freeQuotaSeconds || 0)) / 60);
      var usedMin = Math.round(today.usedMinutes || st.usedMinutes || 0);
      var dailyMin = cfg.dailyMinutes || 40;
      var pct = dailyMin >= 480 ? 0 : Math.min(100, Math.round(usedMin * 100 / Math.max(1, dailyMin)));
      var answered = today.answered || 0;
      var acc = answered > 0 ? Math.round((today.correct || 0) * 100 / answered) + '%' : '—';

      function remote(action, minutes, tip) {
        post('/api/remote', { action: action, minutes: minutes || 0 }).then(function () {
          toast(tip, 'ok');
          loadControl(host);
        }, function (e) { toast(e.message, 'bad'); });
      }

      host.appendChild(el('div', { class: 'page-h', style: 'display:flex;align-items:center;justify-content:space-between;gap:12px;' }, [
        el('div', {}, [
          el('h1', { class: 'page-title' }, ['控制']),
          el('div', { class: 'page-sub' }, ['查看设备状态并一键管控'])
        ]),
        el('button', { type: 'button', class: 'btn ghost', onclick: function () { loadControl(host, true); } }, ['刷新'])
      ]));

      host.appendChild(el('div', { class: 'card hero' }, [
        el('div', { class: 'card-b' }, [
          el('div', { class: 'hero-top' }, [
            el('div', {}, [
              el('div', { class: 'kicker' }, ['当前状态']),
              el('div', { class: 'hero-title' }, [info.title]),
              el('div', { class: 'muted' }, [info.desc])
            ]),
            el('div', { class: 'hero-num' }, [
              el('div', { class: 'kicker' }, ['剩余可用']),
              el('div', { class: 'big-num' }, [st.free ? '放行中' : (remMin + ' 分钟')])
            ])
          ]),
          el('div', { class: 'bar-wrap' }, [
            el('div', { class: 'bar-track' }, [el('div', { class: 'bar-fill', style: 'width:' + pct + '%' })]),
            el('div', { class: 'muted sm' }, ['今日已用 ' + usedMin + ' 分钟 / ' + (dailyMin >= 480 ? '不限' : (dailyMin + ' 分钟'))])
          ]),
          el('div', { class: 'btn-row' }, [
            el('button', { type: 'button', class: 'btn primary', onclick: function () { remote('unlock', 30, '已解锁 30 分钟'); } }, ['解锁 30 分钟']),
            el('button', { type: 'button', class: 'btn', onclick: function () { remote('unlock', 60, '已解锁 60 分钟'); } }, ['解锁 60 分钟']),
            el('button', { type: 'button', class: 'btn danger', onclick: function () { remote('lock', 0, '已立即锁定'); } }, ['立即锁定']),
            el('button', { type: 'button', class: 'btn ghost', onclick: function () { remote('cancel', 0, '已恢复规则'); } }, ['恢复规则']),
            el('button', { type: 'button', class: 'btn ghost', onclick: function () { remote('indefinite', 0, '已关闭管控'); } }, ['关闭管控'])
          ])
        ])
      ]));

      host.appendChild(el('div', { class: 'stats-3' }, [
        statCard('今日已用', usedMin + ' 分'),
        statCard('今日答题', answered + ' 题'),
        statCard('正确率', acc)
      ]));
    }, function (e) {
      host.innerHTML = '';
      host.appendChild(errorCard(e, function () { loadControl(host); }));
    });
  }

  function statCard(label, val) {
    return el('div', { class: 'card' }, [
      el('div', { class: 'card-b stat-b' }, [
        el('div', { class: 'stat-val' }, [val]),
        el('div', { class: 'stat-label' }, [label])
      ])
    ]);
  }

  /* ==================== 页面 2：规则 ==================== */

  function loadRules(host) {
    get('/api/state').then(function (data) {
      app.state = data;
      var c = data.config || {};
      host.innerHTML = '';

      var activeSubjects = (c.quizSubjects && c.quizSubjects.length) ? c.quizSubjects.slice() : SUBJECTS.slice();
      var subjChecks = {};

      var subjWrap = el('div', { class: 'btn-row' });
      SUBJECTS.forEach(function (s) {
        var cb = el('input', { type: 'checkbox', checked: activeSubjects.indexOf(s) >= 0 });
        subjChecks[s] = cb;
        subjWrap.appendChild(el('label', { class: 'pill-check' }, [cb, el('span', {}, [s])]));
      });

      var ttsCb = el('input', { type: 'checkbox', checked: c.ttsEnabled !== false });
      var qPerRound = el('input', { class: 'input', type: 'number', min: 1, max: 30, value: c.questionsPerRound || 5 });
      var sessMin = el('input', { class: 'input', type: 'number', min: 1, max: 120, value: c.sessionMinutes || 10 });
      var dailyMin = el('input', { class: 'input', type: 'number', min: 1, max: 480, value: c.dailyMinutes || 40 });

      var allDayCb = el('input', { type: 'checkbox', checked: c.allDay !== false });
      var winStart = el('input', { class: 'input', type: 'time', value: c.windowStart || '08:00' });
      var winEnd = el('input', { class: 'input', type: 'time', value: c.windowEnd || '21:00' });
      var winRow = el('div', { class: 'grid-2' }, [
        el('div', { class: 'field' }, [el('label', { class: 'label' }, ['开始时间']), winStart]),
        el('div', { class: 'field' }, [el('label', { class: 'label' }, ['结束时间']), winEnd])
      ]);
      function syncWinVis() { winRow.style.display = allDayCb.checked ? 'none' : ''; }
      allDayCb.addEventListener('change', syncWinVis);
      syncWinVis();

      var saveBtn = el('button', {
        type: 'button',
        class: 'btn primary',
        onclick: function () {
          var chosen = SUBJECTS.filter(function (s) { return subjChecks[s].checked; });
          if (!chosen.length) { toast('至少保留一个科目', 'bad'); return; }
          var patch = {
            quizSubjects: chosen,
            ttsEnabled: !!ttsCb.checked,
            questionsPerRound: Math.max(1, Math.min(30, parseInt(qPerRound.value, 10) || 5)),
            sessionMinutes: Math.max(1, Math.min(120, parseInt(sessMin.value, 10) || 10)),
            dailyMinutes: Math.max(1, Math.min(480, parseInt(dailyMin.value, 10) || 40)),
            allDay: !!allDayCb.checked,
            windowStart: winStart.value || '08:00',
            windowEnd: winEnd.value || '21:00'
          };
          saveBtn.disabled = true;
          put('/api/config', patch).then(function () {
            saveBtn.disabled = false;
            toast('规则已保存', 'ok');
          }, function (e) {
            saveBtn.disabled = false;
            toast(e.message, 'bad');
          });
        }
      }, ['保存规则']);

      host.appendChild(el('div', { class: 'page-h' }, [
        el('h1', { class: 'page-title' }, ['规则']),
        el('div', { class: 'page-sub' }, ['调整答题科目、朗读与观看时长'])
      ]));

      host.appendChild(el('div', { class: 'card' }, [
        el('div', { class: 'card-h' }, [el('div', { class: 'card-title' }, ['出题科目与朗读'])]),
        el('div', { class: 'card-b stack' }, [
          el('div', { class: 'field' }, [el('label', { class: 'label' }, ['内置题库（210 题，勾选启用科目）']), subjWrap]),
          el('label', { class: 'check-row' }, [ttsCb, el('span', {}, ['题目自动语音朗读'])])
        ])
      ]));

      host.appendChild(el('div', { class: 'card' }, [
        el('div', { class: 'card-h' }, [el('div', { class: 'card-title' }, ['时长与题量'])]),
        el('div', { class: 'card-b grid-3' }, [
          el('div', { class: 'field' }, [el('label', { class: 'label' }, ['每组题数']), qPerRound]),
          el('div', { class: 'field' }, [el('label', { class: 'label' }, ['每次解锁（分钟）']), sessMin]),
          el('div', { class: 'field' }, [el('label', { class: 'label' }, ['每日上限（分钟，480=不限）']), dailyMin])
        ])
      ]));

      host.appendChild(el('div', { class: 'card' }, [
        el('div', { class: 'card-h' }, [el('div', { class: 'card-title' }, ['允许观看时段'])]),
        el('div', { class: 'card-b stack' }, [
          el('label', { class: 'check-row' }, [allDayCb, el('span', {}, ['全天允许观看（不限时段）'])]),
          winRow
        ])
      ]));

      host.appendChild(el('div', { class: 'btn-row' }, [saveBtn]));
    }, function (e) {
      host.innerHTML = '';
      host.appendChild(errorCard(e, function () { loadRules(host); }));
    });
  }

  /* ==================== 页面 3：设置 ==================== */

  function loadSettings(host) {
    get('/api/device').then(function (d) {
      app.device = d;
      host.innerHTML = '';
      var mon = d.monitor || {};

      host.appendChild(el('div', { class: 'page-h' }, [
        el('h1', { class: 'page-title' }, ['设置']),
        el('div', { class: 'page-sub' }, ['权限状态、管理密码与设备诊断'])
      ]));

      var perms = [
        ['管控服务', !!mon.service, 'battery'],
        ['悬浮窗权限', !!mon.overlay, 'overlay'],
        ['使用情况访问', !!mon.usage, 'usage'],
        ['无障碍服务', !!mon.accessibility, 'accessibility']
      ];
      var matrix = el('div', { class: 'matrix' }, perms.map(function (it) {
        return el('button', {
          type: 'button',
          class: 'matrix-item',
          onclick: function () {
            if (window.BOTVNative && typeof window.BOTVNative.openSettings === 'function') {
              window.BOTVNative.openSettings(it[2]);
            } else {
              toast('请在电视端「家长中心 → 权限与设置」中开启', '');
            }
          }
        }, [
          el('span', { class: 'dot ' + (it[1] ? 'ok' : 'bad') }),
          el('span', { class: 'grow' }, [it[0]]),
          el('span', { class: 'muted sm' }, [it[1] ? '已开启' : '未开启'])
        ]);
      }));

      host.appendChild(el('div', { class: 'card' }, [
        el('div', { class: 'card-h' }, [el('div', { class: 'card-title' }, ['权限状态'])]),
        el('div', { class: 'card-b' }, [matrix])
      ]));

      var curPass = el('input', { class: 'input', type: 'password', placeholder: '当前管理密码' });
      var newPass = el('input', { class: 'input', type: 'password', placeholder: '新密码（6–64 位）' });
      var cfmPass = el('input', { class: 'input', type: 'password', placeholder: '再次输入新密码' });
      var passBtn = el('button', {
        type: 'button',
        class: 'btn primary',
        onclick: function () {
          if (!curPass.value) { toast('请输入当前密码', 'bad'); return; }
          if (newPass.value.length < 6 || newPass.value.length > 64) { toast('新密码需要 6–64 位', 'bad'); return; }
          if (newPass.value !== cfmPass.value) { toast('两次输入的新密码不一致', 'bad'); return; }
          passBtn.disabled = true;
          post('/api/password', { current: curPass.value, password: newPass.value }).then(function () {
            passBtn.disabled = false;
            saveToken('');
            renderLogin('管理密码已修改，请用新密码重新登录');
          }, function (e) {
            passBtn.disabled = false;
            toast(e.message, 'bad');
          });
        }
      }, ['修改密码']);

      host.appendChild(el('div', { class: 'card' }, [
        el('div', { class: 'card-h' }, [el('div', { class: 'card-title' }, ['修改管理密码'])]),
        el('div', { class: 'card-b stack' }, [
          el('div', { class: 'grid-3' }, [curPass, newPass, cfmPass]),
          el('div', { class: 'btn-row' }, [passBtn])
        ])
      ]));

      var exportUrl = window.location.origin + '/api/logs/export?token=' + encodeURIComponent(app.token);
      host.appendChild(el('div', { class: 'card' }, [
        el('div', { class: 'card-h' }, [el('div', { class: 'card-title' }, ['设备信息与诊断'])]),
        el('div', { class: 'card-b stack' }, [
          el('div', { class: 'muted sm' }, [
            (d.name || 'BabyOnTV') + ' · v' + (d.version || '') + ' · ' +
            (d.flavor === 'tv' ? '电视版' : '手机版') + ' · ' + (d.ip || '') + ':' + (d.port || '')
          ]),
          el('div', { class: 'btn-row' }, [
            el('button', {
              type: 'button',
              class: 'btn ghost sm',
              onclick: function () {
                if (window.BOTVNative && typeof window.BOTVNative.downloadFile === 'function') {
                  var p = window.BOTVNative.downloadFile(exportUrl);
                  toast(p ? ('日志已保存到 ' + p) : '导出失败', p ? 'ok' : 'bad');
                } else {
                  window.location.href = exportUrl;
                }
              }
            }, ['导出诊断日志 (ZIP)'])
          ])
        ])
      ]));
    }, function (e) {
      host.innerHTML = '';
      host.appendChild(errorCard(e, function () { loadSettings(host); }));
    });
  }

  function errorCard(err, retry) {
    return el('div', { class: 'card' }, [
      el('div', { class: 'card-b stack' }, [
        el('div', {}, [(err && err.message) || '加载失败']),
        el('div', { class: 'btn-row' }, [el('button', { type: 'button', class: 'btn primary sm', onclick: retry }, ['重试'])])
      ])
    ]);
  }

  /* ==================== 启动 ==================== */

  function boot() {
    app.token = loadToken();
    get('/api/hello').then(function (h) {
      app.hello = h;
      if (!app.token) { renderLogin(''); return; }
      get('/api/state').then(function (st) {
        app.state = st;
        mountShell();
      }, function () {
        saveToken('');
        renderLogin('');
      });
    }, function (e) {
      var root = document.getElementById('root');
      root.innerHTML = '';
      root.appendChild(el('div', { class: 'login-wrap' }, [errorCard(e, boot)]));
    });
  }

  boot();
})();
