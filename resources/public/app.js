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
  if (page === 'settings') loadRepositories();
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
    throw new Error(path === '/api/approve' ? 'Publication outcome unknown.' : 'Could not connect to Reviewlab. Check your connection and try again.');
  }
  const data = await response.json().catch(() => null);
  if (data?.error && (!response.ok || !data.id)) throw new Error(data.error);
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

function stateLabel(status) {
  const label = span('status', status);
  label.dataset.state = status;
  return label;
}

function stats(additions, deletions) {
  const result = span('stats', '');
  result.append(span('plus', `+${additions}`), span('minus', `−${deletions}`));
  return result;
}

function renderFiles(changes = []) {
  const list = document.createDocumentFragment();
  let added = 0;
  let removed = 0;
  for (const file of changes) {
    const item = document.createElement('li');
    item.append(span('name', file.filename), span('status', statuses.get(file.status) ?? file.status),
      stats(file.additions, file.deletions));
    list.append(item);
    added += file.additions;
    removed += file.deletions;
  }
  byId('count').textContent = changes.length;
  byId('totals').replaceChildren(stats(added, removed));
  byId('files').replaceChildren(list);
}

function addReport(check, id, name, expired) {
  const button = document.createElement('button');
  button.type = 'button';
  button.textContent = expired ? 'Log expired' : 'Load log';
  button.disabled = !!expired;
  const log = document.createElement('pre');
  log.hidden = true;
  log.tabIndex = 0;
  log.setAttribute('role', 'status');
  button.onclick = async () => {
    if (button.disabled || button.hasAttribute('aria-disabled')) return;
    button.setAttribute('aria-disabled', 'true');
    button.textContent = 'Loading…';
    log.hidden = true;
    try {
      const { output } = await post('/api/report', { id, name });
      if (typeof output !== 'string') throw new Error('The server returned an invalid log.');
      log.textContent = output || 'No output.';
      log.hidden = false;
      if (button === document.activeElement) log.focus();
      button.remove();
    } catch (error) {
      log.textContent = error.message;
      button.textContent = 'Retry log';
      button.removeAttribute('aria-disabled');
      log.hidden = false;
    }
  };
  check.append(button, log);
}

function renderChecks({ id, settings, checks = [], 'reports-expired': expired }) {
  const unavailable = settings?.local ? 'No result. Check the local tools and server user permissions.' : 'No result. Check worker access, the container runtime and the configured image.';
  const list = byId('checks');
  list.replaceChildren();
  byId('check-panel').hidden = !checks.length;
  for (const { name, status, output: logText, duration, findings, report } of checks) {
    const output = report || expired ? '' : logText || (status === 'unavailable' ? unavailable : '');
    const check = document.createElement(output ? 'details' : 'div');
    const row = document.createElement(output ? 'summary' : 'div');
    row.className = 'check';
    row.append(span('check-name', name));
    if (duration != null) row.append(span('duration', `${duration} ms`));
    row.append(stateLabel(status));
    check.append(row);
    if (findings?.length) {
      const results = document.createElement('ul');
      for (const { path, line, rule, message, severity } of findings) {
        const item = document.createElement('li');
        item.append(span('name', [path, line].filter(value => value != null).join(':')));
        if (severity) item.append(span('status', severity));
        if (rule) item.append(span('rule', rule));
        item.append(span('message', message));
        results.append(item);
      }
      check.append(results);
    }
    if (report) addReport(check, id, name, expired);
    if (output) {
      const log = document.createElement('pre');
      log.textContent = output;
      log.tabIndex = 0;
      check.append(log);
      check.open = status === 'failed';
    }
    list.append(check);
  }
}

function renderSuggestions({ suggestions = [], duplicate = 0, skipped = 0 }) {
  const list = byId('suggestions');
  list.replaceChildren();
  for (const { path, line, before, after, rule } of suggestions) {
    const item = document.createElement('li');
    item.append(span('name', `${path}:${line}`));
    if (rule) item.append(span('rule', `Rule: ${rule}`));
    for (const [style, text] of [['minus', `- ${before}`], ['plus', `+ ${after}`]]) {
      const code = document.createElement('code');
      code.className = style;
      code.textContent = text;
      item.append(code);
    }
    list.append(item);
  }
  byId('suggestion-count').textContent = suggestions.length;
  byId('review-status').textContent = `${suggestions.length ? '' : 'No new suggestions. '}Duplicates: ${duplicate} · Skipped: ${skipped}`;
}

const approve = byId('approve');
const localChecks = byId('local-checks');
const deciding = new Set();
const active = job => ['queued', 'running', 'publishing'].includes(job.status);
const pending = new Set();
const approvalErrors = new Map();
let jobs = [];
let selected = null;
let current = null;
let generation = 0;
let selectionVersion = 0;
let timer;

function titleOf(job) {
  const match = job.url.match(/github\.com\/([^/]+\/[^/]+)\/pull\/(\d+)/i);
  return match ? `${job.repo || match[1]} #${match[2]}` : job.repo || job.url;
}

function renderHistory() {
  byId('job-count').textContent = jobs.length;
  const list = byId('jobs');
  const rows = new Map(Array.from(list.children, row => [row.dataset.id, row]));
  jobs.forEach((job, index) => {
    let row = rows.get(job.id);
    if (!row) {
      row = document.createElement('button');
      row.dataset.id = job.id;
      row.onclick = () => {
        selectionVersion++;
        select(job.id);
        refresh(true);
      };
    }
    row.setAttribute('aria-pressed', job.id === selected);
    const state = stateLabel(job.status);
    const date = new Date(job.created).toLocaleString('en', { dateStyle: 'medium', timeStyle: 'short' });
    row.replaceChildren(span('subject', titleOf(job)), state, span('date', date));
    if (list.children[index] !== row) list.insertBefore(row, list.children[index] || null);
    rows.delete(job.id);
  });
  for (const row of rows.values()) row.remove();
}

function select(id) {
  selected = id;
  current = null;
  byId('checks').replaceChildren();
  byId('detail').hidden = true;
  byId('metadata').open = false;
  byId('pr-status').textContent = id ? 'Loading review…' : 'No reviews yet.';
  approve.hidden = true;
  localChecks.hidden = true;
  renderHistory();
}

function canApprove(job) {
  return job?.status === 'ready' && job.suggestions?.length > 0 && job.preview != null &&
    !pending.has(job.id) && !approvalErrors.has(job.id);
}

function renderApplied({ execution, retention, analysis, review, local, podman } = {}) {
  const details = local ? ['Local checks'] : podman ? ['Rootless Podman'] : [];
  if (execution?.profile) details.push(`Profile: ${execution.profile}`);
  if (execution?.timeout != null) details.push(`${execution.timeout} s timeout`);
  if (!local && !podman && execution?.['memory-mb'] != null) details.push(`${execution['memory-mb']} MiB`);
  if (!local && !podman && execution?.cpus != null) details.push(`CPUs: ${execution.cpus}`);
  const lines = [];
  if (details.length) lines.push(details.join(' · '));
  if (analysis) {
    const enabled = checkKinds.filter(kind => analysis[kind]?.enabled);
    lines.push(`Enabled checks: ${enabled.join(', ') || 'none'}`);
  }
  if (retention) lines.push(`Retention (days): source ${retention['source-days']} · reports ${retention['report-days']}`);
  if (review?.['max-suggestions'] != null) lines.push(`Maximum suggestions: ${review['max-suggestions']}`);
  byId('applied').textContent = lines.join('\n');
}

function renderJob(job) {
  const checksChanged = current?.id !== job.id || current['reports-expired'] !== job['reports-expired'] ||
    current.settings?.local !== job.settings?.local || JSON.stringify(current.checks) !== JSON.stringify(job.checks);
  if (current?.id !== job.id || current.head !== job.head || job.status !== 'waiting') byId('run-error').textContent = '';
  current = job;
  localChecks.hidden = job.status !== 'waiting' || !job.head;
  byId('local-head').textContent = job.head || '';
  byId('run').disabled = byId('skip').disabled = deciding.has(job.id);
  byId('pr-status').textContent = '';
  byId('job-title').textContent = titleOf(job);
  byId('state').textContent = job.status;
  byId('state').dataset.state = job.status;
  byId('job-url').textContent = job.url;
  byId('branches').textContent = [job.base && `Base: ${job.base}`, job.head && `Head: ${job.head}`].filter(Boolean).join('\n');
  renderApplied(job.settings ?? {});
  byId('expiry').textContent = [job['source-expired'] && 'Source expired', job['reports-expired'] && 'Reports expired'].filter(Boolean).join(' · ');
  let progress = job.stage || '';
  if (pending.has(job.id)) progress = 'Publishing suggestions…';
  else if (job.status === 'published') progress = `Published suggestions: ${job.published ?? job.suggestions?.length ?? 0}`;
  else if (job.status === 'unknown') progress = 'Publication outcome unknown. Check GitHub before submitting again.';
  byId('progress').textContent = progress;
  byId('job-error').textContent = job.error || '';
  byId('approval-error').textContent = job.error ? '' : approvalErrors.get(job.id) || '';
  byId('file-panel').hidden = !job.files;
  byId('analysis').hidden = !job.suggestions;
  renderFiles(job.files);
  if (checksChanged) renderChecks(job);
  renderSuggestions(job);
  approve.hidden = !canApprove(job);
  if (!approve.hidden) byId('review-status').append(' Approve posts comments only. It does not approve the pull request.');
  byId('detail').hidden = false;
}

// A new selection or mutation supersedes both requests in an older refresh.
async function refresh(force = false) {
  clearTimeout(timer);
  const version = ++generation;
  let retry = false;
  try {
    const result = await post('/api/queue', {});
    if (version !== generation) return;
    jobs = result.jobs;
    byId('queue-error').textContent = '';
    let summary = jobs.find(job => job.id === selected);
    if (!summary) {
      summary = jobs[0];
      select(summary?.id ?? null);
    } else renderHistory();
    if (!summary) return;
    if (current && current.updated > summary.updated) {
      jobs[jobs.indexOf(summary)] = current;
      renderHistory();
      retry = true;
      return;
    }
    const unchanged = current && current.updated === summary.updated && current.status === summary.status &&
      (!summary.head || current.head === summary.head);
    if (!force && unchanged && !active(current) && !(current.status === 'waiting' && localChecks.hidden)) return;
    if (!unchanged) {
      approve.hidden = true;
      localChecks.hidden = true;
    }
    const job = await post('/api/job', { id: selected });
    if (version !== generation) return;
    if (job.id !== selected || job.updated < summary.updated) throw new Error('Review changed. Refresh to load the latest version.');
    if (job.status !== 'ready') approvalErrors.delete(job.id);
    jobs[jobs.indexOf(summary)] = job;
    renderHistory();
    renderJob(job);
  } catch (error) {
    if (version !== generation) return;
    retry = true;
    byId('queue-error').textContent = error.message;
    byId('pr-status').textContent = '';
    approve.hidden = true;
    localChecks.hidden = true;
  } finally {
    if (version === generation && (retry || jobs.some(active))) {
      timer = setTimeout(() => refresh(retry), retry ? 5000 : 2000);
    }
  }
}

async function decideChecks(run) {
  if (localChecks.hidden || byId('run').disabled || current?.status !== 'waiting' || !current.head) return;
  const { id, head, url } = current;
  if (run && !window.confirm(`Run local checks for ${url}?\nHead SHA: ${head}\n\n${byId('local-risk').textContent}`)) return;
  deciding.add(id);
  byId('run').disabled = byId('skip').disabled = true;
  byId('run-error').textContent = '';
  try {
    const updated = await post('/api/run', { id, head, run });
    if (updated.id !== id || updated.head !== head) throw new Error('Review changed. Refresh to load the latest version.');
    if (current?.id === id && current.head === head && current.status === 'waiting' && current.updated <= updated.updated) {
      renderJob(updated);
    }
  } catch (error) {
    if (current?.id === id && current.head === head && current.status === 'waiting') byId('run-error').textContent = error.message;
  } finally {
    deciding.delete(id);
    refresh(true);
  }
}
byId('run').onclick = () => decideChecks(true);
byId('skip').onclick = () => decideChecks(false);

approve.onclick = async () => {
  const job = current;
  if (approve.hidden || !canApprove(job)) return;
  const issues = (job.checks ?? []).filter(check => !['passed', 'disabled'].includes(check.status));
  const warning = issues.length ? issues.map(check => `${check.name}: ${check.status}`).join(' · ') + '\n\n' : '';
  if (!window.confirm(`${warning}Publish ${job.suggestions.length} suggestion(s) to ${job.url} as a GitHub COMMENT review only?\n\nThis does not approve the pull request or apply changes.`)) return;
  const { id, preview } = job;
  pending.add(id);
  renderJob(job);
  try {
    const updated = await post('/api/approve', { id, preview });
    if (updated.id !== id) throw new Error('Publication outcome unknown.');
    pending.delete(id);
    if (selected === id && (!current || current.updated <= updated.updated)) renderJob(updated);
  } catch (error) {
    pending.delete(id);
    approvalErrors.set(id, `${error.message} Check GitHub and queue a new review before trying again.`);
    if (selected === id && current?.status === 'ready') renderJob(current);
  } finally {
    refresh();
  }
};

const lookup = byId('lookup');
lookup.addEventListener('submit', async event => {
  event.preventDefault();
  const url = byId('url');
  if (url.readOnly) return;
  const version = selectionVersion;
  url.readOnly = true;
  lookup.querySelector('button').disabled = true;
  byId('pr-error').textContent = '';
  try {
    const job = await post('/api/queue', { url: url.value.trim() });
    if (!job.id) throw new Error('The server returned an invalid job.');
    url.value = '';
    if (version === selectionVersion) select(job.id);
    refresh();
  } catch (error) {
    byId('pr-error').textContent = error.message;
  } finally {
    url.readOnly = false;
    lookup.querySelector('button').disabled = false;
  }
});
byId('refresh').onclick = () => refresh(true);
refresh();

const checkKinds = ['tests', 'lint', 'sast', 'dast'];
const repo = byId('repo');
const preferences = byId('preferences');
const settingsStatus = byId('settings-status');
const settingsError = byId('settings-error');
let loadedRepo = null;

async function loadRepositories() {
  const list = byId('repos');
  const status = byId('repo-status');
  if (list.hasAttribute('aria-busy')) return;
  list.setAttribute('aria-busy', 'true');
  status.textContent = 'Loading repositories…';
  try {
    const { repos, github } = await post('/api/repos', {});
    list.replaceChildren(...repos.map(name => new Option(name, name)));
    status.textContent = github ? '' : 'GitHub list unavailable. Select a known repository or enter owner/repo.';
  } catch (error) {
    status.textContent = error.message;
  } finally {
    list.removeAttribute('aria-busy');
  }
}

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

  const controls = document.querySelectorAll('#settings button, #preferences input, #profile');
  repo.readOnly = true;
  for (const control of controls) control.disabled = true;
  settingsError.textContent = '';
  settingsStatus.textContent = settings ? 'Saving settings…' : 'Loading settings…';
  try {
    const { analysis, execution, retention, review, profiles, local = false, podman = false } = await post('/api/settings', { repo: target, settings });
    if (repo.value !== target) return unload();
    const profile = byId('profile');
    const names = profiles ?? (settings && Array.from(profile.options, option => option.value));
    const selectedProfile = execution?.profile ?? 'clojure';
    const values = {
      timeout: execution?.timeout, 'memory-mb': execution?.['memory-mb'], cpus: execution?.cpus,
      'source-days': retention?.['source-days'], 'report-days': retention?.['report-days'],
      limit: review?.['max-suggestions']
    };
    for (const key of Object.keys(values)) {
      const input = byId(key);
      values[key] ??= Number(input.defaultValue);
      if (!Number.isSafeInteger(values[key]) || values[key] < input.min || values[key] > input.max) {
        throw new Error('The server returned invalid settings.');
      }
    }
    if (!Array.isArray(names) || !names.every(name => typeof name === 'string' && name.trim()) || !names.includes(selectedProfile) ||
        checkKinds.some(kind => typeof analysis?.[kind]?.enabled !== 'boolean')) {
      throw new Error('The server returned invalid settings.');
    }
    profile.replaceChildren(...names.map(name => new Option(name, name)));
    profile.value = selectedProfile;
    for (const kind of checkKinds) byId(kind).checked = analysis[kind].enabled;
    for (const [key, value] of Object.entries(values)) byId(key).value = value;
    byId('memory-mb').parentElement.hidden = byId('cpus').parentElement.hidden = local || podman;
    byId('check-mode').textContent = local ? 'Local checks run with the server user’s permissions. Only run trusted code.'
         : podman ? 'Rootless Podman runs each check in a separate container without external network access.'
         : 'Checks require a configured worker.';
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
  if (!preferences.reportValidity()) return;
  requestSettings({
    analysis: Object.fromEntries(checkKinds.map(kind => [kind, { enabled: byId(kind).checked }])),
    execution: {
      profile: byId('profile').value, timeout: byId('timeout').valueAsNumber,
      'memory-mb': byId('memory-mb').valueAsNumber, cpus: byId('cpus').valueAsNumber
    },
    retention: { 'source-days': byId('source-days').valueAsNumber, 'report-days': byId('report-days').valueAsNumber },
    review: { 'max-suggestions': byId('limit').valueAsNumber }
  }, 'Settings saved.');
});
byId('reset').addEventListener('click', () => {
  if (loadedRepo && window.confirm(`Restore default settings for ${loadedRepo}?`)) {
    requestSettings({}, 'Default settings restored.');
  }
});
