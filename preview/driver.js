(function () {
  var h = location.hash.slice(1);
  function $(s) { return document.querySelector(s); }
  window.addEventListener('load', function () {
    if (h === 'result' || h === 'running' || h === 'upload' || h === 'sheet') {
      var st = document.createElement('style');
      st.textContent = '#toast{display:none!important}';
      document.head.appendChild(st);
    }
    function click(sel) { var el = $(sel); if (el) el.click(); else console.error('missing ' + sel); }
    if (h === 'empty') return;
    if (h === 'upload' || h === 'running' || h === 'result' || h === 'style') click('#uploadEmpty');
    if (h === 'running' || h === 'result') setTimeout(function () { click('#startBtn'); }, 700);
    if (h === 'works' || h === 'sheet') setTimeout(function () {
      click('.tab[data-tab="works"]');
      if (h === 'sheet') setTimeout(function () { click('.work-card'); }, 120);
    }, 120);
    if (h === 'settings') setTimeout(function () { click('.tab[data-tab="settings"]'); }, 120);
    if (h === 'contact') setTimeout(function () { click('.tab[data-tab="settings"]'); setTimeout(function () { }, 250); }, 120);
    if (h === 'hint') setTimeout(function () { var el = document.getElementById('plotHint'); el.value = '孙悟空大闹天宫，被天兵天将团团围住，最后反败为胜'; el.dispatchEvent(new Event('input')); }, 250);
    if (h === 'previewvoice') setTimeout(function () { click('.tab[data-tab="create"]'); click('[data-listen="melo"]'); }, 120);
  });
})();
