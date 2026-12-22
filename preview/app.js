(function () {
  'use strict';

  var $ = function (id) { return document.getElementById(id); };
  var PREVIEW_MODE = !!window.__PREVIEW__;

  // ------------------------------------------------------------ 常量

  var STYLES = {
    story: { name: '剧情解说', emoji: '📖', desc: '设问开场 · 因果讲透' },
    suspense: { name: '爆款悬疑', emoji: '🔥', desc: '钩子开场 · 高能反转' },
    hype: { name: '热血燃向', emoji: '⚡', desc: '节奏拉满 · 高燃爽点' },
    warm: { name: '走心温情', emoji: '🌙', desc: '细腻共情 · 金句收尾' },
    funny: { name: '搞笑吐槽', emoji: '😂', desc: '毒舌玩梗 · 反差拉满' },
    science: { name: '镜头拉片', emoji: '🔬', desc: '光影剪辑 · 拆解细节' },
    sweet: { name: '甜宠嗑糖', emoji: '😍', desc: '高甜互动 · 心动拉满' },
    hotlist: { name: '名场面盘点', emoji: '🎬', desc: '高能合集 · 值得收藏' }
  };
  var STYLE_ORDER = ['story', 'suspense', 'hype', 'warm', 'funny', 'science', 'sweet', 'hotlist'];
  var DEFAULT_VOICES = [
    { id: 'melo', name: '标准女声', desc: '自然清亮 · 短视频解说范', tag: '推荐', neural: true },
    { id: 'xiaoya', name: '甜美女声', desc: '清甜自然 · 日常短视频解说', tag: '甜美', neural: true },
    { id: 'narrator', name: '故事男声', desc: '低沉磁性 · 抖音影视解说范', tag: '新', neural: true },
    { id: 'chaowen', name: '沉稳男声', desc: '磁性低沉 · 电影旁白感', tag: '男声', neural: true },
    { id: 'yunjian', name: '云健', desc: '热血解说 · 体育/高燃感（在线）', tag: '在线', neural: false, online: true },
    { id: 'yunxi', name: '云希', desc: '阳光少年 · 轻快吐槽感（在线）', tag: '在线', neural: false, online: true },
    { id: 'yunxia', name: '云夏', desc: '少年感 · 活泼机灵（在线）', tag: '在线', neural: false, online: true },
    { id: 'yunyang', name: '云扬', desc: '播音腔 · 沉稳叙事（在线）', tag: '在线', neural: false, online: true },
    { id: 'system', name: '系统语音', desc: '手机自带引擎 · 备用', tag: '备用', neural: false }
  ];
  var STAGE_NAMES = ['本地画面分析', '生成解说文案', '合成神经网络配音', '渲染字幕画面', '封装最终成片'];

  var state = {
    settings: { voice: 'melo', style: 'story', layout: 'source', speed: 1, syncMode: 'accurate', duck: true, captionMode: 'narration', crossStyle: true, aiMode: false, aiApiKey: '', aiBaseUrl: 'https://open.bigmodel.cn/api/paas/v4', aiModel: 'glm-4.6v-flash', hasAiKey: false },
    voices: DEFAULT_VOICES.slice(),
    history: [],
    clip: null,
    uploadBusy: false,
    durationSec: 0,
    page: 'create',
    sheetId: null,
    deleteArm: null,
    resultId: null,
    error: null,
    job: { running: false, stage: 0, targetPct: 0, shownPct: 0, msg: '', script: null, title: '', startedAt: 0 },
    preview: { voice: null, state: null, message: '' },
    videoLoadedId: null,
    videoTriedAlt: false,
    autoplayNext: false,
    persistTimer: null,
    aiModels: [],
    aiModelsLoading: false,
    aiModelsFetchedKey: ''
  };

  // ------------------------------------------------------------ 基础工具

  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }

  function fmtDur(ms) {
    var s = Math.max(0, Math.round((ms || 0) / 1000));
    var m = Math.floor(s / 60);
    var r = s % 60;
    return (m < 10 ? '0' : '') + m + ':' + (r < 10 ? '0' : '') + r;
  }

  function fmtSize(bytes) {
    bytes = bytes || 0;
    if (bytes < 1024 * 1024) return Math.max(1, Math.round(bytes / 1024)) + ' KB';
    return (bytes / 1024 / 1024).toFixed(bytes > 100 * 1024 * 1024 ? 0 : 1) + ' MB';
  }

  function fmtDate(ms) {
    if (!ms) return '';
    var d = new Date(ms);
    var now = new Date();
    var hm = (d.getHours() < 10 ? '0' : '') + d.getHours() + ':' + (d.getMinutes() < 10 ? '0' : '') + d.getMinutes();
    if (d.toDateString() === now.toDateString()) return '今天 ' + hm;
    return (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + hm;
  }

  function thumbUri(id) {
    if (PREVIEW_MODE) return 'thumbs/' + encodeURIComponent(String(id || '')) + '.jpg';
    return 'content://com.antigem.filmtalk.videos/thumb/' + encodeURIComponent(String(id || ''));
  }

  function fileVideoUrl(item) {
    if (PREVIEW_MODE) return item.previewSrc || '';
    return 'file://' + item.filePath;
  }

  function contentVideoUrl(item) {
    if (PREVIEW_MODE) return item.previewSrc || '';
    return 'content://com.antigem.filmtalk.videos/video/' + encodeURIComponent(String(item.id || ''));
  }

  var toastTimer = null;
  function toast(msg) {
    if (!msg) return;
    var el = $('toast');
    el.textContent = msg;
    el.classList.add('show');
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.classList.remove('show'); }, 2600);
  }

  function show(el, visible) {
    if (!el) return;
    el.classList.toggle('hidden', !visible);
  }

  function normVoice(v) {
    for (var i = 0; i < state.voices.length; i++) if (state.voices[i].id === v) return v;
    return 'melo';
  }

  function normalizeSettings(s) {
    s = s || {};
    return {
      voice: normVoice(s.voice || 'melo'),
      style: STYLES[s.style] ? s.style : 'story',
      layout: (s.layout === 'landscape' || s.layout === 'vertical') ? s.layout : 'source',
      speed: Number(s.speed) > 0 ? Number(s.speed) : 1,
      syncMode: (s.syncMode === 'standard' || s.syncMode === 'strict') ? s.syncMode : 'accurate',
      duck: s.duck !== false,
      captionMode: (s.captionMode === 'none' || s.captionMode === 'source') ? s.captionMode : 'narration',
      crossStyle: s.crossStyle !== false,
      aiMode: s.aiMode === true,
      aiApiKey: String(s.aiApiKey || ''),
      aiBaseUrl: String(s.aiBaseUrl || 'https://open.bigmodel.cn/api/paas/v4'),
      aiModel: String(s.aiModel || 'glm-4.6v-flash'),
      hasAiKey: !!s.hasAiKey
    };
  }

  function cur() { return state.settings; }

  // ------------------------------------------------------------ AI 模型拉取 / 选择

  var ZHIPU_RECOMMENDED_VISION = ['glm-4.6v-flash', 'glm-4.6v', 'glm-4.5v', 'glm-4v-plus', 'glm-4v-flash'];
  function isZhipuBase() {
    var base = ($('aiBase') && $('aiBase').value ? $('aiBase').value : (cur().aiBaseUrl || ''));
    return !base || /bigmodel\.cn/i.test(base);
  }
  function isVisionModelId(id) {
    var s = String(id || '').toLowerCase();
    if (/cogview|cogvideo|embedding|embed|tts|voice|codegeex|charglm|rerank|moderation|kolors|wans|image-gen|video-gen/.test(s)) return false;
    // 智谱视觉模型：glm-4v / glm-4.5v / glm-4.6v / glm-4.7v / glm-5.3v 等；其它常见视觉命名也识别
    return /(glm-\d+(\.\d+)?v|vision|-vl|vl-|4o|omni|claude|gemini|qwen.*vl|qvq)/.test(s);
  }

  function displayAiModels() {
    var out = [], seen = {};
    function add(m) { if (m && !seen[m]) { seen[m] = 1; out.push(m); } }
    if (isZhipuBase()) {
      // 智谱 /models 往往只返回文本模型；视觉模型固定放最前面，保证一定能选到能看图的模型
      for (var i = 0; i < ZHIPU_RECOMMENDED_VISION.length; i++) add(ZHIPU_RECOMMENDED_VISION[i]);
    }
    var fetched = (state.aiModels || []).slice();
    var vision = [], normal = [];
    for (var j = 0; j < fetched.length; j++) {
      if (seen[fetched[j]]) continue;
      if (isVisionModelId(fetched[j])) vision.push(fetched[j]); else normal.push(fetched[j]);
    }
    vision.sort(); normal.sort();
    for (var a = 0; a < vision.length; a++) add(vision[a]);
    for (var b = 0; b < normal.length; b++) add(normal[b]);
    return out;
  }

  function setAiModelsHint(text) {
    if ($('aiModelsHint')) $('aiModelsHint').textContent = text || '';
  }

  function pickDefaultVisionModel() {
    var list = displayAiModels();
    for (var i = 0; i < list.length; i++) if (list[i] === 'glm-4.6v-flash') return list[i];
    for (var j = 0; j < list.length; j++) if (isVisionModelId(list[j])) return list[j];
    return list.length ? list[0] : 'glm-4.6v-flash';
  }

  function renderAiModelChips() {
    var wrap = $('aiModelChips');
    if (!wrap) return;
    var list = displayAiModels();
    if (!list.length) { wrap.innerHTML = ''; return; }
    var curVal = ($('aiModel') && $('aiModel').value ? $('aiModel').value : '').trim();
    var html = '';
    for (var i = 0; i < list.length; i++) {
      var m = list[i];
      var vision = isVisionModelId(m);
      var label = vision ? '<span class="vision-dot">👁 视觉' + (m === 'glm-4.6v-flash' ? ' · 免费推荐' : '') + '</span> ' : '';
      html += '<button type="button" class="' + (vision ? 'vision' : 'text-only') + (m === curVal ? ' active' : '') + '" data-ai-model="' + esc(m) + '">' + label + esc(m) + '</button>';
    }
    wrap.innerHTML = html;
  }

  function useZhipuFallback(reason) {
    state.aiModels = [];
    var curModel = ($('aiModel') && $('aiModel').value ? $('aiModel').value : '').trim();
    if (!curModel || !isVisionModelId(curModel) || curModel.indexOf('glm-') !== 0) {
      if ($('aiModel')) $('aiModel').value = 'glm-4.6v-flash';
    }
    renderAiModelChips();
    setAiModelsHint('在线拉取失败（' + (reason || '未知原因') + '）；已固定列出智谱推荐视觉模型，直接点选 glm-4.6v-flash（免费、支持看图）即可');
  }

  function fetchAiModels(manual) {
    if (state.aiModelsLoading) return;
    var key = ($('aiKey') ? $('aiKey').value : '').trim();
    var base = ($('aiBase') ? $('aiBase').value : '').trim() || 'https://open.bigmodel.cn/api/paas/v4';
    if (!key) {
      if (manual) toast('请先填写 API Key，再点拉取模型');
      return;
    }
    if (!Native.fetchAiModels) {
      if (manual) { useZhipuFallback('当前环境不支持在线拉取'); }
      return;
    }
    state.aiModelsLoading = true;
    state.aiModelsFetchedKey = key + '|' + base;
    var btn = $('fetchModelsBtn');
    if (btn) { btn.disabled = true; btn.textContent = '⏳ 拉取中…'; }
    setAiModelsHint('正在向 ' + base + ' 拉取可用模型…');
    try { Native.fetchAiModels(key, base); } catch (e) {
      state.aiModelsLoading = false;
      if (btn) { btn.disabled = false; btn.textContent = '🔄 用 Key 拉取可用模型'; }
      if (manual) useZhipuFallback('调用失败');
    }
  }

  function renderAiInputs() {
    if ($('aiKey')) $('aiKey').value = cur().aiApiKey || '';
    if ($('aiBase')) $('aiBase').value = cur().aiBaseUrl || 'https://open.bigmodel.cn/api/paas/v4';
    if ($('aiModel')) $('aiModel').value = cur().aiModel || 'glm-4.6v-flash';
    renderAiModelChips();
    if ($('aiModel') && !isVisionModelId($('aiModel').value) && isZhipuBase()) {
      // 之前选过文本模型（如 glm-5.3-flashx）导致生成失败：自动改回推荐的视觉模型
      $('aiModel').value = 'glm-4.6v-flash';
      renderAiModelChips();
    }
  }

  function currentVoice() {
    var id = cur().voice;
    for (var i = 0; i < state.voices.length; i++) if (state.voices[i].id === id) return state.voices[i];
    return state.voices[0] || DEFAULT_VOICES[0];
  }

  function findItem(id) {
    for (var i = 0; i < state.history.length; i++) {
      if (state.history[i].id === id) return state.history[i];
    }
    return null;
  }

  function currentResult() {
    return state.resultId ? findItem(state.resultId) : null;
  }

  function clipSec() {
    return state.clip ? Math.max(1, Math.ceil(state.clip.durationMs / 1000)) : 0;
  }

  function effectiveTargetSec() {
    var sec = clipSec();
    if (!sec) return 0;
    if (state.durationSec > 0) return Math.max(3, Math.min(state.durationSec, sec));
    return Math.max(3, Math.min(sec, 600));
  }

  // ------------------------------------------------------------ 设置持久化

  function persistSettings(silent) {
    var payload = {
      voice: cur().voice, style: cur().style, layout: cur().layout,
      speed: cur().speed, syncMode: cur().syncMode, duck: cur().duck,
      captionMode: cur().captionMode, crossStyle: cur().crossStyle,
      aiMode: cur().aiMode, aiApiKey: cur().aiApiKey, aiBaseUrl: cur().aiBaseUrl, aiModel: cur().aiModel
    };
    var out = '';
    try { out = Native.saveSettings(JSON.stringify(payload)); } catch (e) {
      if (!silent) toast('保存设置失败');
      return false;
    }
    try {
      var res = JSON.parse(out);
      if (res && res.ok) {
        state.settings = normalizeSettings(res.settings);
        return true;
      }
      if (!silent) toast((res && res.message) || '保存设置失败');
    } catch (e) {
      if (!silent) toast('保存设置失败');
    }
    return false;
  }

  function schedulePersist() {
    if (state.persistTimer) clearTimeout(state.persistTimer);
    state.persistTimer = setTimeout(function () {
      state.persistTimer = null;
      persistSettings(true);
    }, 280);
  }

  // ------------------------------------------------------------ 渲染：风格 / 音色 / 选项

  function buildStyleChips() {
    var html = '';
    for (var i = 0; i < STYLE_ORDER.length; i++) {
      var key = STYLE_ORDER[i], d = STYLES[key];
      html += '<button class="style-chip" data-style="' + key + '">' +
        '<span class="style-emoji">' + d.emoji + '</span>' +
        '<span class="style-name">' + d.name + '</span>' +
        '<span class="style-desc">' + d.desc + '</span></button>';
    }
    $('styleScroll').innerHTML = html;
  }

  function renderStyles() {
    var chips = $('styleScroll').querySelectorAll('.style-chip');
    for (var i = 0; i < chips.length; i++) {
      chips[i].classList.toggle('active', chips[i].dataset.style === cur().style);
    }
  }

  function voiceListenLabel(v, p) {
    var mine = p && p.voice === v.id;
    if (mine && p.state === 'loading') return '合成中…';
    if (mine && p.state === 'playing') return '■ 停止';
    return '▶ 试听';
  }

  function layoutLabel(l) {
    if (l === 'landscape') return '横屏 16:9';
    if (l === 'vertical') return '竖屏 9:16';
    return '跟原片大小';
  }

  function renderVoices() {
    var p = state.preview || {};
    var html = '';
    for (var i = 0; i < state.voices.length; i++) {
      var v = state.voices[i];
      var active = cur().voice === v.id;
      var mine = p.voice === v.id;
      var playing = mine && p.state === 'playing';
      var loading = mine && p.state === 'loading';
      html += '<div class="voice-card' + (active ? ' active' : '') + '" role="button" tabindex="0" data-voice="' + esc(v.id) + '">' +
        '<div class="voice-avatar ' + esc(v.id) + '">' + ((v.id === 'chaowen' || v.id === 'narrator' || v.online) ? '男' : v.id === 'system' ? '系' : '女') + '</div>' +
        '<div class="voice-main">' +
          '<div class="voice-name-row"><b>' + esc(v.name) + '</b><span class="voice-tag">' + esc(v.tag || '') + '</span></div>' +
          '<div class="voice-desc">' + esc(v.desc || '') + '</div>' +
        '</div>' +
        '<button type="button" class="voice-listen' + (playing ? ' playing' : '') + '" data-listen="' + esc(v.id) + '"' + ((state.job.running || loading) ? ' disabled' : '') + '>' + esc(voiceListenLabel(v, p)) + '</button>' +
        '</div>';
    }
    $('voiceList').innerHTML = html;
    updateVoiceHint();
  }

  function updateVoiceHint() {
    var v = currentVoice();
    var p = state.preview || {};
    var text;
    if (p.voice === v.id && p.state === 'loading') {
      text = '正在准备「' + v.name + '」试听，首次约需 1~3 秒…';
    } else if (p.voice === v.id && p.state === 'playing') {
      text = '正在播放「' + v.name + '」试听…';
    } else if (v.online) {
      text = v.name + '：' + v.desc + '（微软在线神经语音，需要联网，首次约 1~3 秒）';
    } else if (v.neural) {
      text = v.name + '：' + v.desc + '（内置离线神经网络，首次使用约 1~2 秒）';
    } else {
      text = '调用手机自带中文语音引擎，作为备用音色';
    }
    $('voiceHint').textContent = text;
  }

  function renderDurSeg() {
    var sec = clipSec();
    var btns = $('durSeg').querySelectorAll('button');
    var activeDisabled = false;
    for (var i = 0; i < btns.length; i++) {
      var d = Number(btns[i].dataset.dur);
      var dis = d > 0 && sec > 0 && d > sec * 1.3;
      btns[i].disabled = dis;
      if (d === state.durationSec && dis) activeDisabled = true;
    }
    if (activeDisabled) state.durationSec = 0;
    for (var j = 0; j < btns.length; j++) {
      btns[j].classList.toggle('active', Number(btns[j].dataset.dur) === state.durationSec);
    }
    updateDurationHint();
  }

  function updateDurationHint() {
    var sec = clipSec();
    if (!sec) {
      $('durHint').textContent = '成片会自动对齐配音';
    } else if (state.durationSec > 0) {
      $('durHint').textContent = '成片约 ' + state.durationSec + ' 秒 · 按实测配音语速自动配文案';
    } else if (sec > 600) {
      $('durHint').textContent = '原片 ' + fmtDur(sec * 1000) + '，默认完整生成前 10 分钟（可改选 30/45/60/90 秒）';
    } else if (sec > 180) {
      $('durHint').textContent = '原片 ' + fmtDur(sec * 1000) + '，完整生成（长视频耗时较久，请保持前台）';
    } else if (sec > 60) {
      $('durHint').textContent = '跟原片 ≈ ' + sec + ' 秒 · 完整生成，长视频渲染耗时较久';
    } else {
      $('durHint').textContent = '跟原片 ≈ ' + sec + ' 秒 · 文案字数自动匹配配音';
    }
  }

  function renderOptionSegs() {
    var ls = $('layoutSeg').querySelectorAll('button');
    for (var i = 0; i < ls.length; i++) ls[i].classList.toggle('active', ls[i].dataset.layout === cur().layout);
    var ss = $('speedSeg').querySelectorAll('button');
    for (var j = 0; j < ss.length; j++) ss[j].classList.toggle('active', Math.abs(Number(ss[j].dataset.speed) - cur().speed) < 0.01);
    var sy = $('syncSeg') ? $('syncSeg').querySelectorAll('button') : [];
    for (var sj = 0; sj < sy.length; sj++) sy[sj].classList.toggle('active', sy[sj].dataset.sync === cur().syncMode);
    $('duckSwitch').classList.toggle('on', cur().duck);
    $('duckSwitch').setAttribute('aria-checked', cur().duck ? 'true' : 'false');
    var cs = $('captionSeg') ? $('captionSeg').querySelectorAll('button') : [];
    for (var k = 0; k < cs.length; k++) cs[k].classList.toggle('active', cs[k].dataset.caption === cur().captionMode);
    if ($('crossSwitch')) {
      $('crossSwitch').classList.toggle('on', cur().crossStyle);
      $('crossSwitch').setAttribute('aria-checked', cur().crossStyle ? 'true' : 'false');
    }
    var ms = $('modeSeg') ? $('modeSeg').querySelectorAll('button') : [];
    for (var m = 0; m < ms.length; m++) ms[m].classList.toggle('active', (ms[m].dataset.mode === 'ai') === !!cur().aiMode);
    if ($('modeHint')) {
      if (!cur().aiMode) {
        $('modeHint').textContent = '本地离线免费：识别原声 / 画面场景自动解说；真正按画面人物、动作、剧情来写，请选 AI 精准解说（需在设置里填免费 API Key）。';
      } else if (!cur().aiApiKey) {
        $('modeHint').textContent = '还没有填写 AI API Key：请到「设置 → AI 精准解说」填好并保存（推荐智谱 glm-4.6v-flash 免费模型），否则会退回本地离线解说。';
      } else {
        $('modeHint').textContent = 'AI 精准解说已开启：将抽取关键画面帧交给 ' + (cur().aiModel || '视觉模型') + ' 真正看懂画面后写解说词（仅此模式需要联网）。';
      }
    }
  }

  function renderUpload() {
    show($('uploadEmpty'), !state.uploadBusy && !state.clip);
    show($('uploadLoading'), state.uploadBusy);
    show($('uploadFilled'), !state.uploadBusy && !!state.clip);
    if (state.clip) {
      var c = state.clip;
      $('clipThumb').src = c.preview || '';
      $('clipDur').textContent = fmtDur(c.durationMs);
      $('clipName').textContent = c.name || '我的片段';
      var parts = [];
      if (c.width && c.height) parts.push(c.width + '×' + c.height);
      if (c.sizeBytes) parts.push(fmtSize(c.sizeBytes));
      $('clipRes').textContent = parts[0] || '视频';
      $('clipSize').textContent = parts[1] || fmtSize(c.sizeBytes);
      $('uploadHint').textContent = '已选择 · 点击可更换';
    } else {
      $('uploadHint').textContent = '本地读取 · 不上传';
    }
  }

  // ------------------------------------------------------------ 渲染：首屏成片预览

  function renderHeroEmpty() {
    if (state.clip) {
      $('heroEmptyTitle').textContent = '视频已就绪，可以开始生成';
      $('heroEmptySub').textContent = '「' + (state.clip.name || '我的片段') + '」' + fmtDur(state.clip.durationMs) +
        ' · 生成时会先自动识别原声台词、分析画面场景；选好风格与配音后点「开始生成解说成片」';
      $('heroUploadBtn').textContent = '↻ 更换视频';
    } else {
      $('heroEmptyTitle').textContent = '你的解说成片会出现在这里';
      $('heroEmptySub').textContent = '上传后自动识别视频原声台词、分析画面场景，围绕视频内容写解说词、配神经网络人声、加字幕出片';
      $('heroUploadBtn').textContent = '＋ 上传视频，马上开始';
    }
  }

  function renderHeroBg(item, running) {
    // 预览区使用干净的深色背景，不再把封面放大虚化垫在视频两侧（避免成片看起来像“两层画面重叠”）
    var bg = $('heroBg');
    var stage = $('heroStage');
    if (bg) { bg.style.backgroundImage = ''; bg.classList.remove('show'); }
    stage.classList.remove('has-bg');
    stage.classList.toggle('has-result', !running && !state.error && !!item);
  }

  function setupHeroVideo(item) {
    var v = $('heroVideo');
    var res = $('heroResult');
    if (!item) {
      state.videoLoadedId = null;
      state.videoTriedAlt = false;
      try { v.pause(); } catch (e) {}
      v.removeAttribute('src');
      try { v.load(); } catch (e) {}
      res.classList.remove('failed');
      show($('heroVideoFail'), false);
      return;
    }
    v.poster = item.thumbPath ? thumbUri(item.id) : '';
    if (state.videoLoadedId !== item.id) {
      state.videoLoadedId = item.id;
      state.videoTriedAlt = false;
      res.classList.remove('failed');
      show($('heroVideoFail'), false);
      var src = fileVideoUrl(item);
      if (!src) {
        res.classList.add('failed');
        show($('heroVideoFail'), true);
      } else {
        try {
          v.src = src;
          v.load();
        } catch (e) {
          res.classList.add('failed');
          show($('heroVideoFail'), true);
        }
      }
    }
    updatePlayOverlay();
  }

  function updatePlayOverlay() {
    var r = $('heroResult'), v = $('heroVideo'), ov = $('heroPlayOverlay');
    if (!r || !v || !ov) return;
    var failed = r.classList.contains('failed');
    var playing = false;
    try { playing = !failed && !v.paused && !v.ended && v.readyState >= 2; } catch (e) {}
    ov.classList.toggle('playing', playing);
  }

  function tryPlayHero() {
    var item = currentResult();
    if (!item) { state.autoplayNext = false; return; }
    var r = $('heroResult'), v = $('heroVideo');
    if (r.classList.contains('failed')) { state.autoplayNext = false; return; }
    try {
      var p = v.play();
      if (p && p.catch) p.catch(function () { updatePlayOverlay(); });
    } catch (e) {}
    state.autoplayNext = false;
  }

  function toggleHeroPlay() {
    var item = currentResult();
    if (!item) return;
    var r = $('heroResult'), v = $('heroVideo');
    if (r.classList.contains('failed')) {
      try { Native.playVideo(item.id); } catch (e) {}
      return;
    }
    try {
      if (v.paused || v.ended) {
        if (v.ended) v.currentTime = 0;
        var p = v.play();
        if (p && p.catch) p.catch(function () { try { Native.playVideo(item.id); } catch (e) {} });
      } else {
        v.pause();
      }
    } catch (e) {
      try { Native.playVideo(item.id); } catch (e2) {}
    }
  }

  function renderHeroInfo(item) {
    $('heroTitle').textContent = item.title || '高能名场面';
    $('heroStyle').textContent = item.style || '影视解说';
    $('heroSummary').textContent = item.summary || ((item.style || '影视解说') + ' · ' + (item.voice || '本地配音') + ' · 本地引擎生成');
    var chips = [];
    if (item.durationMs) chips.push('时长 ' + fmtDur(item.durationMs));
    if (item.ratio) chips.push(item.ratio);
    if (item.resolution) chips.push(item.resolution);
    if (item.voice) chips.push('配音 ' + item.voice);
    if (item.style) chips.push(item.style);
    if (item.sizeBytes) chips.push(fmtSize(item.sizeBytes));
    if (item.model) chips.push(item.model);
    var html = chips.map(function (t) { return '<span>' + esc(t) + '</span>'; }).join('');
    if (item.savedUri) html += '<span class="saved">✓ 已存相册</span>';
    $('heroMeta').innerHTML = html;
    $('resSave').textContent = item.savedUri ? '✓ 已存相册' : '保存相册';
    $('heroScript').textContent = item.script || '（暂无文案）';
    var src = item.sourceScript || '';
    var norm = function (s) { return String(s || '').replace(/\s+/g, ''); };
    if (src && norm(src) !== norm(item.script)) {
      $('heroSource').textContent = src;
      show($('heroSourceWrap'), true);
    } else {
      $('heroSource').textContent = '';
      show($('heroSourceWrap'), false);
    }
  }

  function renderHero() {
    var running = state.job.running;
    var err = state.error;
    var item = currentResult();
    var showResult = !running && !err && !!item;
    var showError = !running && !!err;
    var showEmpty = !running && !err && !item;

    show($('heroEmpty'), showEmpty);
    show($('heroProgress'), running);
    show($('heroResult'), showResult);
    show($('heroError'), showError);
    show($('heroInfo'), showResult);
    show($('genPanel'), running);

    if (showEmpty) renderHeroEmpty();
    if (showError) $('heroErrorMsg').textContent = err || '生成失败，请重试';
    if (showResult) renderHeroInfo(item);

    renderHeroBg(item, running);

    var dot = $('previewDot');
    dot.classList.toggle('active', showResult);
    dot.classList.toggle('busy', running);
    dot.classList.toggle('err', showError);
    $('previewStateText').textContent = running ? '生成中' : showError ? '生成失败' : showResult ? '最新成片' : '等待生成';
    if (showResult && item.ratio) $('previewRatio').textContent = item.ratio === '16:9' ? '横屏 16:9' : (item.ratio === '9:16' ? '竖屏 9:16' : '原片 ' + item.ratio);
    else $('previewRatio').textContent = layoutLabel(cur().layout);

    setupHeroVideo(showResult ? item : null);
    if (running) updateProgressUI();
    if (showResult && state.autoplayNext) {
      var v = $('heroVideo');
      if (v.readyState >= 2) tryPlayHero();
      // 否则等 loadeddata 事件里再自动播放
    }
  }

  function renderCTA() {
    var running = state.job.running;
    var btn = $('startBtn');
    btn.disabled = running || !state.clip;
    $('startBtnText').textContent = running ? '正在生成成片…' : '开始生成解说成片';
    var note;
    if (running) {
      note = '成片生成中：识别原声台词 → 分析画面 → 写解说 → 配音渲染，顶部实时进度';
    } else if (!state.clip) {
      note = '先上传一段视频：先自动识别原声台词，再围绕视频生成解说，全程本地免费';
    } else {
      var sec = effectiveTargetSec();
      var eta = sec <= 30 ? '约 40 秒~1 分钟' : (sec <= 60 ? '约 1~2 分钟' : (sec <= 120 ? '约 2~4 分钟' : '约 3~6 分钟'));
      note = (cur().aiMode ? 'AI 精准解说 · ' : '本地离线 · ') + '约 ' + sec + ' 秒 · ' + layoutLabel(cur().layout) + ' · ' +
        STYLES[cur().style].name + ' · ' + currentVoice().name + ' · 预计 ' + eta +
        (sec > 60 ? ' · 长视频请保持前台' : '');
    }
    $('ctaNote').textContent = note;
  }

  // ------------------------------------------------------------ 进度

  function analysisBadges(a) {
    if (!a) return [];
    var out = [];
    out.push('抽检 ' + (a.sampleFrames || 0) + ' 帧');
    out.push('人物出镜 ' + (a.faceFrames || 0) + ' 帧');
    out.push('场景切换 ' + (a.sceneCuts || 0) + ' 处');
    out.push((a.highlights || 0) + ' 个高能点');
    if (a.hasAudio) out.push('原声响度已分析');
    return out;
  }

  function updateProgressUI() {
    var job = state.job;
    var pct = Math.max(0, Math.min(100, Math.round(job.shownPct)));
    if ($('progPctBig')) $('progPctBig').textContent = pct;
    if ($('progRing')) $('progRing').style.background = 'conic-gradient(#FFB648 ' + pct + '%, rgba(255,255,255,0.10) 0)';
    if ($('progFillBig')) $('progFillBig').style.width = pct + '%';
    if ($('progTitleBig')) $('progTitleBig').textContent = STAGE_NAMES[job.stage] || '正在本地生成…';
    if ($('progMsgBig')) $('progMsgBig').textContent = job.msg || '准备中…';
    var stages = document.querySelectorAll('#genPanel .stage-list .stage');
    for (var i = 0; i < stages.length; i++) {
      var idx = Number(stages[i].dataset.stage);
      stages[i].classList.toggle('done', idx < job.stage);
      stages[i].classList.toggle('active', idx === job.stage && job.running);
    }
  }

  function progressTick() {
    var job = state.job;
    if (!job.running) return;
    var upper = [33, 40.5, 68.5, 96, 99.3][job.stage] || 99.3;
    if (job.targetPct < upper - 0.6) job.targetPct = Math.min(upper - 0.5, job.targetPct + 0.03);
    var diff = job.targetPct - job.shownPct;
    if (diff > 0.02) {
      job.shownPct += Math.max(0.04, diff * 0.08);
      if (job.shownPct > job.targetPct) job.shownPct = job.targetPct;
    }
    updateProgressUI();
  }

  function renderScriptPreview(ev) {
    var text = '';
    if (ev.segments && ev.segments.length) {
      for (var i = 0; i < ev.segments.length; i++) {
        text += (ev.segments[i].voice || '') + (i < ev.segments.length - 1 ? '\n' : '');
      }
    } else {
      text = ev.script || '';
    }
    $('spTitle').textContent = ev.title || '解说文案';
    $('spText').textContent = text;
    var badges = [];
    if (ev.aiGenerated) badges.push('AI 视觉模型已看懂画面并撰写');
    if (ev.aiFallback) badges.push('AI 接口暂不可用 · 已自动改用本地智能解说');
    if (ev.timed) {
      badges.push('原声台词直接成稿 ' + ((ev.segments && ev.segments.length) || ev.sourceUsed || 0) + ' 句');
      badges.push('不添加串词 · 按原时间轴同步');
    } else if (ev.sourceChars > 0) {
      badges.push('已识别原声 ' + ev.sourceChars + ' 字');
    } else {
      badges.push('画面智能解说 · 自动匹配氛围');
    }
    if (ev.crossStyle) badges.push(ev.crossSkipped ? '交叉式解说 · 留白处听原声' : '交叉式解说 · 原声与旁白交替');
    if (ev.captionMode === 'none') badges.push('成片不显示字幕');
    else if (ev.captionMode === 'source') badges.push('字幕同步视频原声');
    if (ev.hintUsed > 0) badges.push('已结合 ' + ev.hintUsed + ' 条看点');
    if (ev.charsPerSec) badges.push('实测语速 ' + ev.charsPerSec + ' 字/秒');
    if (ev.targetSec) badges.push('目标 ' + ev.targetSec + ' 秒');
    badges = badges.concat(analysisBadges(ev.analysis));
    $('spAnalysis').innerHTML = badges.map(function (t) { return '<span>' + esc(t) + '</span>'; }).join('');
    show($('scriptPreviewBox'), true);
  }

  // ------------------------------------------------------------ 渲染：作品与弹层

  function renderWorks() {
    var list = state.history || [];
    $('worksSub').textContent = list.length
      ? '共 ' + list.length + ' 条解说成片 · 点击可播放、保存相册、分享'
      : '还没有作品，去创作第一条吧';
    show($('worksEmpty'), list.length === 0);
    show($('worksGrid'), list.length > 0);
    var badge = $('worksBadge');
    badge.textContent = list.length;
    badge.classList.toggle('hidden', list.length === 0);
    if (!list.length) { $('worksGrid').innerHTML = ''; return; }
    var html = '';
    for (var i = 0; i < list.length; i++) {
      var v = list[i];
      html += '<button class="work-card" data-id="' + esc(v.id) + '">' +
        '<div class="work-thumb">' +
        (v.thumbPath ? '<img src="' + esc(thumbUri(v.id)) + '" alt="">' : '<span class="noimg">🎬</span>') +
        '<span class="style-tag">' + esc(v.style || '影视解说') + '</span>' +
        (v.savedUri ? '<span class="saved-tag">✓ 相册</span>' : '') +
        '<span class="w-play">▶</span>' +
        '<span class="thumb-dur">' + fmtDur(v.durationMs) + '</span>' +
        '</div>' +
        '<div class="work-info">' +
        '<div class="work-title">' + esc(v.title || '高能名场面') + '</div>' +
        '<div class="work-tags">' +
        '<span>' + esc(v.voice || '本地配音') + '</span>' +
        '<span>' + esc(v.ratio || '') + '</span>' +
        '<span>' + esc(fmtDate(v.createdAt)) + '</span>' +
        '</div>' +
        '</div>' +
        '</button>';
    }
    $('worksGrid').innerHTML = html;
    var cards = $('worksGrid').querySelectorAll('.work-card');
    for (var k = 0; k < cards.length; k++) {
      cards[k].addEventListener('click', function () { openSheet(this.dataset.id); });
    }
  }

  function openSheet(id) {
    state.sheetId = id;
    state.deleteArm = null;
    renderSheet();
    $('sheetMask').classList.remove('hidden');
    document.body.classList.add('no-scroll');
  }

  function closeSheet() {
    $('sheetMask').classList.add('hidden');
    document.body.classList.remove('no-scroll');
    state.sheetId = null;
    state.deleteArm = null;
  }

  function renderSheet() {
    var item = state.sheetId ? findItem(state.sheetId) : null;
    if (!item) { closeSheet(); return; }
    var chips = [];
    if (item.durationMs) chips.push('时长 ' + fmtDur(item.durationMs));
    if (item.resolution) chips.push(item.resolution);
    if (item.voice) chips.push('配音 ' + item.voice);
    if (item.sizeBytes) chips.push(fmtSize(item.sizeBytes));
    chips.push(fmtDate(item.createdAt));
    var html = '<div class="sheet-grip"></div>' +
      '<div class="sheet-thumb" id="sheetPlay">' +
      (item.thumbPath ? '<img src="' + esc(thumbUri(item.id)) + '" alt="">' : '<div class="noimg">🎬</div>') +
      '<button class="play-overlay" aria-label="播放"><svg viewBox="0 0 24 24" width="26" height="26"><path d="M8 5.5v13l11-6.5-11-6.5z" fill="#1A1206"/></svg></button>' +
      '<span class="thumb-dur">' + fmtDur(item.durationMs) + '</span>' +
      '</div>' +
      '<div class="sheet-title">' + esc(item.title || '高能名场面') + '</div>' +
      '<div class="sheet-meta"><span style="color:var(--gold)">' + esc(item.style || '影视解说') + '</span>' +
      chips.map(function (t) { return '<span>' + esc(t) + '</span>'; }).join('') +
      (item.savedUri ? '<span style="color:var(--ok)">✓ 已存相册</span>' : '') + '</div>' +
      (item.summary ? '<div class="sheet-summary">' + esc(item.summary) + '</div>' : '') +
      '<div class="sheet-actions">' +
      '<button class="primary-btn wide" id="sheetPlayBtn">▶ 全屏播放成片</button>' +
      '<button class="ghost-btn" id="sheetSaveBtn">' + (item.savedUri ? '⬇ 再存一份' : '⬇ 保存到相册') + '</button>' +
      '<button class="ghost-btn" id="sheetShareBtn">↗ 分享</button>' +
      '<button class="ghost-btn wide' + (state.deleteArm === item.id ? ' sheet-del-confirm' : '') + '" id="sheetDelBtn">' + (state.deleteArm === item.id ? '再点一次确认删除' : '🗑 删除作品') + '</button>' +
      '</div>' +
      (item.script ? '<div class="sheet-script">' + esc(item.script) + '</div>' : '') +
      (item.sourceScript && String(item.sourceScript).replace(/\s+/g, '') !== String(item.script || '').replace(/\s+/g, '')
        ? '<div class="sheet-sub-label">视频原声识别文案</div><div class="sheet-script source">' + esc(item.sourceScript) + '</div>' : '');
    $('workSheet').innerHTML = html;
    $('sheetPlay').addEventListener('click', function () { Native.playVideo(item.id); });
    $('sheetPlayBtn').addEventListener('click', function () { Native.playVideo(item.id); });
    $('sheetSaveBtn').addEventListener('click', function () {
      toast('正在保存到相册…');
      Native.saveToGallery(item.id);
    });
    $('sheetShareBtn').addEventListener('click', function () { Native.shareVideo(item.id); });
    $('sheetDelBtn').addEventListener('click', function () {
      if (state.deleteArm !== item.id) {
        state.deleteArm = item.id;
        renderSheet();
        toast('再点一次即可删除');
      } else {
        state.deleteArm = null;
        Native.deleteVideo(item.id);
      }
    });
  }

  // ------------------------------------------------------------ 事件处理

  function applyClip(ev) {
    state.uploadBusy = false;
    if (!ev.ok) {
      renderUpload();
      toast(ev.message || '视频读取失败');
      return;
    }
    state.clip = {
      path: ev.path, name: ev.name, durationMs: ev.durationMs,
      width: ev.width, height: ev.height, sizeBytes: ev.sizeBytes, preview: ev.preview
    };
    state.error = null;
    // 换了新视频，旧视频的剧情提示不能沿用，避免解说张冠李戴
    if ($('plotHint')) { $('plotHint').value = ''; }
    if ($('plotHintCount')) { $('plotHintCount').textContent = '0 / 160'; }
    renderUpload();
    renderDurSeg();
    renderHero();
    renderCTA();
    toast('视频已就绪：' + fmtDur(ev.durationMs) + ' · 生成时会自动识别原声台词并围绕视频解说');
  }

  function handleEvent(ev) {
    if (!ev || !ev.type) return;
    switch (ev.type) {
      case 'video_picked':
        applyClip(ev);
        break;
      case 'video_cancel':
        state.uploadBusy = false;
        renderUpload();
        break;
      case 'job_progress':
        state.job.running = true;
        state.job.stage = Number(ev.stage || 0);
        state.job.targetPct = Math.max(state.job.targetPct, Number(ev.overall || 0));
        if (ev.message) state.job.msg = ev.message;
        state.error = null;
        updateProgressUI();
        break;
      case 'job_script':
        state.job.script = ev;
        state.job.title = ev.title || '';
        renderScriptPreview(ev);
        break;
      case 'job_done':
        state.job.running = false;
        state.job.shownPct = 100;
        state.job.targetPct = 100;
        state.error = null;
        state.preview = { voice: null, state: null, message: '' };
        if (ev.item) {
          state.history = state.history.filter(function (x) { return x.id !== ev.item.id; });
          state.history.unshift(ev.item);
          state.resultId = ev.item.id;
          state.videoLoadedId = null;
          state.videoTriedAlt = false;
        }
        state.autoplayNext = (state.page === 'create');
        renderWorks();
        renderCTA();
        renderVoices();
        if (state.page === 'create') {
          renderHero();
          try { window.scrollTo({ top: 0, behavior: 'smooth' }); } catch (e) { window.scrollTo(0, 0); }
        }
        toast('成片已生成，顶部可立即预览 🎉');
        break;
      case 'job_error':
        state.job.running = false;
        state.error = ev.message || '生成失败，请重试';
        state.autoplayNext = false;
        renderCTA();
        renderVoices();
        renderHero();
        try { window.scrollTo({ top: 0, behavior: 'smooth' }); } catch (e) { window.scrollTo(0, 0); }
        toast('生成失败');
        break;
      case 'job_cancelled':
        state.job.running = false;
        state.autoplayNext = false;
        renderCTA();
        renderVoices();
        renderHero();
        toast('已取消生成');
        break;
      case 'voice_preview':
        if (ev.ok === false) { toast(ev.message || '成片生成中，稍后再试听'); break; }
        if (ev.state === 'loading') {
          state.preview = { voice: ev.voice, state: 'loading', message: '' };
        } else if (ev.state === 'playing') {
          state.preview = { voice: ev.voice, state: 'playing', message: '' };
        } else if (ev.state === 'error') {
          state.preview = { voice: ev.voice, state: 'error', message: ev.message || '试听失败' };
          toast(ev.message || '试听失败');
        } else {
          state.preview = { voice: ev.voice || state.preview.voice, state: 'idle', message: '' };
        }
        renderVoices();
        break;
      case 'saved':
        if (ev.id) {
          var it = findItem(ev.id);
          if (it && ev.ok) it.savedUri = ev.uri || 'saved';
        }
        renderWorks();
        if (state.resultId) renderHero();
        if (state.sheetId && !$('sheetMask').classList.contains('hidden')) renderSheet();
        if (ev.message) toast(ev.message);
        break;
      case 'deleted':
        if (ev.ok) {
          state.history = state.history.filter(function (x) { return x.id !== ev.id; });
          if (state.resultId === ev.id) {
            state.resultId = state.history.length ? state.history[0].id : null;
            state.videoLoadedId = null;
          }
          if (state.sheetId === ev.id) closeSheet();
          renderWorks();
          renderHero();
          toast('作品已删除');
        } else {
          toast('删除失败');
        }
        break;
      case 'ai_models':
        state.aiModelsLoading = false;
        if ($('fetchModelsBtn')) { $('fetchModelsBtn').disabled = false; $('fetchModelsBtn').textContent = '🔄 用 Key 拉取可用模型'; }
        if (ev.ok && ev.models && ev.models.length) {
          state.aiModels = ev.models;
          var visionCount = 0;
          for (var mi = 0; mi < ev.models.length; mi++) if (isVisionModelId(ev.models[mi])) visionCount++;
          var curM = ($('aiModel') && $('aiModel').value ? $('aiModel').value : '').trim();
          // 关键：绝不自动选中不支持看图的文本模型；当前模型为空、不在列表里、或属于拉取到的非视觉模型时，自动改成推荐视觉模型
          if (!curM || displayAiModels().indexOf(curM) < 0 || (ev.models.indexOf(curM) >= 0 && !isVisionModelId(curM))) {
            if ($('aiModel')) $('aiModel').value = pickDefaultVisionModel();
          }
          renderAiModelChips();
          if (visionCount > 0) {
            setAiModelsHint('已拉取 ' + ev.models.length + ' 个模型（含 ' + visionCount + ' 个视觉模型）；已优先显示 👁视觉 模型，直接点选即可，推荐 glm-4.6v-flash');
          } else {
            setAiModelsHint('已拉取 ' + ev.models.length + ' 个账号模型，但接口返回里没有视觉模型（多为文本模型，不能看图）；已固定保留前面的智谱视觉模型，请直接选 glm-4.6v-flash（免费推荐）');
          }
        } else {
          var reason = ev.message || '接口未返回模型';
          if (isZhipuBase()) useZhipuFallback(reason);
          else { setAiModelsHint('拉取失败：' + reason + '，请手动填写支持看图的视觉模型名'); }
          if ($('aiModel') && !isVisionModelId($('aiModel').value)) $('aiModel').value = '';
        }
        break;
      case 'toast':
        if (ev.message) toast(ev.message);
        break;
      default:
        break;
    }
  }

  window.__onNative = function (jsonStr) {
    var ev;
    try { ev = JSON.parse(jsonStr); } catch (e) { return; }
    handleEvent(ev);
  };

  window.__onResume = function () {
    try {
      var b = JSON.parse(Native.getBootstrap());
      if (b.history) state.history = b.history;
      if (state.resultId && !findItem(state.resultId)) {
        state.resultId = state.history.length ? state.history[0].id : null;
        state.videoLoadedId = null;
      }
      if (!state.resultId && state.history.length && !state.job.running) state.resultId = state.history[0].id;
      renderWorks();
      renderHero();
    } catch (e) {}
  };

  window.__onBack = function () {
    if (!$('sheetMask').classList.contains('hidden')) {
      closeSheet();
      return '1';
    }
    if (state.job.running) {
      toast('成片正在本地生成中，请稍候…');
      return '1';
    }
    if (state.page !== 'create') {
      switchTab('create');
      return '1';
    }
    return '0';
  };

  // ------------------------------------------------------------ 开始 / 取消生成

  function startJob() {
    if (state.job.running) return;
    if (!state.clip) {
      toast('请先上传一段视频');
      return;
    }
    if (cur().aiMode && !cur().aiApiKey) {
      switchTab('settings');
      toast('AI 精准解说需要先在设置里填写 API Key；不想填可切回本地离线解说');
      return;
    }
    state.error = null;
    if (state.persistTimer) { clearTimeout(state.persistTimer); state.persistTimer = null; }
    persistSettings(true);
    // 试听中的音频停掉，避免和配音合成抢资源
    try { Native.stopVoicePreview(); } catch (e) {}
    state.preview = { voice: null, state: null, message: '' };
    pauseHeroVideo();
    state.autoplayNext = false;
    state.job = {
      running: true, stage: 0, targetPct: 1.5, shownPct: 0,
      msg: '正在启动本地解说引擎…', script: null, title: '', startedAt: Date.now()
    };
    show($('scriptPreviewBox'), false);
    $('spText').textContent = '';
    $('spAnalysis').innerHTML = '';
    $('cancelBtn').disabled = false;
    $('cancelBtn').textContent = '取消生成';
    renderHero();
    renderCTA();
    renderVoices();
    updateProgressUI();
    var plan = {
      videoPath: state.clip.path,
      style: cur().style,
      durationSec: state.durationSec,
      layout: cur().layout,
      speed: cur().speed,
      syncMode: cur().syncMode,
      voice: cur().voice,
      duckPct: cur().duck ? 20 : 0,
      captionMode: cur().captionMode,
      crossStyle: cur().crossStyle,
      aiMode: !!cur().aiMode,
      hint: ($('plotHint') && $('plotHint').value ? $('plotHint').value : '').trim()
    };
    try {
      Native.startJob(JSON.stringify(plan));
    } catch (e) {
      state.job.running = false;
      state.error = '启动失败：' + (e && e.message ? e.message : '未知错误');
      renderHero();
      renderCTA();
      renderVoices();
      return;
    }
    try { window.scrollTo({ top: 0, behavior: 'smooth' }); } catch (e2) { window.scrollTo(0, 0); }
  }

  function cancelJob() {
    if (!state.job.running) return;
    $('cancelBtn').disabled = true;
    $('cancelBtn').textContent = '正在取消…';
    try { Native.cancelJob(); } catch (e) {}
    setTimeout(function () {
      if (state.job.running) {
        $('cancelBtn').disabled = false;
        $('cancelBtn').textContent = '取消生成';
      }
    }, 2500);
  }

  function pauseHeroVideo() {
    try { $('heroVideo').pause(); } catch (e) {}
    updatePlayOverlay();
  }

  // ------------------------------------------------------------ 上传 / 试听交互

  function pickClip() {
    if (state.job.running) { toast('正在生成中，请稍候'); return; }
    state.uploadBusy = true;
    renderUpload();
    try { Native.pickVideo(); } catch (e) {
      state.uploadBusy = false;
      renderUpload();
      toast('无法打开视频选择器');
    }
  }

  function onListenClick(voiceId) {
    if (state.job.running) { toast('成片生成中，完成后再试听音色'); return; }
    var p = state.preview || {};
    if (p.voice === voiceId && p.state === 'playing') {
      state.preview = { voice: voiceId, state: 'idle', message: '' };
      try { Native.stopVoicePreview(); } catch (e) {}
      renderVoices();
      return;
    }
    state.preview = { voice: voiceId, state: 'loading', message: '' };
    renderVoices();
    try { Native.previewVoice(voiceId); } catch (e) {
      state.preview = { voice: voiceId, state: 'error', message: '试听调用失败' };
      renderVoices();
      toast('试听调用失败');
    }
  }

  function selectVoice(voiceId) {
    state.settings.voice = normVoice(voiceId);
    renderVoices();
    renderHero();
    renderCTA();
    schedulePersist();
  }

  // ------------------------------------------------------------ 页面切换 / 绑定

  function switchTab(tab) {
    if (tab !== 'create') pauseHeroVideo();
    state.page = tab;
    var pages = document.querySelectorAll('.page');
    for (var i = 0; i < pages.length; i++) pages[i].classList.toggle('active', pages[i].id === 'page-' + tab);
    var tabs = document.querySelectorAll('.tabbar .tab');
    for (var j = 0; j < tabs.length; j++) tabs[j].classList.toggle('active', tabs[j].dataset.tab === tab);
    if (tab === 'settings') {
      renderAiInputs();
      renderOptionSegs();
      // 已有 Key 且还没拉取过模型：进入设置页自动拉取一次
      var autoKey = cur().aiApiKey || '';
      var autoBase = cur().aiBaseUrl || 'https://open.bigmodel.cn/api/paas/v4';
      if (autoKey && autoKey.length >= 8 && state.aiModelsFetchedKey !== autoKey + '|' + autoBase) {
        setTimeout(function () { if (state.page === 'settings') fetchAiModels(false); }, 120);
      }
    } else if (tab === 'works') {
      renderWorks();
    } else if (tab === 'create') {
      renderOptionSegs();
      renderHero();
      renderCTA();
      renderDurSeg();
    }
    window.scrollTo(0, 0);
  }

  function bindHeroVideo() {
    var v = $('heroVideo');
    v.addEventListener('play', function () {
      $('heroResult').classList.remove('failed');
      updatePlayOverlay();
    });
    v.addEventListener('pause', updatePlayOverlay);
    v.addEventListener('ended', function () { updatePlayOverlay(); });
    v.addEventListener('loadeddata', function () {
      $('heroResult').classList.remove('failed');
      show($('heroVideoFail'), false);
      updatePlayOverlay();
      if (state.autoplayNext && state.page === 'create') tryPlayHero();
    });
    v.addEventListener('error', function () {
      var item = currentResult();
      if (!item || state.videoLoadedId !== item.id || state.job.running) return;
      var alt = contentVideoUrl(item);
      if (alt && !state.videoTriedAlt && alt !== v.src) {
        state.videoTriedAlt = true;
        try { v.src = alt; v.load(); return; } catch (e) {}
      }
      $('heroResult').classList.add('failed');
      show($('heroVideoFail'), true);
      state.autoplayNext = false;
      updatePlayOverlay();
    });
    $('heroPlayOverlay').addEventListener('click', function (e) {
      e.stopPropagation();
      toggleHeroPlay();
    });
    $('heroStage').addEventListener('click', function (e) {
      if (state.job.running || state.error) return;
      var id = e.target && e.target.id;
      if (id === 'heroResult' || id === 'heroBg' || id === 'heroVideoFail') toggleHeroPlay();
    });
  }

  function bindEvents() {
    // 顶栏
    $('quickSettings').addEventListener('click', function () { switchTab('settings'); });

    // 底部导航
    var tabs = document.querySelectorAll('.tabbar .tab');
    for (var i = 0; i < tabs.length; i++) {
      tabs[i].addEventListener('click', function () { switchTab(this.dataset.tab); });
    }

    // 首屏预览区
    $('heroUploadBtn').addEventListener('click', pickClip);
    $('resPlay').addEventListener('click', function () {
      var item = currentResult();
      if (item) { pauseHeroVideo(); try { Native.playVideo(item.id); } catch (e) {} }
    });
    $('resSave').addEventListener('click', function () {
      var item = currentResult();
      if (!item) return;
      if (item.savedUri) { toast('已在相册里啦'); return; }
      toast('正在保存到相册…');
      try { Native.saveToGallery(item.id); } catch (e) { toast('保存调用失败'); }
    });
    $('resShare').addEventListener('click', function () {
      var item = currentResult();
      if (item) { try { Native.shareVideo(item.id); } catch (e) {} }
    });
    $('resAgain').addEventListener('click', function () {
      var card = $('uploadCard');
      try { card.scrollIntoView({ behavior: 'smooth', block: 'start' }); } catch (e) { card.scrollIntoView(); }
      toast('换个风格或音色，再点「开始生成解说成片」');
    });
    $('resWorks').addEventListener('click', function () { switchTab('works'); });
    $('errRetry').addEventListener('click', function () {
      state.error = null;
      if (state.clip) startJob();
      else { renderHero(); pickClip(); }
    });
    $('errClose').addEventListener('click', function () {
      state.error = null;
      renderHero();
    });

    // 上传
    $('uploadEmpty').addEventListener('click', pickClip);
    $('replaceClip').addEventListener('click', pickClip);
    $('removeClip').addEventListener('click', function () {
      if (state.job.running) return;
      state.clip = null;
      state.durationSec = 0;
      state.error = null;
      renderUpload();
      renderDurSeg();
      renderHero();
      renderCTA();
    });

    // 风格
    $('styleScroll').addEventListener('click', function (e) {
      var b = e.target.closest ? e.target.closest('.style-chip') : null;
      if (!b) return;
      state.settings.style = STYLES[b.dataset.style] ? b.dataset.style : 'suspense';
      renderStyles();
      renderHero();
      renderCTA();
      schedulePersist();
    });

    // 本段看点 / 剧情提示
    if ($('plotHint')) {
      $('plotHint').addEventListener('input', function () {
        var n = (this.value || '').length;
        if ($('plotHintCount')) $('plotHintCount').textContent = n + ' / 160';
      });
    }

    // 解说模式：本地 / AI 精准
    if ($('modeSeg')) {
      $('modeSeg').addEventListener('click', function (e) {
        var b = e.target.closest ? e.target.closest('button') : null;
        if (!b) return;
        state.settings.aiMode = b.dataset.mode === 'ai';
        renderOptionSegs();
        renderCTA();
        schedulePersist();
        if (state.settings.aiMode && !state.settings.aiApiKey) {
          toast('AI 精准解说需要 API Key，请到「设置」填写（推荐智谱免费 glm-4.6v-flash）');
        }
      });
    }
    if ($('fetchModelsBtn')) {
      $('fetchModelsBtn').addEventListener('click', function () { fetchAiModels(true); });
    }
    if ($('aiModelChips')) {
      $('aiModelChips').addEventListener('click', function (e) {
        var b = e.target.closest ? e.target.closest('button[data-ai-model]') : null;
        if (!b) return;
        if ($('aiModel')) $('aiModel').value = b.dataset.aiModel;
        renderAiModelChips();
        if (isVisionModelId(b.dataset.aiModel)) toast('已选择视觉模型：' + b.dataset.aiModel);
        else toast('注意：' + b.dataset.aiModel + ' 可能不支持看图，建议改选带 👁视觉 的 glm-4.6v-flash');
      });
    }
    if ($('aiModel')) {
      $('aiModel').addEventListener('input', renderAiModelChips);
    }
    if ($('aiKey')) {
      $('aiKey').addEventListener('change', function () {
        state.aiModelsFetchedKey = '';
        if (($('aiKey').value || '').trim().length >= 8) fetchAiModels(false);
      });
    }
    if ($('saveAiBtn')) {
      $('saveAiBtn').addEventListener('click', function () {
        try {
          if (Native.stopVoicePreview) Native.stopVoicePreview();
        } catch (e0) {}
        state.preview = { voice: null, state: null, message: '' };
        state.settings.aiApiKey = ($('aiKey').value || '').trim();
        state.settings.aiBaseUrl = ($('aiBase').value || '').trim() || 'https://open.bigmodel.cn/api/paas/v4';
        state.settings.aiModel = ($('aiModel').value || '').trim() || 'glm-4.6v-flash';
        if (persistSettings(false)) {
          renderOptionSegs();
          renderCTA();
          toast(state.settings.hasAiKey ? 'AI 配置已保存 ✓' : '已保存（API Key 为空，AI 模式不可用）');
          if (state.settings.hasAiKey && !state.aiModels.length) {
            state.aiModelsFetchedKey = '';
            fetchAiModels(false);
          }
        }
      });
    }
    if ($('aiToggleKey')) {
      $('aiToggleKey').addEventListener('click', function () {
        var inp = $('aiKey');
        if (inp.type === 'password') { inp.type = 'text'; this.textContent = '隐藏'; }
        else { inp.type = 'password'; this.textContent = '显示'; }
      });
    }

    // 设置页：复制 QQ / 群号 / 开源链接，打开开源地址
    document.addEventListener('click', function (e) {
      var b = e.target.closest ? e.target.closest('.copy-btn') : null;
      if (b) {
        var text = b.dataset.copy || '';
        try {
          Native.copyText(text);
          toast('已复制：' + text);
        } catch (err) {
          toast('复制失败，请手动长按复制');
        }
        return;
      }
      var a = e.target.closest ? e.target.closest('.open-link') : null;
      if (a) {
        var url = a.dataset.url || '';
        if (!url) return;
        try {
          if (Native.openUrl) Native.openUrl(url);
          else toast('请在浏览器打开：' + url);
        } catch (err2) {
          toast('无法打开链接，请复制后在浏览器访问');
        }
      }
    });

    // 音色
    $('voiceList').addEventListener('click', function (e) {
      var listen = e.target.closest ? e.target.closest('.voice-listen') : null;
      if (listen) {
        if (listen.disabled) return;
        onListenClick(listen.dataset.listen);
        return;
      }
      var card = e.target.closest ? e.target.closest('.voice-card') : null;
      if (card) selectVoice(card.dataset.voice);
    });
    $('voiceList').addEventListener('keydown', function (e) {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      var card = e.target.closest ? e.target.closest('.voice-card') : null;
      if (card && e.target === card) { e.preventDefault(); selectVoice(card.dataset.voice); }
    });

    // 成片设置
    $('durSeg').addEventListener('click', function (e) {
      var b = e.target.closest ? e.target.closest('button') : null;
      if (!b || b.disabled) return;
      state.durationSec = Number(b.dataset.dur);
      renderDurSeg();
      renderCTA();
    });
    $('layoutSeg').addEventListener('click', function (e) {
      var b = e.target.closest ? e.target.closest('button') : null;
      if (!b) return;
      state.settings.layout = (b.dataset.layout === 'landscape' || b.dataset.layout === 'vertical') ? b.dataset.layout : 'source';
      renderOptionSegs();
      renderHero();
      renderCTA();
      schedulePersist();
    });
    $('syncSeg').addEventListener('click', function (e) {
      var b = e.target.closest ? e.target.closest('button') : null;
      if (!b) return;
      var v = b.dataset.sync;
      state.settings.syncMode = (v === 'standard' || v === 'strict') ? v : 'accurate';
      renderOptionSegs();
      renderCTA();
      schedulePersist();
    });
    $('speedSeg').addEventListener('click', function (e) {
      var b = e.target.closest ? e.target.closest('button') : null;
      if (!b) return;
      state.settings.speed = Number(b.dataset.speed);
      renderOptionSegs();
      renderCTA();
      schedulePersist();
    });
    $('duckSwitch').addEventListener('click', function () {
      state.settings.duck = !state.settings.duck;
      renderOptionSegs();
      schedulePersist();
    });
    if ($('captionSeg')) {
      $('captionSeg').addEventListener('click', function (e) {
        var b = e.target.closest ? e.target.closest('button') : null;
        if (!b) return;
        state.settings.captionMode = (b.dataset.caption === 'none' || b.dataset.caption === 'source') ? b.dataset.caption : 'narration';
        renderOptionSegs();
        schedulePersist();
      });
    }
    if ($('crossSwitch')) {
      $('crossSwitch').addEventListener('click', function () {
        state.settings.crossStyle = !state.settings.crossStyle;
        renderOptionSegs();
        schedulePersist();
      });
    }

    // 生成 / 取消
    $('startBtn').addEventListener('click', startJob);
    $('cancelBtn').addEventListener('click', cancelJob);
    $('goCreate').addEventListener('click', function () { switchTab('create'); });

    // 作品弹层
    $('sheetMask').addEventListener('click', function (e) {
      if (e.target === $('sheetMask')) closeSheet();
    });
  }

  // ------------------------------------------------------------ 启动

  function boot() {
    var b = null;
    try { b = JSON.parse(Native.getBootstrap()); } catch (e) {}
    b = b || {};
    state.voices = (b.voices && b.voices.length) ? b.voices : DEFAULT_VOICES.slice();
    state.settings = normalizeSettings(b.settings);
    state.history = b.history || [];
    state.resultId = state.history.length ? state.history[0].id : null;
    state.durationSec = 0;

    buildStyleChips();
    bindHeroVideo();
    bindEvents();

    if (b.version) $('aboutVersion').textContent = 'v' + String(b.version).replace(/^v/i, '');

    renderStyles();
    renderVoices();
    renderOptionSegs();
    renderUpload();
    renderDurSeg();
    renderCTA();
    renderWorks();

    // 从后台任务恢复进度
    try {
      var eng = b.engine || {};
      var le = eng.lastEvent;
      if (eng.running) {
        state.job = { running: true, stage: 0, targetPct: 5, shownPct: 5, msg: '任务继续生成中…', script: null, title: '', startedAt: eng.startedAt || Date.now() };
        if (le && le.type === 'job_progress') {
          state.job.stage = Number(le.stage || 0);
          state.job.targetPct = Math.max(5, Number(le.overall || 5));
          state.job.shownPct = Math.max(0, state.job.targetPct - 2);
          state.job.msg = le.message || state.job.msg;
        } else if (le && le.type === 'job_script') {
          state.job.stage = 1;
          state.job.targetPct = 40;
          state.job.shownPct = 36;
          state.job.msg = '文案已就绪，正在合成配音…';
          handleEvent(le);
        }
      }
    } catch (e) {}

    renderHero();
    renderCTA();
    setInterval(progressTick, 120);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
