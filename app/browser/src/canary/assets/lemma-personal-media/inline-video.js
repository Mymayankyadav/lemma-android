'use strict';
(() => {
  if (window !== window.top) return;

  // The native host admits this exact Personal session and document before reading media state.
  const events = ['playing', 'pause', 'ended', 'loadeddata', 'loadedmetadata', 'resize', 'emptied', 'waiting', 'seeking', 'seeked'];
  let port;
  let observing = false;
  let previous;
  let scheduled = 0;
  const mutations = new MutationObserver(() => {
    if (scheduled === 0) scheduled = requestAnimationFrame(() => {
      scheduled = 0;
      report();
    });
  });

  function report() {
    if (!observing) return;
    let videoPlaying = false;
    for (const video of document.getElementsByTagName('video')) {
      if (!video.paused && !video.ended && !video.seeking && video.readyState >= HTMLMediaElement.HAVE_CURRENT_DATA &&
          video.videoWidth > 0 && video.videoHeight > 0 && video.getClientRects().length > 0 &&
          getComputedStyle(video).visibility === 'visible') {
        videoPlaying = true;
        break;
      }
    }
    if (videoPlaying === previous) return;
    previous = videoPlaying;
    // A playing element can leave the DOM without delivering a captured media event.
    if (videoPlaying) mutations.observe(document, { childList: true, subtree: true });
    else mutations.disconnect();
    try { port.postMessage(videoPlaying ? '1' : '0'); } catch { stop(); }
  }

  function stop() {
    if (observing) for (const event of events) document.removeEventListener(event, report, true);
    observing = false;
    previous = undefined;
    mutations.disconnect();
    if (scheduled !== 0) cancelAnimationFrame(scheduled);
    scheduled = 0;
    const old = port;
    port = undefined;
    if (old) try { old.disconnect(); } catch { /* already disconnected */ }
  }

  function connect() {
    if (port) return;
    try {
      const current = browser.runtime.connectNative('lemma.personal_playback');
      port = current;
      current.onMessage.addListener(message => {
        if (port !== current) return;
        if (message.type === 'close') stop();
        else if (message.type === 'observe' && !observing) {
          observing = true;
          for (const event of events) document.addEventListener(event, report, true);
          report();
        }
      });
      current.onDisconnect.addListener(() => { if (port === current) stop(); });
    } catch { stop(); }
  }

  window.addEventListener('pagehide', stop, true);
  window.addEventListener('pageshow', connect, true);
  connect();
})();
