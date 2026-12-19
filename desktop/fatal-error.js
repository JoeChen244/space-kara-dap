// Last-resort error display so a startup failure never leaves a black screen.
window.showFatalError = function (err) {
  try {
    var d = document.getElementById('fatal-error');
    if (!d) {
      d = document.createElement('div');
      d.id = 'fatal-error';
      d.style.cssText = 'position:fixed;left:16px;right:16px;bottom:16px;z-index:9999;background:#3a1414;color:#ffd7d7;border:1px solid #a33;border-radius:10px;padding:14px 16px;font-size:14px;line-height:1.6;white-space:pre-wrap;word-break:break-all;';
      (document.body || document.documentElement).appendChild(d);
    }
    d.textContent = '程式發生錯誤（請截圖回報）：\n' + (err && (err.stack || err.message) || err);
  } catch (e) {}
};
window.addEventListener('error', function (e) { window.showFatalError(e.error || e.message); });
window.addEventListener('unhandledrejection', function (e) { window.showFatalError(e.reason); });
