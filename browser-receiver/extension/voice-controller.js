(() => {
  'use strict';
  window.AgenticWearVoiceController = { create({ documentId, url, identity, profileLabel, idlePreparationPolicy, changed }) {
    const isDot = /^https:\/\/chatgpt\.com\/dots\/(?:home|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32})$/.test(url);
    let supported = false, hookBusy = false, hookAcked = false, mainHookVersion = null, owner = null, accepted = null, stopped = false, generation = 0;
    // Diagnostic identity only: never grants control or retains a media lease.
    let lastReleased = null;
    const disabled = new Map();
    const label = element => element.getAttribute('aria-label') || (element.innerText || element.textContent || '').trim();
    const buttons = () => [...document.querySelectorAll('button')];
    const rendered = button => {
      if (!button.isConnected || button.closest('[hidden],[inert],[aria-hidden="true"]') || !button.getClientRects().length) return false;
      // Animated native panels retain layout boxes while their entire parent
      // is transparent. Those retired controls cannot prove a live call.
      for (let node = button; node; node = node.parentElement) {
        const style = getComputedStyle(node);
        if (style.display === 'none' || ['hidden', 'collapse'].includes(style.visibility) || style.opacity === '0') return false;
      }
      return true;
    };
    const usable = button => rendered(button) && !button.disabled && button.getAttribute('aria-disabled') !== 'true';
    const readinessWaiters = new Set();
    function refresh() {
      if (stopped) return Promise.resolve(false);
      return new Promise(resolve => {
        let timer, acknowledged = false;
        const finish = ready => { clearTimeout(timer); readinessWaiters.delete(check); resolve(ready); };
        // A hook ACK proves only that the hook is loaded. Following Hang up,
        // the native client can still be replacing its disabled Start control.
        // Observe that transition for the bounded probe instead of returning
        // false on the first synchronous available event.
        const check = hookAcknowledged => {
          if (hookAcknowledged === true) acknowledged = true;
          if (stopped) finish(false);
          else if (acknowledged && readiness() === 'ready') finish(true);
        };
        readinessWaiters.add(check);
        timer = setTimeout(() => finish(!stopped && acknowledged && readiness() === 'ready'), 800);
        query();
      });
    }
    function probeHook() {
      if (stopped || hookAcked) return Promise.resolve(hookAcked);
      return new Promise(resolve => {
        let timer;
        const finish = acked => { clearTimeout(timer); readinessWaiters.delete(check); resolve(acked); };
        const check = hookAcknowledged => {
          if (stopped) finish(false);
          else if (hookAcknowledged === true || hookAcked) finish(true);
        };
        readinessWaiters.add(check);
        timer = setTimeout(() => finish(!stopped && hookAcked), 300);
        query();
      });
    }
    function startControl() {
      const candidates = buttons().filter(button => (isDot ? label(button) === 'Start call' : /^(Start voice chat|Start Voice)$/.test(label(button))) && rendered(button));
      // The profile panel can disappear while the main-world reservation is
      // acknowledged. A visible disabled toolbar means native teardown is
      // still busy, even if a second profile dialog shows an enabled control.
      const toolbar = candidates.filter(button => !button.closest('[role="dialog"]'));
      return toolbar.length ? toolbar.find(usable) || null : candidates.find(usable) || null;
    }
    const callPanel = button => button.closest('[role="region"][aria-label="Call controls"]');
    function nativeIdleToolbar(all) {
      // Native floating controls are portalled outside the source panel. Its
      // exit animation can retain Hang up in a background tab after the actual
      // session is idle. Only a unique, explicitly unpressed native toolbar
      // Start control can disambiguate this; profile/dialog controls cannot.
      const toolbar = all.filter(button => !callPanel(button) && !button.closest('[role="dialog"]') &&
        ['Start call', 'Hang up'].includes(label(button)) && rendered(button));
      return toolbar.length === 1 && label(toolbar[0]) === 'Start call' && usable(toolbar[0]) &&
        toolbar[0].getAttribute('aria-pressed') === 'false';
    }
    function hangup() {
      const all = buttons();
      const retiredPanel = isDot && !hookBusy && nativeIdleToolbar(all);
      return all.find(button => (isDot ? label(button) === 'Hang up' : /^(End voice chat|Stop voice chat|End Voice|Ending voice chat|Cancel voice chat)$/.test(label(button))) &&
        usable(button) && !(retiredPanel && callPanel(button)));
    }
    const profileControl = () => {
      // A retired hidden toolbar must not hide the usable profile fallback.
      // A visible disabled toolbar remains authoritative (the app is busy).
      if (!isDot || buttons().some(button => label(button) === 'Start call' && rendered(button))) return null;
      const expected = profileLabel?.();
      const candidates = [...document.querySelectorAll('[data-orbit-profile-trigger="true"]')].filter(button =>
        (expected ? label(button) === 'Open ' + expected : /^Open .+[’']s profile$/.test(label(button))) && usable(button));
      return candidates.length === 1 ? candidates[0] : null;
    };
    function revealStart(command) {
      if (startControl()) return Promise.resolve(true);
      const profile = profileControl();
      if (!profile || hangup()) return Promise.resolve(false);
      return new Promise(resolve => {
        let timer;
        const observer = new MutationObserver(check);
        function finish(value) { observer.disconnect(); clearTimeout(timer); resolve(value); }
        function check() {
          if (stopped || !identity() || hangup() || Date.now() >= command.expiresAt) finish(false);
          else if (startControl()) finish(true);
        }
        observer.observe(document.documentElement, { subtree: true, childList: true, attributes: true });
        timer = setTimeout(() => finish(false), Math.min(1000, Math.max(0, command.expiresAt - Date.now())));
        profile.click(); check();
      });
    }

    function protectMicControls() {
      if (!owner) return;
      for (const button of buttons()) if (/^(Mute|Unmute) microphone$/.test(label(button))) {
        if (!disabled.has(button)) disabled.set(button, button.disabled);
        if (!button.disabled) button.disabled = true;
      }
    }
    function post(command) { window.postMessage({ type: 'aw.native.voice.command', command }, location.origin); }
    let preparationPolicy = null;
    function query(selected = idlePreparationPolicy ? idlePreparationPolicy() : Boolean(identity())) {
      if (isDot) preparationPolicy = selected;
      post({ action: 'query', ...(isDot ? { disableIdlePreparation: selected } : {}) });
    }
    function release(call = owner) {
      if (owner !== call) return;
      accepted?.resolve(false);
      for (const [button, wasDisabled] of disabled) if (button.isConnected) button.disabled = wasDisabled;
      disabled.clear(); owner = null; accepted = null;
      if (call) lastReleased = { call, until: Date.now() + 120000 };
      if (!stopped) changed();
    }
    function report(event, call = owner) {
      if (!call || event.callId !== call.callId) return;
      try { chrome.runtime.sendMessage({ version: 1, kind: 'native-voice-event', url, documentId, identity: call.identity,
        event: { ...event, threadId: call.threadId } }).catch(() => {}); } catch {
        if (owner === call) post({ action: 'stop', callId: call.callId });
      }
    }
    function receive(message) {
      if (stopped || message.source !== window || message.origin !== location.origin || message.data?.type !== 'aw.native.voice.event') return;
      const event = message.data.event;
      if (event?.state === 'available') {
        const next = event.available === true;
        const busy = event.blockedReason === 'browser-peer-present';
        hookAcked = true;
        if (typeof event.hookVersion === 'string') mainHookVersion = event.hookVersion;
        if (supported !== next || hookBusy !== busy) { supported = next; hookBusy = busy; changed(); }
        for (const check of [...readinessWaiters]) check(true);
        return;
      }
      if (event?.state === 'startup-diagnostic') {
        try {
          if (chrome.storage?.local?.get && chrome.storage?.local?.set && event.diagnostic && typeof event.diagnostic === 'object') {
            Promise.resolve(chrome.storage.local.get('voiceStartupDiagnostics')).then(saved => {
              const prev = Array.isArray(saved?.voiceStartupDiagnostics) ? saved.voiceStartupDiagnostics : [];
              const next = [...prev, event.diagnostic].slice(-10);
              return chrome.storage.local.set({ voiceStartupDiagnostics: next });
            }).catch(() => {});
          }
        } catch {}
        return;
      }
      if (lastReleased && Date.now() >= lastReleased.until) lastReleased = null;
      if (!owner || event?.callId !== owner.callId) {
        const previous = lastReleased;
        if (previous && event?.state === 'closed' && event.callId === previous.call.callId &&
            identity() === previous.call.identity && location.href === url) {
          lastReleased = null;
          report(event, previous.call);
        }
        return;
      }
      report(event);
      if (event.state === 'accepted') accepted?.resolve(true);
      if (event.state === 'failed' || event.state === 'closed') {
        accepted?.resolve(false);
        if (event.state === 'failed') { console.warn('Agentic Wear voice startup refused: native-reservation-failed'); post({ action: 'stop', callId: owner.callId }); }
        release();
        if (event.state === 'closed') lastReleased = null;
      }
    }
    window.addEventListener('message', receive);
    let lastReadiness = null, lastReadinessAt = Date.now();
    const controls = new MutationObserver(() => {
      if (stopped) return;
      protectMicControls();
      const previous = lastReadiness;
      readiness();
      // Native teardown often changes only a button's label/visibility. The
      // content observer does not watch every such attribute, and background
      // interval timers may be delayed. Publish actual readiness transitions
      // immediately without focusing the page or attempting another call.
      for (const check of [...readinessWaiters]) check();
      if (previous !== lastReadiness) changed();
    });
    controls.observe(document.documentElement, { subtree: true, childList: true, attributes: true,
      attributeFilter: ['aria-label', 'aria-pressed', 'aria-disabled', 'aria-hidden', 'hidden', 'inert', 'disabled', 'class', 'style'] });
    console.info('Agentic Wear voice readiness: observing-native-controls');
    const timer = setInterval(() => {
      query();
      if (owner && identity() !== owner.identity) { post({ action: 'stop', callId: owner.callId }); release(); }
      if (owner) {
        // The browser's placeholder mic is not the physical input. Keep its
        // control visibly disabled; Watch mute operates the real native track.
        protectMicControls();
      }
    }, 2000);
    query();
    function readiness() {
      const selected = Boolean(identity());
      const policy = idlePreparationPolicy ? idlePreparationPolicy() : selected;
      if (!stopped && isDot && preparationPolicy !== policy) query(policy);
      const reason = stopped ? 'controller-retired' : !supported ? 'hook-unavailable' : !selected ? 'selection-mismatch'
        : owner ? 'ready' : hangup() ? 'previous-call-closing' : hookBusy ? 'browser-peer-present' : startControl() || profileControl() ? 'ready' : 'start-control-unavailable';
      // Log transitions only, using fixed codes. No Dot identity, account data,
      // private content or audio is included. General text readiness is separate.
      if (reason !== lastReadiness) {
        const at = Date.now(), previousDurationMs = Math.max(0, at - lastReadinessAt);
        lastReadinessAt = at;
        lastReadiness = reason;
        console.info('Agentic Wear voice readiness: ' + reason, { at, previousDurationMs });
      }
      return reason;
    }
    return {
      available: () => readiness() === 'ready',
      readiness,
      hookVersion: () => mainHookVersion,
      hookAcked: () => hookAcked,
      busy: () => Boolean(owner || hookBusy || hangup()),
      probeHook,
      refresh,
      async command(command) {
        if (stopped || command.documentId !== documentId || command.url !== url || Date.now() >= command.expiresAt) return false;
        if (command.action === 'start' || command.action === 'prepare') {
          if (owner || !supported || !identity() || hookBusy || hangup()) { console.warn('Agentic Wear voice startup refused: controller-precondition'); return false; }
          const startingGeneration = generation;
          if (!startControl() && !await revealStart(command)) { console.warn('Agentic Wear voice startup refused: start-control-unavailable'); return false; }
          if (startingGeneration !== generation) return false;
          if (owner || stopped || !supported || !identity() || hookBusy || hangup()) return false;
          owner = { callId: command.callId, threadId: command.threadId, identity: identity() };
          const call = owner;
          const pending = new Promise(resolve => { accepted = { resolve }; });
          post(command);
          let timer;
          const deadline = new Promise(resolve => { timer = setTimeout(() => resolve(false), 3000); });
          const ready = await Promise.race([pending, deadline]); clearTimeout(timer);
          if (!ready || owner !== call || Date.now() >= command.expiresAt) {
            post({ action: 'stop', callId: call.callId }); release(call); return false;
          }
          const start = startControl();
          if (!start || identity() !== call.identity || hangup()) {
            post({ action: 'stop', callId: call.callId }); release(call); return false;
          }
          start.click();
          post({ action: 'control', callId: call.callId });
          report({ callId: call.callId, state: 'progress', progressStage: 'control-clicked' });
          protectMicControls();
          changed(); return true;
        }
        if (!owner || owner.callId !== command.callId) return false;
        if (command.action === 'stop') {
          // Stop by ownership token. A delayed Hang up click could end a
          // newer personal browser call after our native call already closed.
          post(command); release(); return true;
        }
        post(command); return true;
      },
      cancel() {
        if (stopped) return;
        generation++;
        if (owner) post({ action: 'stop', callId: owner.callId });
        release();
      },
      stop() {
        if (stopped) return;
        stopped = true; generation++;
        for (const finish of [...readinessWaiters]) finish();
        if (isDot) query(false);
        if (owner) post({ action: 'stop', callId: owner.callId });
        release(); clearInterval(timer); controls.disconnect(); window.removeEventListener('message', receive);
      },
    };
  } };
})();
