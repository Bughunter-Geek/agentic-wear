(() => {
  'use strict';
  const isDotUrl = url => /^https:\/\/chatgpt\.com\/dots\/(?:home|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32})$/.test(url);
  const supportedUrl = url => isDotUrl(url) || /^https:\/\/chatgpt\.com\/local\/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(url);
  if (window.__agenticWearNativeVoiceInstalled || !supportedUrl(location.href)) return;
  window.__agenticWearNativeVoiceInstalled = true;
  const HOOK_VERSION = '0.4.2';
  const Peer = window.RTCPeerConnection, Context = window.AudioContext, Worklet = window.AudioWorkletNode;
  const gum = navigator.mediaDevices?.getUserMedia?.bind(navigator.mediaDevices);
  const available = Boolean(Peer && Context && Worklet && gum && window.AgenticWearRemotePeer);
  // Observing a page-owned peer must not keep it alive after the page drops it.
  // Owned Watch calls keep their own strong reference until explicit cleanup.
  const peerRefs = new Set(), peerKeys = new WeakMap();
  const peerFinalizer = new FinalizationRegistry(ref => peerRefs.delete(ref));
  const peers = {
    add(peer) {
      if (peerKeys.has(peer)) return;
      const ref = new WeakRef(peer); peerKeys.set(peer, ref); peerRefs.add(ref);
      peerFinalizer.register(peer, ref, ref);
    },
    has: peer => peerKeys.has(peer),
    delete(peer) {
      const ref = peerKeys.get(peer); if (!ref) return;
      peerKeys.delete(peer); peerRefs.delete(ref); peerFinalizer.unregister(ref);
    },
    *[Symbol.iterator]() {
      for (const ref of peerRefs) {
        const peer = ref.deref();
        if (peer) yield peer;
        else peerRefs.delete(ref);
      }
    },
  };
  const preparationWaiters = new Set(), preparationControlWaiters = new Set(), physicalInputs = new Set();
  let disableIdlePreparation = null, physicalRequests = 0, personalStartUntil = 0;
  const waitingPeers = new Set();
  const trackOwners = new WeakMap(), graphOwners = new WeakMap();
  let owner = null;
  const hookInstalledAt = Date.now(), seenAttachIds = new Set();
  let retiredIdleCaches = 0, lastRetiredIdleCacheAt = 0, seenCreates = 0;
  const ABANDONED_AFTER_CLEANUP_IDLE_MS = 1000, ABANDONED_AFTER_CLEANUP_MS = 2500, ABANDONED_IDLE_TOOLBAR_MS = 2500, ABANDONED_AFTER_CREATE_NO_ANSWER_MS = 3500;
  // The native Dot room only refetches while its document looks visible, so a
  // backgrounded tab never receives a reply the Watch is waiting for. Replay
  // the native return-to-foreground refresh for a moment. Focus stays real, so
  // presence and read state keep reporting a background tab.
  const REFRESH_VISIBLE_MS = 1500;
  const documentGetter = name => {
    for (let source = document; source; source = Object.getPrototypeOf(source)) {
      const found = Object.getOwnPropertyDescriptor(source, name);
      if (found) return found.get || null;
    }
    return null;
  };
  const nativeHidden = documentGetter('hidden'), nativeVisibility = documentGetter('visibilityState');
  let refreshUntil = 0, refreshTimer = null;
  const actualVisibility = () => nativeVisibility ? nativeVisibility.call(document) : document.visibilityState;
  if (nativeHidden && nativeVisibility && isDotUrl(location.href)) {
    Object.defineProperty(document, 'hidden', { configurable: true, get: () => Date.now() < refreshUntil ? false : nativeHidden.call(document) });
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => Date.now() < refreshUntil ? 'visible' : nativeVisibility.call(document) });
  }
  function refreshHiddenRoom() {
    if (!nativeHidden || !nativeVisibility || !isDotUrl(location.href) || owner || actualVisibility() !== 'hidden' || physicalRequests > 0 ||
        [...physicalInputs].some(stream => stream.getAudioTracks().some(track => track.readyState !== 'ended')) ||
        // An empty cached peer stays 'new'; anything further along is a real call.
        [...peers].some(peer => !['closed', 'new'].includes(peer.connectionState))) return;
    refreshUntil = Date.now() + REFRESH_VISIBLE_MS;
    document.dispatchEvent(new Event('visibilitychange'));
    clearTimeout(refreshTimer);
    refreshTimer = setTimeout(() => { refreshUntil = 0; document.dispatchEvent(new Event('visibilitychange')); }, REFRESH_VISIBLE_MS);
  }
  function renderedControl(button) {
    if (!button.isConnected || button.closest('[hidden],[inert],[aria-hidden="true"]') || !button.getClientRects().length) return false;
    for (let node = button; node; node = node.parentElement) {
      const style = getComputedStyle(node);
      if (style.display === 'none' || ['hidden', 'collapse'].includes(style.visibility) || style.opacity === '0') return false;
    }
    return true;
  }
  const controlLabel = button => button.getAttribute('aria-label') || (button.innerText || button.textContent || '').trim();
  const callPanel = button => button.closest('[role="region"][aria-label="Call controls"]');
  function nativeIdleToolbar(all) {
    // A native exit animation can retain the portalled Call controls after the
    // session's toolbar has returned to idle. Require the same authoritative
    // toolbar evidence as the isolated controller; never infer idle from age.
    const toolbar = all.filter(button => !callPanel(button) && !button.closest('[role="dialog"]') &&
      ['Start call', 'Hang up'].includes(controlLabel(button)) && renderedControl(button));
    return toolbar.length === 1 && controlLabel(toolbar[0]) === 'Start call' && !toolbar[0].disabled &&
      toolbar[0].getAttribute('aria-disabled') !== 'true' && toolbar[0].getAttribute('aria-pressed') === 'false';
  }
  const emit = event => window.postMessage({ type: 'aw.native.voice.event', event }, location.origin);
  const announceAvailability = () => emit({ state: 'available', available, hookVersion: HOOK_VERSION,
    blockedReason: (!owner || owner.ended) && [...peers].some(peer => peer.connectionState !== 'closed') ? 'browser-peer-present' : null });
  window.addEventListener('click', event => {
    if (!event.isTrusted || !isDotUrl(location.href)) return;
    const button = event.target?.closest?.('button');
    const label = button && (button.getAttribute('aria-label') || (button.innerText || button.textContent || '').trim());
    if (label === 'Start call' && !owner) personalStartUntil = Date.now() + 45000;
    if (label === 'Hang up') personalStartUntil = 0;
  }, true);
  function idlePreparation(peer, allowClosingControl = false) {
    try {
      const controls = [...document.querySelectorAll('button')];
      const retiredPanel = nativeIdleToolbar(controls) &&
        [...peers].every(other => other === peer || other.connectionState === 'closed');
      return (!owner || owner.ended) && isDotUrl(location.href) && Date.now() >= personalStartUntil && physicalRequests === 0 &&
        ![...physicalInputs].some(stream => stream.getAudioTracks().some(track => track.readyState !== 'ended')) &&
        peer.connectionState === 'new' && peer.iceConnectionState === 'new' && !peer.remoteDescription &&
        ['stable', 'have-local-offer'].includes(peer.signalingState) && typeof peer.getSenders === 'function' &&
        peer.getSenders().every(sender => sender.track == null) &&
        (allowClosingControl || !controls.some(button => renderedControl(button) && controlLabel(button) === 'Hang up' &&
          !(retiredPanel && callPanel(button))));
    } catch { return false; }
  }
  async function preparationPolicy(peer, ownedCleanup = false) {
    // A peer constructed synchronously by our own Hang up belongs to native
    // cleanup even if its old control stays visible. All media/personal-input
    // guards still apply; unrelated peers keep the stricter control check.
    if (!idlePreparation(peer, ownedCleanup)) {
      // Native cleanup can create its next empty cache before React removes
      // the previous Hang up control. Wait once for that control to settle;
      // never defer a peer with personal input, an answer or an active transport.
      if (disableIdlePreparation === false || !idlePreparation(peer, true)) return;
      console.info('Agentic Wear voice preparation: waiting-for-previous-control');
      await new Promise(resolve => {
        let timer;
        const finish = () => { clearTimeout(timer); preparationControlWaiters.delete(check); resolve(); };
        // Hidden tabs can suspend the timer after their old control disappears.
        // A query may resume this existing offer check, never sweep other peers.
        const check = () => { if (idlePreparation(peer)) finish(); };
        preparationControlWaiters.add(check); timer = setTimeout(finish, 1000);
      });
      if (!idlePreparation(peer)) return;
    }
    // Selection loads in the isolated world. Give its verified identity query
    // one bounded chance to arrive before the native client allocates a cache.
    // An unresolved selection must not allocate a cache that later blocks the
    // Watch. A trusted personal call or physical input still keeps its offer.
    if (disableIdlePreparation === null) {
      waitingPeers.add(peer); // its own check below decides once the policy arrives; a confirmation sweep leaves it alone
      try {
        await new Promise(resolve => {
          let timer;
          const finish = () => { clearTimeout(timer); preparationWaiters.delete(finish); resolve(); };
          preparationWaiters.add(finish); timer = setTimeout(finish, 1000);
        });
      } finally { waitingPeers.delete(peer); }
    }
    if (disableIdlePreparation !== false && idlePreparation(peer, ownedCleanup)) {
      // Retire only the empty preparation whose offer we are cancelling here.
      // Native callers do not always close it after the rejected offer, leaving
      // browser-peer-present to block every later explicit Watch call. The fresh
      // idle check above excludes personal input, remote answers and active calls.
      // Never sweep other peers or send a private cancellation request.
      peer.close();
      retiredIdleCaches++;
      lastRetiredIdleCacheAt = Date.now();
      console.info('Agentic Wear voice preparation: selected-dot-cache-retired');
      throw new DOMException('Idle voice preparation is deferred for the selected Watch Dot', 'AbortError');
    }
  }
  const startupBudget = call => call.isDot ? 45000 : 30000;
  const elapsed = call => Math.max(0, Math.min(10_000_000, Date.now() - call.startedAt));
  function stamp(call, key) { if (owner === call && call.setupTiming[key] === undefined) call.setupTiming[key] = Math.min(120_000, elapsed(call)); }
  function event(call, state, extra = {}) {
    if (owner === call) emit({ callId: call.id, state, elapsedMs: elapsed(call), setupTiming: { ...call.setupTiming },
      ...(call.allocationMode ? { allocationMode: call.allocationMode } : {}), ...extra });
  }
  function active(call) {
    if (owner === call && !call.ended && call.connected && call.remote?.channelOpen &&
        call.attachStarted && call.nativeReleased && !call.active) { call.active = true; event(call, 'active'); }
  }
  function clearAbandonedTimers(call) {
    clearTimeout(call.abandonedTimer);
    clearTimeout(call.abandonedIdleTimer);
    clearTimeout(call.postCreateTimer);
    call.abandonedTimer = null;
    call.abandonedIdleTimer = null;
    call.postCreateTimer = null;
  }
  function checkAbandonedStart(call, source) {
    if (owner !== call || call.ended || !call.isDot || call.preparing) return false;
    const postCreate = source === 'after-create';
    if (postCreate) {
      if (call.answerSent || !call.peer) return false;
    } else if (call.peer || call.setupTiming.createStartMs !== undefined || call.cleanupInFlight > 0) {
      return false;
    }
    const idle = nativeIdleToolbar([...document.querySelectorAll('button')]);
    if ((source === 'after-cleanup-idle' || source === 'idle-toolbar') && !idle) return false;
    if (source === 'after-cleanup' && !call.cleanupDone) return false;
    const code = postCreate ? 'abandoned-after-create-no-answer'
      : source.startsWith('after-cleanup')
        ? (idle ? 'abandoned-after-cleanup-idle' : 'abandoned-after-cleanup')
        : 'abandoned-idle-toolbar';
    const diagnostic = {
      at: Date.now(),
      code,
      elapsedMs: elapsed(call),
      tabAgeMs: Math.max(0, Math.min(86_400_000, Date.now() - hookInstalledAt)),
      retiredIdleCaches,
      msSinceRetiredCache: lastRetiredIdleCacheAt ? Math.max(0, Math.min(86_400_000, Date.now() - lastRetiredIdleCacheAt)) : null,
      seenCreates,
      allocationMode: call.allocationMode || null,
      stopMatchedPriorAttach: Boolean(call.stopMatchedPriorAttach),
      hadCapture: call.setupTiming.captureMs !== undefined,
      hadCleanup: call.setupTiming.cleanupStartMs !== undefined,
      cleanupStatus: typeof call.cleanupStatus === 'number' ? call.cleanupStatus : null,
      idleToolbar: idle,
      visibility: ['visible', 'hidden'].includes(actualVisibility()) ? actualVisibility() : 'unknown',
    };
    console.info('Agentic Wear voice startup abandoned: ' + code, diagnostic);
    emit({ state: 'startup-diagnostic', diagnostic });
    event(call, 'failed');
    stop(call, 'startup-timeout');
    return true;
  }
  function scheduleAbandonedCheck(call, source) {
    clearAbandonedTimers(call);
    if (owner !== call || call.ended || !call.isDot || call.preparing) return;
    if (source === 'after-create') {
      if (call.answerSent || !call.peer) return;
      call.postCreateTimer = setTimeout(() => {
        call.postCreateTimer = null;
        checkAbandonedStart(call, 'after-create');
      }, ABANDONED_AFTER_CREATE_NO_ANSWER_MS);
      return;
    }
    if (call.peer || call.setupTiming.createStartMs !== undefined) return;
    if (source === 'after-cleanup') {
      call.abandonedIdleTimer = setTimeout(() => {
        call.abandonedIdleTimer = null;
        checkAbandonedStart(call, 'after-cleanup-idle');
      }, ABANDONED_AFTER_CLEANUP_IDLE_MS);
      call.abandonedTimer = setTimeout(() => {
        call.abandonedTimer = null;
        checkAbandonedStart(call, 'after-cleanup');
      }, ABANDONED_AFTER_CLEANUP_MS);
    } else if (source === 'control') {
      call.abandonedTimer = setTimeout(() => {
        call.abandonedTimer = null;
        checkAbandonedStart(call, 'idle-toolbar');
      }, ABANDONED_IDLE_TOOLBAR_MS);
    }
  }
  // Only established, last-confirmed connected Watch media qualifies. The
  // browser mirrors Watch transport; this is not an independent media probe.
  const continuityEligible = call => call.isDot && call.active && !call.preparing && call.attached && call.connected && call.remote?.channelOpen;
  function checkControlLease(call) {
    const age = Date.now() - call.lastPing;
    if (age <= 45000) return true;
    if (continuityEligible(call) && age < 90000) { call.continuityGrace = true; return true; }
    stop(call, call.continuityGrace || (continuityEligible(call) && age >= 90000) ? 'control-grace-expired' : 'heartbeat-expired');
    return false;
  }
  function stop(call, reason) {
    if (owner !== call || call.ended) return;
    const stopDiagnostics = { reason, at: Date.now(), heartbeatAgeMs: Math.max(0, Math.min(10_000_000, Date.now() - call.lastPing)),
      nativeControl: call.nativeStarted ? 'page-changed' : 'not-started',
      documentVisibility: ['visible', 'hidden'].includes(actualVisibility()) ? actualVisibility() : 'unknown' };
    call.ended = true;
    try {
      // Media may not exist yet. Cancel the native startup while its matching
      // main-world ownership token is still held; never schedule a later click.
      if (call.nativeStarted && location.href === call.url) {
        const candidates = [...document.querySelectorAll('button')].filter(button => button.isConnected &&
          (call.isDot ? (button.getAttribute('aria-label') || (button.innerText || button.textContent || '').trim()) === 'Hang up' : /^(End voice chat|Stop voice chat|End Voice|Cancel voice chat)$/.test(button.getAttribute('aria-label') || (button.innerText || button.textContent || '').trim())));
        const enabled = button => !button.disabled && button.getAttribute('aria-disabled') !== 'true';
        const usable = candidates.filter(button => renderedControl(button) && enabled(button));
        // The old floating panel may still be mounted on immediate redial.
        // Prefer the current native toolbar, preserving cloud control routing.
        let hangup = (call.isDot && usable.find(button => !callPanel(button) && !button.closest('[role="dialog"]'))) || usable[0];
        stopDiagnostics.controlState = hangup ? 'visible' : !candidates.length ? 'absent'
          : candidates.length > 1 ? 'ambiguous' : enabled(candidates[0]) ? 'hidden' : 'disabled';
        // Native call controls can be presentation-hidden when their tab is in
        // the background. Stopping our still-owned live peer must not depend on
        // that presentation state. Dispatch synchronously to a single enabled
        // native control only; never retry later or adopt a personal call.
        const backgroundStop = !hangup && call.isDot && actualVisibility() === 'hidden' &&
          call.peer && peers.has(call.peer) && call.peer.connectionState !== 'closed' &&
          [...peers].every(peer => peer === call.peer || peer.connectionState === 'closed') &&
          physicalRequests === 0 && ![...physicalInputs].some(stream => stream.getAudioTracks().some(track => track.readyState !== 'ended')) &&
          candidates.length === 1 && enabled(candidates[0]);
        if (backgroundStop) hangup = candidates[0];
        stopDiagnostics.nativeControl = hangup ? 'dispatch-failed' : 'unavailable';
        hangup?.click();
        if (hangup) stopDiagnostics.nativeControl = backgroundStop ? 'clicked-background' : 'clicked';
        console.info('Agentic Wear voice stop: ' + (hangup ? 'control-clicked' : 'control-unavailable'), { at: Date.now() });
      }
    } finally {
      owner = null;
      clearAbandonedTimers(call); clearInterval(call.timer); clearTimeout(call.startup); call.releaseActivation?.();
      call.timing?.close();
      call.remote?.close();
      for (const track of call.clones) track.stop();
      call.placeholder.stream.getTracks().forEach(track => track.stop());
      void call.context.close();
      call.banner?.remove();
      emit({ callId: call.id, state: 'closed', elapsedMs: elapsed(call), stopDiagnostics });
      announceAvailability();
    }
  }
  if (available) {
    window.AudioWorkletNode = new Proxy(Worklet, {
      construct(target, args, newTarget) {
        const node = Reflect.construct(target, args, newTarget), call = graphOwners.get(args[0]);
        // Observe the native client's own permission to release input. Its
        // activation policy can wait for attachment or activate on connected
        // media/channel; do not infer that policy or fabricate a release.
        if (call && args[1] === 'codex-realtime-buffered-audio') {
          const post = node.port.postMessage;
          node.port.postMessage = function (...values) {
            const result = post.apply(this, values);
            if (this === node.port && owner === call && !call.ended && values[0]?.type === 'release' && Object.keys(values[0]).length === 1) {
              call.nativeReleased = true; active(call);
            }
            return result;
          };
        }
        return node;
      },
    });
    const nativeTimeout = window.setTimeout;
    window.setTimeout = function (callback, delay, ...args) {
      const call = owner;
      // Native negotiation includes allocation, attachment and the delegated
      // endpoint round trip. Its 20 s budget can expire after Watch ICE already
      // connected. Match only this owned native watchdog; retain a finite
      // deadline matching the Watch's 45 s Dot startup/cancellation contract.
      if (call?.peer && call.isDot && !call.ended && !call.active && delay === 20000 && typeof callback === 'function' &&
          Function.prototype.toString.call(callback).includes('Your dot’s voice connection timed out')) delay = call.preparing ? 90000 : startupBudget(call);
      return nativeTimeout.call(this, callback, delay, ...args);
    };
    // The native client's local input graph is unused for delegated media.
    // Only graphs fed by this call's placeholder are marked. Other contexts
    // retain normal browser playback/permission behavior.
    const source = Context.prototype.createMediaStreamSource, resume = Context.prototype.resume, destination = Context.prototype.createMediaStreamDestination;
    Context.prototype.createMediaStreamSource = function (...args) {
      const call = args[0]?.getAudioTracks?.().map(track => trackOwners.get(track)).find(Boolean);
      if (call?.ended) throw new DOMException('The delegated call ended during input setup', 'AbortError');
      const node = source.apply(this, args);
      if (call) graphOwners.set(this, call);
      return node;
    };
    Context.prototype.createMediaStreamDestination = function (...args) {
      const result = destination.apply(this, args), call = graphOwners.get(this);
      if (call) for (const track of result.stream.getAudioTracks()) trackOwners.set(track, call);
      return result;
    };
    Context.prototype.resume = function (...args) {
      const call = graphOwners.get(this);
      if (call?.ended) return Promise.reject(new DOMException('The delegated input setup was cancelled', 'AbortError'));
      if (call && owner === call) return Promise.resolve();
      return resume.apply(this, args);
    };
    navigator.mediaDevices.getUserMedia = async constraints => {
      const call = owner;
      if (!call) {
        physicalRequests++;
        if (constraints?.audio) personalStartUntil = 0;
        try {
          const stream = await gum(constraints);
          if (stream?.getAudioTracks?.().length) {
            physicalInputs.add(stream);
            const release = () => {
              if (stream.getAudioTracks().every(value => value.readyState === 'ended')) physicalInputs.delete(stream);
            };
            for (const track of stream.getAudioTracks()) {
              // stop() sets readyState but deliberately does not emit "ended".
              const stop = track.stop;
              track.stop = function (...args) {
                try { return stop.apply(this, args); } finally { release(); }
              };
              track.addEventListener?.('ended', release, { once: true });
            }
            release();
          }
          return stream;
        } finally { physicalRequests--; }
      }
      if (call.ended) throw new DOMException('The delegated input setup was cancelled', 'AbortError');
      if (!constraints?.audio || constraints.video) throw new DOMException('This call delegates audio only to the Watch', 'NotAllowedError');
      stamp(call, 'captureMs');
      call.nativeStarted = true;
      event(call, 'progress', { progressStage: 'capture' });
      const stream = call.placeholder.stream.clone(); call.clones.push(...stream.getTracks());
      for (const track of stream.getAudioTracks()) trackOwners.set(track, call);
      return stream;
    };
    window.RTCPeerConnection = new Proxy(Peer, {
      construct(target, args) {
        // Native Hang up can synchronously create its next empty cache while
        // stop() still holds the ended call's token. That cache is not a second
        // delegated call. Keep its normal idle-preparation guard; never attach
        // it to ended Watch media or reject native cleanup as a live conflict.
        const ownedCleanup = Boolean(owner?.ended && owner.nativeStarted && owner.url === location.href);
        const call = owner?.ended ? null : owner;
        if (call?.peer) { event(call, 'failed'); throw new DOMException('One native Dot call is supported', 'InvalidStateError'); }
        const peer = Reflect.construct(target, args); peers.add(peer);
        if (!call && typeof peer.createOffer === 'function') {
          const createOffer = peer.createOffer;
          peer.createOffer = async function (...values) { await preparationPolicy(peer, ownedCleanup); return createOffer.apply(this, values); };
        }
        const close = peer.close;
        peer.close = function (...values) { const result = close.apply(this, values); peers.delete(peer); announceAvailability(); return result; };
        if (typeof peer.addTrack === 'function') {
          const addTrack = peer.addTrack;
          peer.addTrack = function (track, ...streams) {
            if (trackOwners.get(track)?.ended) throw new DOMException('The delegated track belongs to an ended call', 'AbortError');
            return addTrack.call(this, track, ...streams);
          };
        }
        if (call) {
          stamp(call, 'peerMs');
          event(call, 'progress', { progressStage: 'peer' });
          call.peer = peer;
          clearAbandonedTimers(call);
          call.remote = window.AgenticWearRemotePeer.attach(peer, call.sdp, {
            current: () => owner === call,
            answer: sdp => { call.answerSent = true; clearAbandonedTimers(call); if (!call.isDot) call.attachStarted = true; event(call, 'answer', { sdp }); },
            closed: () => stop(call, 'remote-peer-closed'),
          });
          peer.addEventListener('connectionstatechange', () => {
            if (owner !== call) return;
            call.connected = peer.connectionState === 'connected'; active(call);
          });
        }
        announceAvailability();
        return peer;
      },
    });
    const originalFetch = window.fetch;
    window.fetch = async function (...args) {
      const call = owner;
      let phase = null, requestUrl = null, pathCallId = null;
      if (call) {
        try {
          const input = args[0], url = new URL(typeof input === 'string' ? input : input.url || String(input), location.href);
          const match = url.origin === location.origin && url.pathname.match(/\/tbo\/[^/]+\/voice\/calls(?:\/([^/]+)\/(attach|stop))?$/);
          if (match) { phase = match[2] || 'create'; pathCallId = match[1] || null; requestUrl = url.href; }
        } catch { /* Unknown request shapes retain native fetch behavior. */ }
      }
      if (call && phase === 'create') { seenCreates++; clearAbandonedTimers(call); }
      if (call && phase === 'attach' && pathCallId) {
        if (!seenAttachIds.has(pathCallId) && seenAttachIds.size >= 32) seenAttachIds.delete(seenAttachIds.values().next().value);
        seenAttachIds.add(pathCallId);
      }
      if (call && phase && phase !== 'stop') stamp(call, phase === 'create' ? 'createStartMs' : 'attachStartMs');
      const cleanup = Boolean(call && phase === 'stop' && !call.peer);
      if (cleanup) {
        call.cleanupInFlight++;
        call.stopMatchedPriorAttach = Boolean(pathCallId && seenAttachIds.has(pathCallId));
        clearAbandonedTimers(call);
        stamp(call, 'cleanupStartMs');
        event(call, 'progress', { progressStage: 'cleanup' });
      }
      try {
        const prepared = call && phase === 'create' && window.AgenticWearNativeAllocation
          ? await window.AgenticWearNativeAllocation.prefer(args, call.sdp) : { args };
        if (call && phase === 'create' && owner !== call) throw new DOMException('The delegated call was cancelled before allocation', 'AbortError');
        if (call && phase === 'create') call.allocationMode = prepared.allocationMode || 'unchanged';
        const fetchOnce = async (values, allocationMode) => {
          const timingRequest = requestUrl ? call?.timing?.request(requestUrl, phase, allocationMode) : null;
          if (call?.preparing && phase === 'attach') await call.activation;
          if (call?.ended && phase === 'attach') throw new DOMException('Preparation ended before attachment', 'AbortError');
          const pending = originalFetch.apply(this, values);
          const input = values[0], request = typeof window.Request === 'function' && input instanceof window.Request;
          if (owner === call && phase === 'attach' && (values[1]?.method || (request ? input.method : 'GET')).toUpperCase() === 'POST') {
            call.attachStarted = true; active(call);
          }
          const response = await pending;
          if (owner === call) call?.timing?.response(timingRequest, response);
          return response;
        };
        const response = await fetchOnce(prepared.args, prepared.allocationMode);
        if (owner === call && phase && phase !== 'stop') {
          stamp(call, phase === 'create' ? 'createEndMs' : 'attachEndMs');
          if (!response.ok) event(call, 'failed', { statusCode: response.status });
          else if (phase === 'create' && call.isDot && !call.preparing && !call.ended && !call.answerSent && call.peer) {
            scheduleAbandonedCheck(call, 'after-create');
          } else if (phase === 'attach') { call.attached = true; active(call); }
        }
        if (owner === call && cleanup) {
          call.cleanupStatus = response.status;
          if (!response.ok) event(call, 'failed', { statusCode: response.status });
          else call.cleanupDone = true;
        }
        return response;
      } catch (error) {
        if (owner === call && phase && (phase !== 'stop' || cleanup)) event(call, 'failed', { statusCode: 0 });
        throw error;
      } finally {
        if (cleanup) {
          call.cleanupInFlight = Math.max(0, call.cleanupInFlight - 1);
          if (owner === call && !call.ended && !call.peer && !call.preparing && call.cleanupDone && call.cleanupInFlight === 0) {
            scheduleAbandonedCheck(call, 'after-cleanup');
          }
        }
      }
    };
    window.__agenticWearNativeVoiceReadiness = 'native-client-input-release';
    window.__agenticWearNativeVoiceAllocationPolicy = 'native-client-default';
  }
  window.addEventListener('message', message => {
    if (message.source !== window || message.origin !== location.origin || message.data?.type !== 'aw.native.voice.command') return;
    const command = message.data.command;
    if (command?.action === 'query') {
      if (typeof command.disableIdlePreparation === 'boolean' || command.disableIdlePreparation === null) {
        const confirmedNow = command.disableIdlePreparation === true && disableIdlePreparation !== true;
        disableIdlePreparation = command.disableIdlePreparation;
        if (disableIdlePreparation !== null) for (const finish of [...preparationWaiters]) finish();
        // A visible Dot page can prepare its idle voice cache before the selected Dot is confirmed; that cache was kept and
        // then reported browser-peer-present forever, so the Watch could never call. Once the Dot is confirmed, retire only
        // such untouched caches (no personal input, answer, media or transport: the same check as at creation), never others.
        if (confirmedNow) for (const peer of [...peers]) if (!waitingPeers.has(peer) && peer.connectionState !== 'closed' && idlePreparation(peer)) {
          peer.close();
          retiredIdleCaches++;
          lastRetiredIdleCacheAt = Date.now();
          console.info('Agentic Wear voice preparation: selected-dot-cache-retired-after-confirmation');
        }
      }
      for (const check of [...preparationControlWaiters]) check();
      announceAvailability(); return;
    }
    if (command?.action === 'refresh-hidden') { refreshHiddenRoom(); return; }
    if (!command || !/^[A-Za-z0-9_.:-]{1,128}$/.test(command.callId || '')) return;
    if (command.action === 'start' || command.action === 'prepare') {
      refreshUntil = 0;
      const refused = !available ? 'runtime-unavailable'
        : !supportedUrl(location.href) || (command.url !== undefined && command.url !== location.href) ? 'page-changed'
        : command.action === 'prepare' && !isDotUrl(location.href) ? 'preparation-target-invalid'
        : owner ? 'owned-call-present'
        : [...peers].some(peer => peer.connectionState !== 'closed') ? 'browser-peer-present'
        : typeof command.sdp !== 'string' || !command.sdp.startsWith('v=0') || !command.sdp.includes('m=audio') || command.sdp.length > 65536 ? 'offer-invalid'
        : Date.now() >= command.expiresAt || command.expiresAt > Date.now() + 60000 ? 'command-expired' : null;
      if (refused) {
        // Fixed reason codes only: never log call IDs, SDP, account data or audio.
        console.warn('Agentic Wear voice startup refused: ' + refused);
        emit({ callId: command.callId, state: 'failed' }); return;
      }
      const context = new Context({ sampleRate: 48000 });
      const call = { id: command.callId, url: location.href, isDot: isDotUrl(location.href), sdp: command.sdp, context, startedAt: Date.now(), setupTiming: {}, placeholder: context.createMediaStreamDestination(),
        clones: [], preparing: command.action === 'prepare', lastPing: Date.now(), seq: 0, connected: false, attached: false, attachStarted: false,
        nativeReleased: false, active: false, ended: false, nativeStarted: false, lastHeartbeatReportAt: null, continuityGrace: false,
        cleanupInFlight: 0, cleanupDone: false, cleanupStatus: null, stopMatchedPriorAttach: false, answerSent: false, postCreateTimer: null, abandonedTimer: null, abandonedIdleTimer: null };
      call.activation = new Promise(resolve => { call.releaseActivation = resolve; });
      owner = call;
      call.timing = window.AgenticWearVoiceTiming?.create({ current: () => owner === call,
        record: httpTiming => event(call, 'timing', { httpTiming }) });
      if (document.body) {
        const banner = document.createElement('div'); banner.setAttribute('role', 'status');
        banner.textContent = call.preparing ? 'Agentic Wear · Preparing Watch connection · Audio inactive · Hang up to cancel' : 'Agentic Wear · Watch microphone and speaker · Mute on the Watch';
        Object.assign(banner.style, { position: 'fixed', bottom: '8px', left: '8px', zIndex: '2147483647', background: '#234537', color: '#fff', padding: '8px 12px', borderRadius: '10px', font: '13px system-ui', pointerEvents: 'none' });
        document.body.append(banner); call.banner = banner;
      }
      call.timer = setInterval(() => {
        if (location.href !== call.url) stop(call, 'page-changed');
        else if (call.preparing) { if (Date.now() >= command.expiresAt) stop(call, 'preparation-expired'); }
        else checkControlLease(call);
      }, 1000);
      const startup = () => { if (owner === call && (!call.active || !call.attached)) { event(call, 'failed'); stop(call, 'startup-timeout'); } };
      call.startupCheck = startup;
      if (!call.preparing) call.startup = setTimeout(startup, startupBudget(call));
      event(call, 'accepted');
    } else if (owner?.id === command.callId) {
      const call = owner;
      if (command.action === 'transport' && command.transport?.seq > call.seq) {
        call.seq = command.transport.seq; call.remote?.update(command.transport); active(call);
      }
      if (command.action === 'activate' && call.preparing && Date.now() < call.lastPing + 45000) {
        call.preparing = false; call.lastPing = Date.now();
        if (call.banner) call.banner.textContent = 'Agentic Wear · Watch microphone and speaker · Mute on the Watch';
        call.startup = setTimeout(call.startupCheck, startupBudget(call)); call.releaseActivation();
      }
      if (command.action === 'heartbeat' && !call.preparing) {
        const now = Date.now(), heartbeatAgeMs = Math.max(0, Math.min(10_000_000, now - call.lastPing));
        if (!checkControlLease(call)) return;
        // During grace, only a bridge-confirmed fresh authenticated Watch
        // heartbeat can renew ownership. Old queued commands leave the cap fixed.
        if (call.continuityGrace && command.continuityConfirmed !== true) return;
        call.continuityGrace = false;
        call.lastPing = now;
        if (call.lastHeartbeatReportAt === null || now - call.lastHeartbeatReportAt >= 30000 || heartbeatAgeMs > 15000) {
          call.lastHeartbeatReportAt = now; event(call, 'heartbeat', { heartbeatAgeMs });
        }
      }
      if (command.action === 'control') {
        call.nativeStarted = true;
        if (!call.preparing && !call.peer && !call.cleanupDone && call.cleanupInFlight === 0) scheduleAbandonedCheck(call, 'control');
      }
      if (command.action === 'stop') stop(call, 'control-stop');
    }
  });
  // Either world can be injected first on an existing SPA tab. Announce here
  // as well as answering queries so a delayed hook needs no background timer.
  announceAvailability();
  window.addEventListener('pagehide', () => { if (owner) stop(owner, 'pagehide'); });
})();
