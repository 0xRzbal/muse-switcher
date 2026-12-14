// rzbal fork: page heartbeat. Pings the native side every 4s and
// reports whether muse.ai shows a Connecting/Reconnecting state,
// so the app can auto-recover a stuck page instead of leaving the
// user staring at "Still sending".
(() => {
  const bridge = window.MuseHeartbeat;
  if (!bridge || typeof bridge.ping !== 'function') return;
  if (window.__museHeartbeat) return;
  window.__museHeartbeat = true;
  function connecting() {
    try {
      const txt = (document.body && document.body.innerText) || '';
      return /(?:Connecting|Reconnecting|正在连接|连接中|重连中|离线)/i.test(txt.slice(0, 800)) ? 1 : 0;
    } catch (_) { return 0; }
  }
  function beat() { try { bridge.ping(connecting()); } catch (_) { } }
  beat();
  setInterval(beat, 4000);
  document.addEventListener('visibilitychange', beat);
})();
