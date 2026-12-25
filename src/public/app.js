'use strict';

const byId = id => document.getElementById(id);

function navigate() {
  const page = location.hash === '#settings' ? 'settings' : 'pr';
  for (const link of document.querySelectorAll('nav a')) {
    const active = link.hash === `#${page}`;
    byId(link.hash.slice(1)).hidden = !active;
    if (active) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  }
  const title = byId(`${page}-title`);
  document.title = `${title.textContent} · Reviewlab`;
  if (location.hash) title.focus({ preventScroll: true });
  window.scrollTo(0, 0);
}
window.addEventListener('hashchange', navigate);
navigate();

async function post(path, body) {
  let response;
  try {
    response = await fetch(path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
      redirect: 'error'
    });
  } catch {
    throw new Error('Could not connect to Reviewlab. Check your connection and try again.');
  }
  const data = await response.json().catch(() => null);
  if (data?.error) throw new Error(data.error);
  if (!response.ok) throw new Error(`Server error (${response.status}).`);
  if (!data) throw new Error('The server returned an invalid response.');
  return data;
}

const statuses = new Map([
  ['added', 'Added'], ['removed', 'Removed'], ['modified', 'Modified'],
  ['renamed', 'Renamed'], ['copied', 'Copied'],
  ['changed', 'Changed'], ['unchanged', 'Unchanged']
]);

function span(className, text) {
  const element = document.createElement('span');
  element.className = className;
  element.textContent = text;
  return element;
}

function stats(additions, deletions) {
  const result = span('stats', '');
  result.append(span('plus', `+${additions}`), span('minus', `−${deletions}`));
  return result;
}

const empty = byId('empty');
const files = byId('files');
const prStatus = byId('pr-status');

function message(title, detail) {
  empty.hidden = false;
  empty.querySelector('h3').textContent = title;
  empty.querySelector('p').textContent = detail;
  prStatus.textContent = title;
}

function renderPullRequest({ base, head, files: changes }) {
  if (!Array.isArray(changes) || typeof base !== 'string' || typeof head !== 'string') {
    throw new Error('The server returned invalid pull request data.');
  }
  const list = document.createDocumentFragment();
  let added = 0;
  let removed = 0;
  for (const file of changes) {
    const item = document.createElement('li');
    item.append(span('name', file.filename), span('badge', statuses.get(file.status) ?? file.status),
      stats(file.additions, file.deletions));
    list.append(item);
    added += file.additions;
    removed += file.deletions;
  }
  byId('base').textContent = base;
  byId('head').textContent = head;
  byId('branches').hidden = false;
  byId('count').textContent = changes.length;
  byId('totals').replaceChildren(stats(added, removed));
  files.replaceChildren(list);
  if (!changes.length) {
    message('No changes', 'This pull request has no changed files.');
    return;
  }
  empty.hidden = true;
  prStatus.textContent = `Files: ${changes.length}. Lines added: ${added}. Lines removed: ${removed}.`;
}

const lookup = byId('lookup');
lookup.addEventListener('submit', async event => {
  event.preventDefault();
  const url = byId('url');
  if (url.readOnly) return;
  url.readOnly = true;
  lookup.querySelector('button').disabled = true;
  byId('pr-error').textContent = '';
  byId('count').textContent = '…';
  byId('totals').replaceChildren();
  byId('branches').hidden = true;
  files.replaceChildren();
  message('Loading files…', 'Fetching pull request data from GitHub.');
  try {
    renderPullRequest(await post('/api/pr', { url: url.value.trim() }));
  } catch (error) {
    byId('count').textContent = '—';
    byId('pr-error').textContent = error.message;
    message('Could not load files', 'Check the URL and try again.');
  } finally {
    url.readOnly = false;
    lookup.querySelector('button').disabled = false;
  }
});

const repo = byId('repo');
const preferences = byId('preferences');
const settingsStatus = byId('settings-status');
const settingsError = byId('settings-error');
let loadedRepo = null;

function clearFeedback() {
  settingsStatus.textContent = '';
  settingsError.textContent = '';
}

function unload() {
  loadedRepo = null;
  preferences.hidden = true;
  clearFeedback();
}
repo.addEventListener('input', unload);
preferences.addEventListener('input', clearFeedback);

async function requestSettings(settings, success) {
  if (repo.readOnly) return;
  const target = repo.value;
  if (settings === undefined) unload();
  else if (loadedRepo !== target) {
    unload();
    settingsError.textContent = 'Load the settings for this repository first.';
    return;
  }

  const controls = document.querySelectorAll('#settings button, #preferences input');
  repo.readOnly = true;
  for (const control of controls) control.disabled = true;
  settingsError.textContent = '';
  settingsStatus.textContent = settings ? 'Saving settings…' : 'Loading settings…';
  try {
    const { analysis, review } = await post('/api/settings', { repo: target, settings });
    if (repo.value !== target) return unload();
    const sast = analysis?.sast?.enabled;
    const dast = analysis?.dast?.enabled;
    const limit = review?.['max-suggestions'];
    if (typeof sast !== 'boolean' || typeof dast !== 'boolean' || !Number.isSafeInteger(limit) || limit < 1) {
      throw new Error('The server returned invalid settings.');
    }
    byId('sast').checked = sast;
    byId('dast').checked = dast;
    byId('limit').value = limit;
    byId('target').textContent = target;
    loadedRepo = target;
    preferences.hidden = false;
    settingsStatus.textContent = success;
  } catch (error) {
    settingsStatus.textContent = '';
    settingsError.textContent = error.message;
  } finally {
    repo.readOnly = false;
    for (const control of controls) control.disabled = false;
  }
}

byId('load').addEventListener('submit', event => {
  event.preventDefault();
  requestSettings(undefined, 'Settings loaded.');
});
preferences.addEventListener('submit', event => {
  event.preventDefault();
  const limit = byId('limit').valueAsNumber;
  if (!Number.isSafeInteger(limit) || limit < 1) {
    clearFeedback();
    settingsError.textContent = 'Enter a whole number from 1 to 9,007,199,254,740,991.';
    return;
  }
  requestSettings({
    analysis: { sast: { enabled: byId('sast').checked }, dast: { enabled: byId('dast').checked } },
    review: { 'max-suggestions': limit }
  }, 'Settings saved.');
});
byId('reset').addEventListener('click', () => {
  if (loadedRepo && window.confirm(`Restore default settings for ${loadedRepo}?`)) {
    requestSettings({}, 'Default settings restored.');
  }
});
