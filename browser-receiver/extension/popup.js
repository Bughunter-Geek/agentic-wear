'use strict';
const status = document.getElementById('status');
const liveStatus = document.getElementById('live-status');
const connectButton = document.getElementById('connect');
const openDotButton = document.getElementById('open-dot');
const refreshBanner = document.getElementById('refresh-banner');
const refreshText = document.getElementById('refresh-text');
const refreshDotButton = document.getElementById('refresh-dot');
const copyStatusButton = document.getElementById('copy-status');
const copyFeedback = document.getElementById('copy-feedback');
const autoRefreshToggle = document.getElementById('auto-refresh-toggle');
const autoRefreshHint = document.getElementById('auto-refresh-hint');
let lastLiveInfo = null;
function renderAutoRefresh(enabled) {
  if (autoRefreshToggle) autoRefreshToggle.checked = enabled !== false;
  if (autoRefreshHint) {
    autoRefreshHint.textContent = enabled !== false
      ? 'Refreshes your Dot via chatgpt.com/dots/ after updates when the tab is idle.'
      : 'Manual refresh required after updates — use the Refresh button above when prompted.';
  }
}
// The text is the whole message (first line = headline); the tone only picks the status colour.
const report = (text, tone = 'idle') => { status.textContent = text; status.dataset.tone = tone; };
const reportLive = (text, tone = 'idle') => { if (!liveStatus) return; liveStatus.textContent = text; liveStatus.dataset.tone = tone; };
try {
  const version = document.getElementById('version');
  if (version) version.textContent = `Receiver ${chrome.runtime.getManifest().version}`;
} catch { /* the version label is optional */ }
const isDotUrl = url => /^https:\/\/chatgpt\.com\/dots\/(?:home|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32})$/.test(url);
// Compares the open tab with the saved selection using only what the page already shows (the Dot's profile name).
// It reads, never writes, and never displays or stores an identifier.
async function inspectActiveTab() {
  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    if (!tab?.id || !isDotUrl(tab.url)) return { kind: 'not-dot' };
    const [result] = await chrome.scripting.executeScript({
      target: { tabId: tab.id, frameIds: [0] },
      func: () => {
        const rows = [...document.querySelectorAll('main article.message-row[data-message-id]')];
        if (!rows.length) return null;
        const match = /^([a-f0-9]{32})~\1~CalpicoMessage~/.exec(rows[0].dataset.messageId);
        if (!match || !rows.every(row => row.dataset.messageId.startsWith(`${match[1]}~${match[1]}~CalpicoMessage~`))) return null;
        const profiles = [...document.querySelectorAll('[data-orbit-profile-trigger=true]')]
          .map(profile => (profile.getAttribute('aria-label') || '').replace(/^(Open|Close) /, ''))
          .filter(label => label.length <= 200 && /.+[’']s profile$/.test(label));
        if (profiles.length !== 1) return null;
        return { namespace: match[1], profileLabel: profiles[0] };
      },
    });
    return result?.result ? { kind: 'dot', namespace: result.result.namespace, profileLabel: result.result.profileLabel } : { kind: 'dot-unverified' };
  } catch { return { kind: 'unknown' }; }
}
const profileName = value => (typeof value === 'string' && value.length > 0 && value.length <= 200 ? value : 'your Dot');
function describeSelection(saved, tab) {
  const isDotTab = tab.kind === 'dot' || tab.kind === 'dot-unverified';
  if (!saved) {
    return {
      tone: 'idle',
      text: isDotTab
        ? 'No Dot selected. Dot access is disabled.\nThis tab is a Dot page: press “Connect this Dot” to select it.'
        : 'No Dot selected. Dot access is disabled.',
    };
  }
  const head = `Selected: ${profileName(saved.profileLabel)}.`;
  switch (tab.kind) {
    case 'dot':
      return tab.namespace === saved.namespace
        ? { tone: 'ok', text: `${head}\nThis tab is that Dot ✓` }
        : { tone: 'warn', text: `${head}\nThis tab is a different Dot (${profileName(tab.profileLabel)}). Press “Connect this Dot” to switch to it.` };
    case 'dot-unverified':
      return { tone: 'warn', text: `${head}\nThis tab is a Dot page, but its conversation isn't visible yet, so I can't tell which Dot it is.` };
    case 'not-dot':
      return { tone: 'idle', text: `${head}\nThis tab isn't a Dot page.` };
    case 'checking':
      return { tone: 'idle', text: `${head}\nChecking this tab…` };
    default:
      return { tone: 'idle', text: `${head}\nI couldn't check this tab.` };
  }
}
function describeLiveStatus(info) {
  if (!info || typeof info !== 'object') return { tone: 'idle', text: '' };
  if (!info.dotLinked) return { tone: 'idle', text: '' };
  if (!info.nativeConnected || info.hostStatus === 'offline') {
    return { tone: 'error', text: 'Mac helper is not running yet. Click “Open / Reconnect Dot” or reload the page.' };
  }
  if (info.hostStatus === 'bridgeDisconnected') {
    return { tone: 'warn', text: 'Waiting for the Mac bridge app to connect.' };
  }
  if (info.hostStatus !== 'ready') {
    return { tone: 'warn', text: 'Connecting to the Mac helper…' };
  }
  if (!info.dotOpen) {
    return { tone: 'warn', text: 'No Dot tab is open. Click “Open / Reconnect Dot”.' };
  }
  if (info.dotBlocked) {
    return { tone: 'warn', text: 'Dot tab is still loading or unavailable. Check that Chrome is online and signed in.' };
  }
  if (!info.dotTextReady) {
    return { tone: 'warn', text: 'Dot tab is open, waiting for it to finish loading or connect…' };
  }
  if (info.dotVoiceReady) {
    return { tone: 'ok', text: 'Connected to Mac & ready for Watch voice calls ✓' };
  }
  return { tone: 'warn', text: 'Connected for text; waiting for voice controls to finish loading.' };
}
function formatSafeStatus(info) {
  let manifestVersion = 'unknown';
  try { manifestVersion = chrome.runtime.getManifest?.().version || 'unknown'; } catch {}
  const lines = [
    `Agentic Wear Receiver: ${info?.extensionVersion || manifestVersion}`,
    `Mac helper: ${info?.nativeConnected ? info.hostStatus || 'connected' : 'offline'}`,
    `VPN in Chrome: ${info?.vpn || 'unknown'}${info?.proxySummary ? ' (' + info.proxySummary + ')' : ''}`,
    `Dot linked: ${Boolean(info?.dotLinked)} | Open: ${Boolean(info?.dotOpen)} | Text ready: ${Boolean(info?.dotTextReady)} | Voice ready: ${Boolean(info?.dotVoiceReady)} | Blocked: ${Boolean(info?.dotBlocked)}`,
    `Dot tab voice handler: ${info?.voiceHookVersion || (info?.dotVoiceReady ? 'older (refresh needed)' : 'inactive')}${info?.needsTabRefresh ? ' (refresh needed)' : ''}`,
    `Auto-refresh on updates: ${info?.autoRefreshOnUpdate === false ? 'manual' : 'on'}`,
  ];
  if (Array.isArray(info?.recentVoiceDrops) && info.recentVoiceDrops.length) {
    const codes = info.recentVoiceDrops.map(d => `${d.code}${d.allocationMode ? ':' + d.allocationMode : ''}@${d.elapsedMs ?? '?'}ms`);
    lines.push(`Recent startup drops: ${codes.join(', ')}`);
  }
  return lines.join('\n');
}
async function refreshLiveStatus() {
  if (!liveStatus || !chrome.runtime?.sendMessage) return;
  try {
    const info = await chrome.runtime.sendMessage({ kind: 'popup-status' });
    lastLiveInfo = info;
    if (typeof info?.autoRefreshOnUpdate === 'boolean') renderAutoRefresh(info.autoRefreshOnUpdate);
    const view = describeLiveStatus(info);
    reportLive(view.text, view.tone);
    if (refreshBanner && refreshText) {
      if (info?.needsTabRefresh) {
        refreshText.textContent = 'Your Dot tab is still running an older voice handler. Refresh it once to finish updating.';
        refreshBanner.hidden = false;
      } else {
        refreshBanner.hidden = true;
      }
    }
  } catch {}
}
autoRefreshToggle?.addEventListener('change', async () => {
  const enabled = Boolean(autoRefreshToggle.checked);
  renderAutoRefresh(enabled);
  try { await chrome.storage?.local?.set?.({ autoRefreshDotOnUpdate: enabled }); } catch {}
  void refreshLiveStatus();
});
refreshDotButton?.addEventListener('click', async () => {
  if (refreshText) refreshText.textContent = 'Refreshing your Dot tab…';
  try {
    const res = await chrome.runtime?.sendMessage?.({ kind: 'popup-refresh-dot' });
    if (res?.action === 'refreshed') {
      if (refreshText) refreshText.textContent = 'Refreshing your Dot tab… give it a moment to finish loading.';
      setTimeout(() => { void refreshLiveStatus(); }, 2500);
    } else if (res?.action === 'busy') {
      if (refreshText) refreshText.textContent = 'Your Dot tab is busy. Try again when the call or reply is finished.';
    } else if (refreshText) {
      refreshText.textContent = 'Could not refresh the Dot tab right now.';
    }
  } catch {
    if (refreshText) refreshText.textContent = 'Could not contact the extension background worker.';
  }
});
copyStatusButton?.addEventListener('click', async () => {
  try {
    const info = lastLiveInfo || await chrome.runtime?.sendMessage?.({ kind: 'popup-status' }).catch(() => null);
    await navigator.clipboard?.writeText?.(formatSafeStatus(info));
    if (copyFeedback) copyFeedback.textContent = 'Safe status copied ✓';
  } catch {
    if (copyFeedback) copyFeedback.textContent = 'Could not copy status.';
  }
});
async function selectionStatus(prefix) {
  const say = ({ text, tone }) => report(prefix ? `${prefix}\n${text}` : text, tone);
  try {
    const value = await chrome.storage.local.get(['dotSelection', 'autoRefreshDotOnUpdate']);
    renderAutoRefresh(value?.autoRefreshDotOnUpdate !== false);
    connectButton.hidden = true;
    say(describeSelection(value.dotSelection, { kind: 'checking' }));
    const tab = await inspectActiveTab();
    connectButton.hidden = tab.kind === 'dot' && tab.namespace === value.dotSelection?.namespace;
    say(describeSelection(value.dotSelection, tab));
  } catch {
    connectButton.hidden = false;
    report('Local selection is unavailable. Dot access is disabled.', 'error');
  }
  void refreshLiveStatus();
}
openDotButton?.addEventListener('click', async () => {
  reportLive('Opening / reconnecting your Dot…', 'idle');
  try {
    const res = await chrome.runtime?.sendMessage?.({ kind: 'popup-open-dot' });
    const view = res?.action === 'focused' ? { tone: 'ok', text: 'Brought your Dot tab to the front.' }
      : res?.action === 'reloaded' || res?.action === 'navigated' || res?.action === 'created' ? { tone: 'idle', text: 'Reopening your Dot through ChatGPT… wait a few seconds.' }
      : res?.action === 'loading' ? { tone: 'idle', text: 'Your Dot tab is still loading…' }
      : { tone: 'warn', text: 'Could not open your Dot tab.' };
    reportLive(view.text, view.tone);
    setTimeout(() => { void refreshLiveStatus(); }, 1500);
  } catch {
    reportLive('Could not contact the extension background worker.', 'error');
  }
});
document.getElementById('connect').addEventListener('click', async () => {
  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    if (!tab?.id || !isDotUrl(tab.url)) { report('Open your Dot page in the selected tab first.', 'warn'); return; }
    const [result] = await chrome.scripting.executeScript({
      target: { tabId: tab.id, frameIds: [0] },
      func: () => {
        if (!/^https:\/\/chatgpt\.com\/dots\/(?:home|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32})$/.test(location.href)) return null;
        if ([...document.querySelectorAll('button')].some(b =>
          (b.getAttribute('aria-label') || b.textContent.trim()) === 'Hang up')) return null;
        const rows = [...document.querySelectorAll('main article.message-row[data-message-id]')];
        if (!rows.length) return null;
        const match = /^([a-f0-9]{32})~\1~CalpicoMessage~/.exec(rows[0].dataset.messageId);
        if (!match || !rows.every(row => row.dataset.messageId.startsWith(`${match[1]}~${match[1]}~CalpicoMessage~`))) return null;
        // The page also has a generic "Toggle profile" toolbar control.
        // Only a named Dot profile verifies identity; multiple named profiles stay ambiguous.
        const profiles = [...document.querySelectorAll('[data-orbit-profile-trigger=true]')]
          .map(profile => (profile.getAttribute('aria-label') || '').replace(/^(Open|Close) /, ''))
          .filter(label => label.length <= 200 && /.+[’']s profile$/.test(label));
        if (profiles.length !== 1) return null;
        const profileLabel = profiles[0];
        return { namespace: match[1], profileLabel };
      },
    });
    if (!result?.result) { report('Could not verify one idle Dot. End any call and open your Dot conversation first.', 'warn'); return; }
    await chrome.storage.local.set({ dotSelection: result.result });
    await selectionStatus('Dot selected locally. The companion must match this selection.');
  } catch { report('Selection failed. Existing local configuration was kept.', 'error'); }
});
document.getElementById('disconnect').addEventListener('click', async () => {
  try { await chrome.storage.local.remove('dotSelection'); await selectionStatus('Dot disconnected.'); }
  catch { report('Could not clear the local selection.', 'error'); }
});
void selectionStatus();
try { chrome.proxy?.settings?.onChange?.addListener?.(() => { void refreshLiveStatus(); }); } catch {}
const livePoll = setInterval(() => { void refreshLiveStatus(); }, 1500);
livePoll?.unref?.();
window.addEventListener?.('pagehide', () => clearInterval(livePoll));
window.addEventListener?.('unload', () => clearInterval(livePoll));

// One entry point for text setup. This user-clicked action reuses an existing
// page in this window, and never opens a call or submits a message.
document.getElementById('open-codex')?.addEventListener('click', async () => {
  const status = document.getElementById('codex-status');
  try {
    const tabs = await chrome.tabs.query({currentWindow:true});
    const local = /^https:\/\/chatgpt\.com\/local\/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
    const candidates = tabs.filter(tab => !tab.incognito && (local.test(tab.url || '') || tab.url === 'https://chatgpt.com/'));
    const tab = candidates.find(tab => tab.active) || candidates.find(tab => local.test(tab.url || '')) || candidates[0];
    if (tab?.id !== undefined) await chrome.tabs.update(tab.id, {active:true});
    else await chrome.tabs.create({url:'https://chatgpt.com/',active:true});
    status.textContent = 'Codex is open. Select a chat on your watch.';
  } catch { status.textContent = 'Could not open Codex. Open chatgpt.com in this window and retry.'; }
});


const FEEDBACK_ENDPOINT_URL = 'https://agentic-wear-feedback.cleanuxlabs.workers.dev';
const PUBLIC_ISSUES_URL = 'https://github.com/Bughunter-Geek/agentic-wear/issues';
const MAX_POPUP_FEEDBACK_NOTE = 4000;
const MAX_POPUP_FEEDBACK_BYTES = 4 * 1024 * 1024;
const ALLOWED_POPUP_MIME = new Set(['image/png', 'image/jpeg']);

const toggleFeedbackButton = document.getElementById('toggle-feedback');
const openGithubIssuesButton = document.getElementById('open-github-issues');
const feedbackPanel = document.getElementById('feedback-panel');
const feedbackNoteInput = document.getElementById('feedback-note');
const feedbackIncludeStatus = document.getElementById('feedback-include-status');
let pendingPublicFeedback = null;
const feedbackFileInput = document.getElementById('feedback-file');
const submitFeedbackButton = document.getElementById('submit-feedback');
const cancelFeedbackButton = document.getElementById('cancel-feedback');
const feedbackStatusEl = document.getElementById('feedback-status');

function setFeedbackStatus(text, tone = 'idle') {
  if (!feedbackStatusEl) return;
  feedbackStatusEl.textContent = text;
  feedbackStatusEl.dataset.tone = tone;
}

function feedbackEndpoint() {
  const override = typeof window !== 'undefined' && typeof window.__AGENTIC_WEAR_FEEDBACK_URL === 'string'
    ? window.__AGENTIC_WEAR_FEEDBACK_URL
    : FEEDBACK_ENDPOINT_URL;
  return override.trim().replace(/\/+$/, '');
}

function openExternalPage(targetUrl) {
  if (chrome?.tabs?.create) {
    return chrome.tabs.create({ url: targetUrl, active: true });
  }
  if (typeof window !== 'undefined' && typeof window.open === 'function') {
    window.open(targetUrl, '_blank', 'noopener,noreferrer');
  }
  return undefined;
}

function buildChromeFeedbackMetadata(info, manifestVersion) {
  return {
    extensionVersion: String(info?.extensionVersion || manifestVersion || 'unknown').slice(0, 40),
    hostStatus: String(info?.nativeConnected ? (info?.hostStatus || 'connected') : 'offline').slice(0, 40),
    vpn: String(info?.vpn || 'unknown').slice(0, 24),
    dotLinked: Boolean(info?.dotLinked),
    dotOpen: Boolean(info?.dotOpen),
    dotTextReady: Boolean(info?.dotTextReady),
    dotVoiceReady: Boolean(info?.dotVoiceReady),
    voiceHookVersion: String(info?.voiceHookVersion || 'inactive').slice(0, 40),
  };
}

toggleFeedbackButton?.addEventListener('click', () => {
  if (!feedbackPanel) return;
  feedbackPanel.hidden = !feedbackPanel.hidden;
  setFeedbackStatus('');
});

cancelFeedbackButton?.addEventListener('click', () => {
  if (feedbackPanel) feedbackPanel.hidden = true;
  setFeedbackStatus('');
});

openGithubIssuesButton?.addEventListener('click', async () => {
  try { await openExternalPage(PUBLIC_ISSUES_URL); } catch {}
});

submitFeedbackButton?.addEventListener('click', async () => {
  const note = String(feedbackNoteInput?.value || '').trim();
  const file = feedbackFileInput?.files?.[0] || null;
  if (!note && !file) {
    setFeedbackStatus('Add a description or screenshot before posting.', 'warn');
    return;
  }
  if (note.length > MAX_POPUP_FEEDBACK_NOTE) {
    setFeedbackStatus(`Keep your note under ${MAX_POPUP_FEEDBACK_NOTE} characters.`, 'warn');
    return;
  }
  if (file) {
    if (!ALLOWED_POPUP_MIME.has(file.type)) {
      setFeedbackStatus('Only PNG and JPEG images can be attached here.', 'warn');
      return;
    }
    if (file.size > MAX_POPUP_FEEDBACK_BYTES) {
      setFeedbackStatus('Screenshot is too large (max 4 MB).', 'warn');
      return;
    }
  }
  let manifestVersion = 'unknown';
  try { manifestVersion = chrome.runtime.getManifest?.().version || 'unknown'; } catch {}
  let info = lastLiveInfo;
  if (!info && feedbackIncludeStatus?.checked === true && chrome?.runtime?.sendMessage) {
    try { info = await chrome.runtime.sendMessage({ kind: 'popup-status' }); } catch {}
  }
  const safeStatusText = feedbackIncludeStatus?.checked === true ? formatSafeStatus(info) : '';
  const endpoint = feedbackEndpoint();
  if (!endpoint) {
    if (file) { setFeedbackStatus('The feedback service is unavailable. Your screenshot is still selected.', 'warn'); return; }
    const title = encodeURIComponent(`[2.0 Beta 1][Chrome] ${(note.split(/\r?\n/)[0] || 'Feedback').slice(0, 72)}`);
    const body = encodeURIComponent([
      note,
      safeStatusText ? `\n### Safe diagnostics\n\`\`\`text\n${safeStatusText}\n\`\`\`` : '',
    ].filter(Boolean).join('\n'));
    try {
      await openExternalPage(`${PUBLIC_ISSUES_URL}/new?labels=alpha-feedback,from-chrome&title=${title}&body=${body}`);
      setFeedbackStatus('Opened pre-filled GitHub Issue tab (1-tap feedback endpoint not configured in this build).', 'ok');
    } catch {
      setFeedbackStatus(`Open ${PUBLIC_ISSUES_URL} to post your issue.`, 'warn');
    }
    return;
  }
  if (submitFeedbackButton) submitFeedbackButton.disabled = true;
  setFeedbackStatus('Posting publicly on GitHub…', 'idle');
  try {
    if (file) {
      const status = await fetch(endpoint + '/v1/media-status', { redirect: 'error', cache: 'no-store' }).catch(() => null);
      const media = status?.ok ? await status.json().catch(() => null) : null;
      if (media?.acceptsMedia !== true) {
        setFeedbackStatus('Public attachments are unavailable. Your note and screenshot are still here.', 'warn');
        return;
      }
    }
    const payload = {
      version: 1,
      source: 'chrome',
      note,
      metadata: feedbackIncludeStatus?.checked === true
        ? buildChromeFeedbackMetadata(info, manifestVersion)
        : { extensionVersion: String(manifestVersion).slice(0, 40), privacyStatusOmitted: true },
    };
    if (!pendingPublicFeedback || pendingPublicFeedback.note !== note || pendingPublicFeedback.file !== file) {
      pendingPublicFeedback = { note, file, id: crypto.randomUUID() };
    }
    const form = new FormData();
    form.set('payload', JSON.stringify(payload));
    if (file) form.set('attachment', file, file.name || 'screenshot.png');
    const resp = await fetch(`${endpoint}/v1/feedback`, { method: 'POST', headers: { 'X-Feedback-Id': pendingPublicFeedback.id }, body: form, redirect: 'error' });
    const data = await resp.json().catch(() => ({}));
    if ((resp.ok && (data?.ok !== true || !Number.isSafeInteger(data.issueNumber) || data.issueNumber <= 0)) || data?.uncertain) {
      setFeedbackStatus('Delivery unconfirmed. Check GitHub Issues before posting again.', 'error');
      return;
    }
    if (!resp.ok) {
      setFeedbackStatus(data?.error || `Could not post feedback (HTTP ${resp.status}).`, 'error');
      return;
    }
    pendingPublicFeedback = null;
    if (feedbackNoteInput) feedbackNoteInput.value = '';
    if (feedbackFileInput) feedbackFileInput.value = '';
    const ref = data?.issueNumber ? ` (#${data.issueNumber})` : '';
    setFeedbackStatus(`Posted publicly on GitHub${ref}.`, 'ok');
  } catch {
    setFeedbackStatus('Delivery unconfirmed. Check GitHub Issues before posting again.', 'error');
  } finally {
    if (submitFeedbackButton) submitFeedbackButton.disabled = false;
  }
});

document.getElementById('review-feedback')?.addEventListener('click', async () => {
  const note = String(feedbackNoteInput?.value || '').trim();
  if (!note || note.length > MAX_POPUP_FEEDBACK_NOTE) {
    setFeedbackStatus('Add a description of up to 4,000 characters.', 'warn');
    return;
  }
  if (feedbackFileInput?.files?.length) {
    setFeedbackStatus('To include the selected screenshot, use Post publicly. Remove it to open a text draft.', 'warn');
    return;
  }
  const diagnostics = feedbackIncludeStatus?.checked ? formatSafeStatus(lastLiveInfo) : '';
  const draft = new URL(PUBLIC_ISSUES_URL + '/new');
  draft.searchParams.set('title', '[2.0 Beta 1][Chrome] ' + note.split(/\r?\n/)[0].slice(0, 72));
  draft.searchParams.set('body', diagnostics ? note + '\n\n### Diagnostics\n' + diagnostics : note);
  try {
    await openExternalPage(draft.href);
    setFeedbackStatus('Review your draft on GitHub. Your note is still here.', 'ok');
  } catch {
    setFeedbackStatus('Could not open GitHub. Your note is still here.', 'warn');
  }
});
