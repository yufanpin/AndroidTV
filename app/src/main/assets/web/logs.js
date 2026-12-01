/* ============================================================================
   TiviMateLite 日志页脚本
   轮询 /logs/raw → 本地过滤（级别 + 关键词）→ 内容未变则跳过重绘，避免闪烁。
   ========================================================================== */
(function () {
  'use strict';

  var POLL_MS = 2000;
  var LEVEL_RE = /^\d{2}:\d{2}:\d{2}\.\d{3}\s+([IWED])\//;

  var state = {
    raw: '',
    level: 'ALL',
    keyword: '',
    follow: true
  };

  var lastKey = '';
  var timer = null;
  var dom = {};

  function $(id) { return document.getElementById(id); }

  function cacheDom() {
    dom.statusPill = $('statusPill');
    dom.statusText = $('statusText');
    dom.lineCount = $('lineCount');
    dom.levelFilter = $('levelFilter');
    dom.searchBox = $('searchBox');
    dom.followToggle = $('followToggle');
    dom.logView = $('logView');
    dom.logEmpty = $('logEmpty');
    dom.copyLogs = $('copyLogs');
    dom.clearLogs = $('clearLogs');
  }

  function setStatus(kind, text) {
    dom.statusPill.dataset.state = kind;
    dom.statusText.textContent = text;
  }

  function parseEntries(raw) {
    if (!raw) return [];
    var lines = raw.split('\n');
    var entries = [];
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      if (!line) continue;
      var match = LEVEL_RE.exec(line);
      entries.push({
        text: line,
        level: match ? match[1] : '',
        continuation: !match
      });
    }
    return entries;
  }

  function filterEntries(entries) {
    var keyword = state.keyword.toLowerCase();
    return entries.filter(function (entry) {
      if (state.level !== 'ALL' && entry.level !== state.level) return false;
      if (keyword && entry.text.toLowerCase().indexOf(keyword) === -1) return false;
      return true;
    });
  }

  function paint(list) {
    dom.lineCount.textContent = String(list.length);
    dom.logEmpty.hidden = list.length > 0;
    dom.logView.hidden = list.length === 0;

    var fragment = document.createDocumentFragment();
    for (var i = 0; i < list.length; i++) {
      var entry = list[i];
      var row = document.createElement('div');
      row.className = 'logline' + (entry.continuation ? ' logline--trace' : '');
      if (entry.level) row.dataset.level = entry.level;
      row.textContent = entry.text;
      fragment.appendChild(row);
    }

    dom.logView.textContent = '';
    dom.logView.appendChild(fragment);

    if (state.follow) dom.logView.scrollTop = dom.logView.scrollHeight;
  }

  function refresh() {
    return fetch('/logs/raw', { cache: 'no-store' })
      .then(function (response) {
        if (!response.ok) throw new Error('HTTP ' + response.status);
        return response.text();
      })
      .then(function (text) {
        setStatus('online', '实时');
        state.raw = (text || '').replace(/\s+$/, '');

        var view = filterEntries(parseEntries(state.raw));
        var key = [state.raw.length, state.level, state.keyword, view.length].join('|');
        if (key === lastKey) return;

        lastKey = key;
        paint(view);
      })
      .catch(function () {
        setStatus('offline', '连接中断');
      });
  }

  function flash(message) {
    setStatus('online', message);
    setTimeout(function () { setStatus('online', '实时'); }, 1800);
  }

  function bind() {
    dom.levelFilter.addEventListener('click', function (event) {
      var button = event.target.closest('[data-level]');
      if (!button) return;
      state.level = button.dataset.level;
      var buttons = dom.levelFilter.querySelectorAll('[data-level]');
      for (var i = 0; i < buttons.length; i++) {
        buttons[i].classList.toggle('is-active', buttons[i] === button);
      }
      lastKey = '';
      refresh();
    });

    dom.searchBox.addEventListener('input', function () {
      state.keyword = dom.searchBox.value.trim();
      lastKey = '';
      refresh();
    });

    dom.followToggle.addEventListener('change', function () {
      state.follow = dom.followToggle.checked;
      if (state.follow) dom.logView.scrollTop = dom.logView.scrollHeight;
    });

    dom.logView.addEventListener('scroll', function () {
      var nearBottom = dom.logView.scrollHeight - dom.logView.scrollTop - dom.logView.clientHeight < 24;
      if (!nearBottom && state.follow) {
        state.follow = false;
        dom.followToggle.checked = false;
      }
    });

    dom.copyLogs.addEventListener('click', function () {
      var text = dom.logView.textContent || '';
      if (!text) { flash('当前视图没有可复制内容'); return; }
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(text).then(
          function () { flash('已复制当前视图'); },
          function () { flash('复制失败'); }
        );
      } else {
        flash('当前浏览器不支持一键复制');
      }
    });

    dom.clearLogs.addEventListener('click', function () {
      if (!window.confirm('清空内存日志？已输出的 logcat 不受影响。')) return;
      dom.clearLogs.disabled = true;
      fetch('/logs/clear', {
        method: 'POST',
        headers: { 'Accept': 'application/json' },
        body: '',
        cache: 'no-store'
      }).then(function () {
        state.raw = '';
        lastKey = '';
        return refresh();
      }).catch(function () {
        flash('清空失败');
      }).then(function () {
        dom.clearLogs.disabled = false;
      });
    });

    document.addEventListener('visibilitychange', function () {
      if (document.hidden) stopPolling(); else startPolling();
    });
  }

  function startPolling() {
    if (timer) return;
    refresh();
    timer = setInterval(function () {
      if (!document.hidden) refresh();
    }, POLL_MS);
  }

  function stopPolling() {
    clearInterval(timer);
    timer = null;
  }

  function init() {
    cacheDom();
    bind();
    startPolling();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
