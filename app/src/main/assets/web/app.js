/* ============================================================================
   TiviMateLite 本地控制台脚本
   零依赖、零外网请求：所有数据来自同源 /api/*，渲染一律走 textContent 防注入。
   ========================================================================== */
(function () {
  'use strict';

  var POLL_MS = 20000;
  var GAIN_PRESETS = [1.0, 1.3, 1.6, 2.0, 2.5];

  var state = null;
  var pollTimer = null;
  var gainTimer = null;
  /** 正在编辑的源：{id, name, url, pasted, content}。字段实时回写，轮询重渲染不会冲掉输入。 */
  var editor = null;

  var dom = {};

  function $(id) { return document.getElementById(id); }

  function cacheDom() {
    dom.body = document.body;
    dom.statusPill = $('statusPill');
    dom.statusText = $('statusText');
    dom.activeLabel = $('activeLabel');
    dom.activeModeChip = $('activeModeChip');
    dom.channelChip = $('channelChip');
    dom.playlistUrl = $('playlistUrl');
    dom.copyBtn = $('copyBtn');
    dom.refreshBtn = $('refreshBtn');
    dom.modeSwitch = $('modeSwitch');
    dom.decoderSwitch = $('decoderSwitch');
    dom.decoderNote = $('decoderNote');
    dom.modeNote = $('modeNote');
    dom.gainRange = $('gainRange');
    dom.gainValue = $('gainValue');
    dom.gainMinLabel = $('gainMinLabel');
    dom.gainMaxLabel = $('gainMaxLabel');
    dom.gainPresets = $('gainPresets');
    dom.sourceList = $('sourceList');
    dom.sourceEmpty = $('sourceEmpty');
    dom.sourceCount = $('sourceCount');
    dom.addTabs = $('addTabs');
    dom.formUrl = $('formUrl');
    dom.formContent = $('formContent');
    dom.bootToggle = $('bootToggle');
    dom.footInfo = $('footInfo');
    dom.toast = $('toast');
    dom.miguList = $('miguList');
    dom.miguCount = $('miguCount');
    dom.miguLog = $('miguLog');
    dom.miguRefresh = $('miguRefresh');
  }

  /* ------------------------------------------------------------------ 网络 */

  function setStatus(kind, text) {
    dom.statusPill.dataset.state = kind;
    dom.statusText.textContent = text;
  }

  function post(path, params) {
    var body = new URLSearchParams();
    Object.keys(params || {}).forEach(function (key) {
      var value = params[key];
      if (value === undefined || value === null) return;
      body.append(key, String(value));
    });

    return fetch(path, {
      method: 'POST',
      headers: {
        'Accept': 'application/json',
        'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8'
      },
      body: body.toString(),
      cache: 'no-store'
    }).then(function (response) {
      return response.text().then(function (raw) {
        var data = {};
        try { data = JSON.parse(raw); } catch (e) { data = {}; }
        if (!response.ok || data.ok === false) {
          throw new Error(data.error || ('请求失败（HTTP ' + response.status + '）'));
        }
        return data;
      });
    });
  }

  function fetchState() {
    return fetch('/api/state', { cache: 'no-store' }).then(function (response) {
      if (!response.ok) throw new Error('HTTP ' + response.status);
      return response.json();
    });
  }

  /* ------------------------------------------------------------------ 渲染 */

  function render() {
    if (!state) return;
    var s = state;

    dom.body.classList.remove('is-loading');
    setStatus('online', '服务在线');

    dom.activeLabel.textContent = s.active.label;
    dom.activeModeChip.textContent = s.active.mode === 'custom' ? '自定义源' : '内置源';
    dom.activeModeChip.className = 'chip ' + (s.active.mode === 'custom' ? 'chip--accent' : 'chip--ok');

    if (s.active.mode === 'builtin') {
      dom.channelChip.textContent = s.builtinChannelCount + ' 个内置频道';
    } else {
      dom.channelChip.textContent = '远程清单';
    }

    dom.playlistUrl.value = location.origin + (s.playlistPath || '/channels.m3u');

    var modes = dom.modeSwitch.querySelectorAll('[data-mode]');
    for (var i = 0; i < modes.length; i++) {
      modes[i].setAttribute('aria-checked', String(modes[i].dataset.mode === s.mode));
    }

    var decoders = dom.decoderSwitch.querySelectorAll('[data-decoder]');
    for (var d = 0; d < decoders.length; d++) {
      decoders[d].setAttribute('aria-checked', String(decoders[d].dataset.decoder === s.decoder));
    }
    dom.decoderNote.textContent = s.decoder === 'sw'
      ? '仅软解：全部交给 FFmpeg，兼容性最好，但 4K 可能带不动。'
      : '硬解优先：设备支持时走 MediaCodec，功耗低、4K 更流畅。';

    dom.modeNote.textContent = s.active.fallbackToBuiltin
      ? '已选择「自定义源」但尚未选中任何源，当前实际回退到内置源。'
      : '自定义源拉取失败时会自动回退到内置源。';

    dom.gainRange.min = s.gainMin;
    dom.gainRange.max = s.gainMax;
    dom.gainMinLabel.textContent = Number(s.gainMin).toFixed(2);
    dom.gainMaxLabel.textContent = Number(s.gainMax).toFixed(2);
    setGainDisplay(s.gain);
    renderPresets(s);

    dom.bootToggle.checked = !!s.autoStart;

    renderSources(s.sources || []);

    dom.footInfo.textContent = '端口 ' + s.port + ' · 版本 ' + s.version + ' · 仅本机局域网可访问';
  }

  function setGainDisplay(value) {
    var min = Number(dom.gainRange.min || 1);
    var max = Number(dom.gainRange.max || 3);
    var current = Number(value);
    var ratio = max > min ? (current - min) / (max - min) : 0;
    dom.gainRange.value = String(current);
    dom.gainRange.style.setProperty('--fill', (Math.max(0, Math.min(1, ratio)) * 100).toFixed(2) + '%');
    dom.gainValue.textContent = current.toFixed(2) + '×';
  }

  function renderPresets(s) {
    dom.gainPresets.textContent = '';
    GAIN_PRESETS.forEach(function (value) {
      if (value < s.gainMin || value > s.gainMax) return;
      var button = document.createElement('button');
      button.type = 'button';
      button.dataset.gain = String(value);
      button.textContent = value.toFixed(2) + '×';
      dom.gainPresets.appendChild(button);
    });
  }

  function renderSources(sources) {
    dom.sourceList.textContent = '';
    dom.sourceCount.textContent = String(sources.length);

    var hasAny = sources.length > 0;
    dom.sourceEmpty.hidden = hasAny;
    dom.sourceList.hidden = !hasAny;

    sources.forEach(function (source) {
      var li = document.createElement('li');
      li.className = 'source' + (source.selected ? ' is-active' : '');

      var pick = document.createElement('button');
      pick.type = 'button';
      pick.className = 'source__pick';
      pick.dataset.action = 'select';
      pick.dataset.id = source.id;
      pick.title = source.selected ? '当前生效' : '切换到此源';
      pick.setAttribute('aria-label', '启用 ' + source.name);
      li.appendChild(pick);

      var name = document.createElement('span');
      name.className = 'source__name';
      name.textContent = source.name;
      if (source.pasted) {
        var flag = document.createElement('span');
        flag.className = 'source__flag';
        flag.textContent = '粘贴';
        name.appendChild(flag);
      }
      li.appendChild(name);

      var meta = document.createElement('span');
      meta.className = 'source__meta';
      meta.textContent = source.pasted ? '本地粘贴内容' : source.url;
      meta.title = source.pasted ? '本地粘贴内容' : source.url;
      li.appendChild(meta);

      var actions = document.createElement('span');
      actions.className = 'source__actions';

      var edit = document.createElement('button');
      edit.type = 'button';
      edit.className = 'btn btn--mini';
      edit.dataset.action = 'edit';
      edit.dataset.id = source.id;
      edit.textContent = '编辑';
      actions.appendChild(edit);

      var del = document.createElement('button');
      del.type = 'button';
      del.className = 'btn btn--danger';
      del.dataset.action = 'delete';
      del.dataset.id = source.id;
      del.dataset.name = source.name;
      del.textContent = '删除';
      actions.appendChild(del);
      li.appendChild(actions);

      dom.sourceList.appendChild(li);

      if (editor && editor.id === source.id) {
        dom.sourceList.appendChild(buildEditorPanel());
      }
    });

    if (editor && !sources.some(function (source) { return source.id === editor.id; })) {
      closeEditor();
    }
  }

  /* ------------------------------------------------------------ 源编辑面板 */

  function openEditor(id) {
    return post('/source/detail', { id: id }).then(function (data) {
      editor = {
        id: data.id,
        name: data.name || '',
        url: data.url || '',
        pasted: !!data.pasted,
        content: data.content || ''
      };
      render();
    }).catch(function (error) {
      toast(error.message || '无法读取源信息', 'error');
    });
  }

  function closeEditor() {
    editor = null;
  }

  /** 构建行内编辑面板。字段值来自 editor 模型，输入时回写模型，避免轮询重渲染丢内容。 */
  function buildEditorPanel() {
    var li = document.createElement('li');
    li.className = 'source-editor';

    var title = document.createElement('div');
    title.className = 'source-editor__title';
    title.textContent = editor.pasted ? '编辑粘贴源' : '编辑远程源';
    li.appendChild(title);

    var grid = document.createElement('div');
    grid.className = 'source-editor__grid';

    var nameField = document.createElement('label');
    nameField.className = 'field';
    var nameLabel = document.createElement('span');
    nameLabel.className = 'field-label';
    nameLabel.textContent = '源名称';
    var nameInput = document.createElement('input');
    nameInput.className = 'input';
    nameInput.type = 'text';
    nameInput.maxLength = 64;
    nameInput.value = editor.name;
    nameInput.addEventListener('input', function () { editor.name = nameInput.value; });
    nameField.appendChild(nameLabel);
    nameField.appendChild(nameInput);
    grid.appendChild(nameField);

    if (editor.pasted) {
      var contentField = document.createElement('label');
      contentField.className = 'field field--grow';
      var contentLabel = document.createElement('span');
      contentLabel.className = 'field-label';
      contentLabel.textContent = '节目单内容';
      var contentInput = document.createElement('textarea');
      contentInput.className = 'input input--mono';
      contentInput.rows = 9;
      contentInput.spellcheck = false;
      contentInput.value = editor.content;
      contentInput.addEventListener('input', function () { editor.content = contentInput.value; });
      contentField.appendChild(contentLabel);
      contentField.appendChild(contentInput);
      grid.appendChild(contentField);
    } else {
      var urlField = document.createElement('label');
      urlField.className = 'field field--grow';
      var urlLabel = document.createElement('span');
      urlLabel.className = 'field-label';
      urlLabel.textContent = 'M3U 地址';
      var urlInput = document.createElement('input');
      urlInput.className = 'input input--mono';
      urlInput.type = 'text';
      urlInput.spellcheck = false;
      urlInput.value = editor.url;
      urlInput.addEventListener('input', function () { editor.url = urlInput.value; });
      urlField.appendChild(urlLabel);
      urlField.appendChild(urlInput);
      grid.appendChild(urlField);
    }

    li.appendChild(grid);

    var note = document.createElement('p');
    note.className = 'note';
    note.textContent = editor.pasted
      ? '保存后立即重载节目单并重播当前频道；源类型不可更改。'
      : '保存后立即重载节目单并重播当前频道；源类型不可更改。';
    li.appendChild(note);

    var actions = document.createElement('div');
    actions.className = 'source-editor__actions';

    var save = document.createElement('button');
    save.type = 'button';
    save.className = 'btn btn--primary';
    save.dataset.action = 'save';
    save.textContent = '保存';
    save.addEventListener('click', function () { saveEditor(save); });
    actions.appendChild(save);

    var cancel = document.createElement('button');
    cancel.type = 'button';
    cancel.className = 'btn btn--ghost';
    cancel.dataset.action = 'cancel';
    cancel.textContent = '取消';
    cancel.addEventListener('click', function () {
      closeEditor();
      render();
    });
    actions.appendChild(cancel);

    li.appendChild(actions);
    return li;
  }

  function saveEditor(button) {
    if (!editor) return;
    var payload = { id: editor.id, name: editor.name };
    if (editor.pasted) {
      if (!editor.content.trim()) { toast('节目单内容不能为空', 'error'); return; }
      payload.content = editor.content;
    } else {
      if (!editor.url.trim()) { toast('M3U 地址不能为空', 'error'); return; }
      payload.url = editor.url;
    }

    withBusy(button, post('/source/update', payload)).then(function () {
      closeEditor();
      toast('源已更新', 'ok');
      return reload();
    }).catch(function (error) {
      toast(error.message || '保存失败', 'error');
    });
  }

  /* ------------------------------------------------------------------ 交互 */

  function toast(message, kind) {
    dom.toast.textContent = message;
    dom.toast.dataset.kind = kind || 'ok';
    dom.toast.classList.add('is-visible');
    clearTimeout(toast._timer);
    toast._timer = setTimeout(function () {
      dom.toast.classList.remove('is-visible');
    }, 2600);
  }

  function withBusy(element, promise) {
    if (element) {
      element.disabled = true;
      element.dataset.busy = '1';
    }
    return promise.then(function (value) {
      if (element) { element.disabled = false; delete element.dataset.busy; }
      return value;
    }, function (error) {
      if (element) { element.disabled = false; delete element.dataset.busy; }
      throw error;
    });
  }

  function reload() {
    return fetchState().then(function (next) {
      state = next;
      render();
    }).catch(function (error) {
      setStatus('offline', '连接中断');
      toast(error.message || '无法读取状态', 'error');
    });
  }

  function mutate(element, promise, successMessage) {
    return withBusy(element, promise).then(function () {
      if (successMessage) toast(successMessage, 'ok');
      return reload();
    }).catch(function (error) {
      toast(error.message || '操作失败', 'error');
    });
  }

  function bindEvents() {
    dom.refreshBtn.addEventListener('click', function () {
      mutate(dom.refreshBtn, Promise.resolve(), null).then(function () {
        toast('状态已刷新', 'ok');
      });
    });

    dom.copyBtn.addEventListener('click', function () {
      var text = dom.playlistUrl.value;
      var done = function () { toast('节目单地址已复制', 'ok'); };
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(text).then(done, fallbackCopy);
      } else {
        fallbackCopy();
      }
      function fallbackCopy() {
        dom.playlistUrl.select();
        try { document.execCommand('copy'); done(); }
        catch (e) { toast('复制失败，请手动选择文本', 'error'); }
      }
    });

    dom.modeSwitch.addEventListener('click', function (event) {
      var button = event.target.closest('[data-mode]');
      if (!button || !state || button.dataset.mode === state.mode) return;
      var mode = button.dataset.mode;
      mutate(button, post('/mode', { mode: mode }), mode === 'custom' ? '已切换到自定义源' : '已切换到内置源');
    });

    dom.decoderSwitch.addEventListener('click', function (event) {
      var button = event.target.closest('[data-decoder]');
      if (!button || !state || button.dataset.decoder === state.decoder) return;
      var mode = button.dataset.decoder;
      mutate(button, post('/decoder/mode', { mode: mode }),
        mode === 'sw' ? '已切换到仅软解' : '已切换到硬解优先');
    });

    dom.gainRange.addEventListener('input', function () {
      setGainDisplay(dom.gainRange.value);
    });

    dom.gainRange.addEventListener('change', function () {
      var value = Number(dom.gainRange.value);
      clearTimeout(gainTimer);
      gainTimer = setTimeout(function () {
        mutate(null, post('/audio/gain', { gain: value }), '增益已保存为 ' + value.toFixed(2) + '×');
      }, 120);
    });

    dom.gainPresets.addEventListener('click', function (event) {
      var button = event.target.closest('[data-gain]');
      if (!button) return;
      var value = Number(button.dataset.gain);
      setGainDisplay(value);
      mutate(null, post('/audio/gain', { gain: value }), '增益已保存为 ' + value.toFixed(2) + '×');
    });

    dom.sourceList.addEventListener('click', function (event) {
      var button = event.target.closest('[data-action]');
      if (!button) return;
      var id = button.dataset.id;

      if (button.dataset.action === 'select') {
        mutate(button, post('/source/select', { id: id }), '已切换到该源');
        return;
      }

      if (button.dataset.action === 'edit') {
        openEditor(id);
        return;
      }

      if (button.dataset.action === 'delete') {
        var name = button.dataset.name || '该源';
        if (!window.confirm('删除「' + name + '」？此操作不可撤销。')) return;
        if (editor && editor.id === id) closeEditor();
        mutate(button, post('/source/delete', { id: id }), '已删除');
      }
    });

    dom.formUrl.addEventListener('submit', function (event) {
      event.preventDefault();
      var form = event.target;
      var name = form.elements.name.value.trim();
      var url = form.elements.url.value.trim();
      if (!url) { toast('请填写 M3U 地址', 'error'); form.elements.url.focus(); return; }
      var submit = form.querySelector('button[type="submit"]');
      mutate(submit, post('/source/add', { name: name, url: url }), '远程源已添加')
        .then(function () { form.reset(); });
    });

    dom.formContent.addEventListener('submit', function (event) {
      event.preventDefault();
      var form = event.target;
      var name = form.elements.name.value.trim();
      var content = form.elements.content.value.trim();
      if (!content) { toast('请粘贴节目单内容', 'error'); form.elements.content.focus(); return; }
      var submit = form.querySelector('button[type="submit"]');
      mutate(submit, post('/source/add-content', { name: name, content: content }), '粘贴源已保存')
        .then(function () { form.reset(); });
    });

    dom.addTabs.addEventListener('click', function (event) {
      var tab = event.target.closest('[data-tab]');
      if (!tab) return;
      var target = tab.dataset.tab;
      var tabs = dom.addTabs.querySelectorAll('[data-tab]');
      for (var i = 0; i < tabs.length; i++) {
        var isActive = tabs[i] === tab;
        tabs[i].classList.toggle('is-active', isActive);
        tabs[i].setAttribute('aria-selected', String(isActive));
      }
      dom.formUrl.classList.toggle('is-hidden', target !== 'url');
      dom.formContent.classList.toggle('is-hidden', target !== 'content');
    });

    dom.bootToggle.addEventListener('change', function () {
      var enabled = dom.bootToggle.checked;
      mutate(null, post('/boot/toggle', { enabled: enabled ? '1' : '0' }),
        enabled ? '已开启开机自启' : '已关闭开机自启');
    });

    document.addEventListener('visibilitychange', function () {
      if (document.hidden) {
        clearInterval(pollTimer);
        pollTimer = null;
      } else if (!pollTimer) {
        reload();
        startPolling();
      }
    });
  }

  /* --------------------------------------------------- 咪咕频道存活状态 */

  function fetchMiguStatus() {
    return fetch('/api/migu/status', { cache: 'no-store' }).then(function (response) {
      if (!response.ok) throw new Error('HTTP ' + response.status);
      return response.json();
    });
  }

  function fetchMiguLogs() {
    return fetch('/api/migu/logs?n=80', { cache: 'no-store' }).then(function (response) {
      return response.ok ? response.text() : '';
    });
  }

  function renderMigu(list) {
    if (!dom.miguList) return;
    while (dom.miguList.firstChild) dom.miguList.removeChild(dom.miguList.firstChild);

    var ok = 0;
    (list || []).forEach(function (item) {
      var checked = !!item.checkedAt;
      if (item.ok) ok++;
      var li = document.createElement('li');
      li.className = 'migu-item ' + (item.ok ? 'is-ok' : (checked ? 'is-bad' : 'is-idle'));

      var dot = document.createElement('span');
      dot.className = 'migu-dot';

      var name = document.createElement('span');
      name.className = 'migu-name';
      name.textContent = (item.group ? '[' + item.group + '] ' : '') + item.name;

      var meta = document.createElement('span');
      meta.className = 'migu-meta';
      meta.textContent = item.ok
        ? (item.ms + ' ms')
        : (checked ? (item.reason || '不可用') : '未检查');

      var time = document.createElement('span');
      time.className = 'migu-time';
      time.textContent = checked
        ? new Date(item.checkedAt * 1000).toLocaleTimeString()
        : '—';

      li.appendChild(dot);
      li.appendChild(name);
      li.appendChild(meta);
      li.appendChild(time);
      dom.miguList.appendChild(li);
    });

    if (dom.miguCount) dom.miguCount.textContent = ok + ' / ' + (list || []).length;
  }

  function syncMigu() {
    if (!dom.miguList) return;
    fetchMiguStatus().then(renderMigu).catch(function () {});
    fetchMiguLogs().then(function (text) {
      if (!dom.miguLog) return;
      while (dom.miguLog.firstChild) dom.miguLog.removeChild(dom.miguLog.firstChild);
      var lines = (text || '').split('\n').filter(function (line) { return line.trim().length > 0; });
      if (!lines.length) {
        var empty = document.createElement('div');
        empty.className = 'logline';
        empty.textContent = '（暂无日志）';
        dom.miguLog.appendChild(empty);
        return;
      }
      lines.forEach(function (line) {
        var level = 'I';
        if (line.indexOf('[play] ') >= 0 || line.indexOf('[resolve] 解析成功') >= 0) level = 'S';
        else if (line.indexOf('失败') >= 0 || line.indexOf('error') >= 0) level = 'E';
        else if (line.indexOf('限流') >= 0 || line.indexOf('重试') >= 0 || line.indexOf('warn') >= 0) level = 'W';
        else if (line.indexOf('[http]') >= 0) level = 'D';
        var row = document.createElement('div');
        row.className = 'logline';
        row.setAttribute('data-level', level);
        row.textContent = line;
        dom.miguLog.appendChild(row);
      });
      dom.miguLog.scrollTop = dom.miguLog.scrollHeight;
    }).catch(function () {});
  }

  function bindMigu() {
    if (!dom.miguRefresh) return;
    dom.miguRefresh.addEventListener('click', function () {
      withBusy(dom.miguRefresh, post('/api/migu/refresh', {})).then(function () {
        syncMigu();
        return fetchState();
      }).then(function (next) {
        state = next;
        render();
      }).catch(function (error) {
        setStatus('offline', error.message || '重新检查失败');
      });
    });
  }

  function startPolling() {
    if (pollTimer) return;
    pollTimer = setInterval(function () {
      if (document.hidden) return;
      fetchState().then(function (next) {
        state = next;
        render();
      }).catch(function () {
        setStatus('offline', '连接中断');
      });
      syncMigu();
    }, POLL_MS);
  }

  function init() {
    cacheDom();
    bindEvents();
    bindMigu();
    dom.body.classList.add('is-loading');
    reload().then(function () {
      startPolling();
      syncMigu();
    });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
