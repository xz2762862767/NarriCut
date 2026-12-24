(function () {
  var settings = { voice: 'melo', style: 'story', layout: 'source', speed: 1, syncMode: 'accurate', duck: true, captionMode: 'narration', crossStyle: true, aiMode: false, aiApiKey: '', aiBaseUrl: 'https://open.bigmodel.cn/api/paas/v4', aiModel: 'glm-4.6v-flash' };
  var voices = [
    { id: 'melo', name: '标准女声', desc: '自然清亮 · 短视频解说范', tag: '推荐', neural: true },
    { id: 'narrator', name: '故事男声', desc: '低沉磁性 · 抖音影视解说范', tag: '新', neural: true },
    { id: 'chaowen', name: '沉稳男声', desc: '磁性低沉 · 电影旁白感', tag: '男声', neural: true },
    { id: 'yunjian', name: '云健', desc: '热血解说 · 体育/高燃感（在线）', tag: '在线', neural: false, online: true },
    { id: 'yunxi', name: '云希', desc: '阳光少年 · 轻快吐槽感（在线）', tag: '在线', neural: false, online: true },
    { id: 'yunxia', name: '云夏', desc: '少年感 · 活泼机灵（在线）', tag: '在线', neural: false, online: true },
    { id: 'yunyang', name: '云扬', desc: '播音腔 · 沉稳叙事（在线）', tag: '在线', neural: false, online: true },
    { id: 'system', name: '系统语音', desc: '手机自带引擎 · 备用', tag: '备用', neural: false }
  ];
  var scriptText = '先听原声：注意看这个男人叫小帅。悬念一下就起来了。\n原声里说：他手里拿着一张泛黄的照片。细节直接拉满。\n对面的男人却笑了，气氛瞬间就不对劲了。\n注意这句台词：下一秒对方掏出了同一张照片。越看越不对劲。\n高能处的原声：背面写着一行字。信息量有点大。\n可就在下一秒，故事突然拐了个弯。好戏还在后头。\n记住最后这句：小帅整个人都愣住了。千万别走神。\n看到最后才明白，真正的后劲，才刚刚开始。';
  var sourceText = '注意看这个男人叫小帅，他手里拿着一张泛黄的照片，对面的男人却笑了，下一秒对方掏出了同一张照片，背面写着一行字，小帅整个人都愣住了。';
  var freshItem = {
    id: 'ftnew', title: '注意看，高能反转就在这一秒', style: '爆款悬疑', voice: '标准女声',
    summary: '已识别原声 58 字并融入解说 · 本地画面分析：抽检 18 帧，人物出镜 10 帧，场景切换 4 处，高能点 0:12、0:31',
    sourceScript: sourceText,
    script: scriptText, model: '本地神经网络 · 女声', resolution: '1080×1920', ratio: '9:16',
    durationMs: 45000, sizeBytes: 29400000, createdAt: Date.now() - 1200 * 1000,
    filePath: '/x', thumbPath: 'thumbs/demo.jpg', previewSrc: 'thumbs/demo.mp4', savedUri: ''
  };
  var history = [
    freshItem,
    {
      id: 'ft2', title: '慢下来，才看得见这份温柔', style: '走心温情', voice: '标准女声',
      summary: '本地画面分析：抽检 14 帧，人物出镜 8 帧，场景切换 2 处，节奏整体平稳', sourceScript: '',
      script: '有些故事，不需要台词，一个镜头就够了。\n慢下来看，这一段藏着最戳人的温柔。',
      model: '本地神经网络 · 女声', resolution: '1920×1080', ratio: '16:9',
      durationMs: 30000, sizeBytes: 21500000, createdAt: Date.now() - 2 * 86400 * 1000,
      filePath: '/x', thumbPath: 'thumbs/ft2.jpg', savedUri: 'content://saved'
    }
  ];
  if (location.hash === '#fresh') history = [];
  var running = false;
  var timers = [];

  function ev(o) { window.__onNative(JSON.stringify(o)); }

  window.Native = {
    getBootstrap: function () {
      return JSON.stringify({ settings: settings, voices: voices, history: history, engine: { running: running }, version: '7.0.0', sdk: 34 });
    },
    saveSettings: function (json) {
      settings = JSON.parse(json);
      return JSON.stringify({ ok: true, settings: settings });
    },
    pickVideo: function () {
      setTimeout(function () {
        ev({
          type: 'video_picked', ok: true, path: '/data/clip.mp4', name: '剑侠高燃片段_4K.mp4',
          durationMs: 45300, width: 1920, height: 1080, sizeBytes: 48234496, preview: 'thumbs/demo.jpg'
        });
      }, 350);
    },
    previewVoice: function (voice) {
      ev({ type: 'voice_preview', voice: voice, state: 'loading' });
      timers.push(setTimeout(function () { ev({ type: 'voice_preview', voice: voice, state: 'playing' }); }, 700));
      timers.push(setTimeout(function () { ev({ type: 'voice_preview', voice: voice, state: 'done' }); }, 2300));
    },
    stopVoicePreview: function () {
      timers.forEach(clearTimeout); timers = [];
      ev({ type: 'voice_preview', state: 'stopped' });
    },
    startJob: function () {
      running = true;
      ev({ type: 'job_progress', stage: 0, overall: 4, message: '正在本地抽帧，分析画面、人物出镜与声音节奏…' });
      timers.push(setTimeout(function () {
        ev({ type: 'job_progress', stage: 0, overall: 18, message: '正在分析画面 8/18 · 第 22 秒' });
      }, 500));
      timers.push(setTimeout(function () {
        ev({ type: 'job_progress', stage: 0, overall: 31, message: '正在合成画面明暗、色彩与声音包络…' });
      }, 1000));
      timers.push(setTimeout(function () {
        ev({ type: 'job_progress', stage: 1, overall: 35, message: '正在根据画面特征，生成影视解说文案…' });
        ev({
          type: 'job_script', title: '注意看，高能反转就在这一秒',
          summary: '本地画面分析：抽检 18 帧，人物出镜 10 帧，场景切换 4 处，高能点 0:12、0:31',
          styleName: '爆款悬疑', sourceScript: scriptText.replace(/\n/g, ''), sourceChars: sourceText.length, sourceUsed: 8, timed: true, charsPerSec: 5.4, targetSec: 45, voiceName: '标准女声',
          segments: scriptText.split('\n').map(function (t, idx) { var d = 45000 / 8; return { voice: t, screen: '视频原声', startMs: Math.round(idx * d), endMs: Math.round((idx + 1) * d) }; })
        });
      }, 1350));
      timers.push(setTimeout(function () {
        ev({ type: 'job_progress', stage: 2, overall: 48, message: '正在用「标准女声」合成配音 3/8…' });
      }, 1900));
      timers.push(setTimeout(function () {
        ev({ type: 'job_progress', stage: 3, overall: 74, message: '正在渲染画面与字幕 32%' });
      }, 3100));
      timers.push(setTimeout(function () {
        ev({ type: 'job_progress', stage: 4, overall: 96, message: '正在封装最终成片…' });
      }, 4300));
      timers.push(setTimeout(function () {
        running = false;
        freshItem.createdAt = Date.now();
        freshItem.savedUri = '';
        history = history.filter(function (x) { return x.id !== freshItem.id; });
        history.unshift(freshItem);
        ev({ type: 'job_done', item: freshItem });
      }, 5200));
    },
    cancelJob: function () {
      running = false;
      timers.forEach(clearTimeout); timers = [];
      setTimeout(function () { ev({ type: 'job_cancelled' }); }, 250);
    },
    deleteVideo: function (id) {
      history = history.filter(function (x) { return x.id !== id; });
      ev({ type: 'deleted', ok: true, id: id });
    },
    saveToGallery: function (id) {
      history.forEach(function (x) { if (x.id === id) x.savedUri = 'content://saved'; });
      ev({ type: 'saved', ok: true, id: id, uri: 'content://x', message: '已保存到相册 Movies/NarriCut' });
    },
    playVideo: function () { ev({ type: 'toast', message: '（预览环境）全屏播放成片' }); },
    shareVideo: function () { ev({ type: 'toast', message: '（预览环境）调起系统分享' }); },
    copyText: function (text) { ev({ type: 'toast', message: '已复制：' + text }); },
    openUrl: function (url) { ev({ type: 'toast', message: '（预览环境）打开：' + url }); },
    fetchAiModels: function (key, base) {
      setTimeout(function () {
        if (!key || key.length < 8) { ev({ type: 'ai_models', ok: false, message: 'API Key 无效（401）' }); return; }
        ev({ type: 'ai_models', ok: true, models: ['glm-4.5', 'glm-4.5-air', 'glm-4.6', 'glm-4.7', 'glm-5', 'glm-5-turbo', 'glm-5.1', 'glm-5.2', 'glm-5.3', 'glm-5.3-flash', 'glm-5.3-flashx', 'glm-5.3-flashx-legal', 'glm-5.4'] });
      }, 600);
    },
    toast: function () {}
  };
})();
