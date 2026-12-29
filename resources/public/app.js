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

function findingList(findings) {
  const results = document.createElement('ul');
  for (const { path, line, rule, message, severity } of findings) {
    const item = document.createElement('li');
    item.append(span('name', [path, line].filter(value => value != null).join(':')));
    if (severity) item.append(span('status', severity));
    if (rule) item.append(span('rule', rule));
    item.append(span('message', message));
    results.append(item);
  }
  return results;
}

function renderAI(ai) {
  const panel = byId('ai-panel');
  const result = byId('ai-result');
  result.replaceChildren();
  panel.hidden = !ai || ai.status === 'disabled';
  if (panel.hidden) return;
  result.append(stateLabel(ai.status));
  if (ai.reason) result.append(': ', ai.reason);
  if (ai.status === 'passed') {
    if (ai.findings?.length) result.append(findingList(ai.findings));
    else result.append(' — No findings.');
  }
}

function renderChecks({ id, checks = [], 'reports-expired': expired }) {
  const unavailable = 'No result. Check Docker access and the configured image.';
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
    if (findings?.length) check.append(findingList(findings));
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

function approvedIndices(job) {
  const choices = decisions.get(job.id);
  return job.suggestions.flatMap((_, i) => choices?.[i] === 'Approve' ? [i] : []);
}

function updatePublish(job) {
  const count = approvedIndices(job).length;
  publish.disabled = count === 0;
  publish.textContent = `${job.repository ? 'Create PR' : 'Publish review'} (${count})`;
}

function renderSuggestions(job) {
  const { suggestions = [], duplicate = 0, skipped = 0 } = job;
  const editable = canPublish(job);
  if (job.status !== 'ready' || decisions.get(job.id)?.preview !== job.preview) decisions.delete(job.id);
  if (editable && !decisions.has(job.id)) decisions.set(job.id, { preview: job.preview });
  const choices = decisions.get(job.id);
  const list = byId('suggestions');
  list.replaceChildren();
  for (const [index, { path, line, before, after, rule }] of suggestions.entries()) {
    const item = document.createElement('li');
    item.append(span('name', `${path}:${line}`));
    if (rule) item.append(span('rule', `Rule: ${rule}`));
    for (const [style, text] of [['minus', `- ${before}`], ['plus', `+ ${after}`]]) {
      const code = document.createElement('code');
      code.className = style;
      code.textContent = text;
      item.append(code);
    }
    if (editable) {
      const controls = document.createElement('div');
      controls.className = 'stats';
      controls.setAttribute('role', 'group');
      controls.setAttribute('aria-label', `${path}:${line}`);
      for (const label of ['Approve', 'Reject']) {
        const button = document.createElement('button');
        button.type = 'button';
        button.textContent = label;
        button.setAttribute('aria-pressed', choices[index] === label);
        button.onclick = () => {
          choices[index] = label;
          for (const option of controls.children) option.setAttribute('aria-pressed', option === button);
          updatePublish(job);
        };
        controls.append(button);
      }
      item.append(controls);
    } else if (job.status === 'published') {
      item.append(span('status', !job.approved || job.approved.includes(index) ? 'Published' : 'Not published'));
    }
    list.append(item);
  }
  publish.hidden = !editable;
  if (editable) updatePublish(job);
  byId('suggestion-count').textContent = suggestions.length;
  byId('review-status').textContent = job.repository
    ? `${suggestions.length ? '' : 'No fixable findings. '}Skipped: ${skipped}`
    : `${suggestions.length ? '' : 'No new suggestions. '}Duplicates: ${duplicate} · Skipped: ${skipped}`;
}

const publish = byId('publish');
const decisions = new Map();
const active = job => ['queued', 'running', 'publishing'].includes(job.status);
const pending = new Set();
const approvalErrors = new Map();
let jobs = [];
let pageStart = null;
let selected = null;
let current = null;
let generation = 0;
let selectionVersion = 0;
let timer;

function titleOf(job) {
  const match = job.url.match(/github\.com\/([^/]+\/[^/]+)\/pull\/(\d+)/i);
  return match ? `${job.repo || match[1]} #${match[2]}` : job.repo || job.url;
}

function openPage(start, id = null) {
  selectionVersion++;
  pageStart = start;
  jobs = [];
  byId('pages').hidden = true;
  select(id);
  byId('pr-status').textContent = 'Loading reviews…';
  refresh();
}

function renderHistory() {
  const list = byId('jobs');
  const rows = new Map(Array.from(list.children, row => [row.dataset.id, row]));
  jobs.forEach((job, index) => {
    let row = rows.get(job.id);
    if (!row) {
      row = document.createElement('button');
      row.dataset.id = job.id;
      const date = new Date(job.created).toLocaleString('en', { dateStyle: 'medium', timeStyle: 'short' });
      row.append(span('subject', titleOf(job)), stateLabel(job.status), span('date', date));
      row.onclick = () => {
        selectionVersion++;
        select(job.id);
        refresh(true);
      };
    }
    const pressed = String(job.id === selected);
    if (row.getAttribute('aria-pressed') !== pressed) row.setAttribute('aria-pressed', pressed);
    const state = row.children[1];
    if (state.dataset.state !== job.status) state.replaceWith(stateLabel(job.status));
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
  publish.hidden = true;
  renderHistory();
}

function canPublish(job) {
  return job?.status === 'ready' && job.suggestions?.length > 0 && job.preview != null &&
    !pending.has(job.id) && !approvalErrors.has(job.id);
}

function renderApplied({ execution, retention, analysis, review } = {}) {
  const details = [];
  if (execution?.profile) details.push(`Profile: ${execution.profile}`);
  if (execution?.timeout != null) details.push(`${execution.timeout} s timeout`);
  if (execution?.['memory-mb'] != null) details.push(`${execution['memory-mb']} MiB`);
  if (execution?.cpus != null) details.push(`CPUs: ${execution.cpus}`);
  const lines = [];
  if (details.length) lines.push(details.join(' · '));
  if (analysis) {
    const enabled = checkKinds.filter(kind => analysis[kind]?.enabled);
    lines.push(`Enabled checks: ${enabled.join(', ') || 'none'}`);
  }
  if (retention?.['report-days'] != null) lines.push(`Report retention (days): ${retention['report-days']}`);
  if (review?.['max-suggestions'] != null) lines.push(`Maximum suggestions: ${review['max-suggestions']}`);
  byId('applied').textContent = lines.join('\n');
}

function renderJob(job) {
  const filesChanged = current?.id !== job.id || (!current.files && job.files);
  const checksChanged = current?.id !== job.id || current['reports-expired'] !== job['reports-expired'] ||
    JSON.stringify(current.checks) !== JSON.stringify(job.checks);
  current = job;
  byId('pr-status').textContent = '';
  const title = byId('job-title');
  title.textContent = titleOf(job);
  title.href = job.url;
  byId('state').textContent = job.status;
  byId('state').dataset.state = job.status;
  byId('job-url').textContent = job.url;
  byId('branches').textContent = [job.branch && `Default branch: ${job.branch}`, job.base && `Base: ${job.base}`, job.head && `Head: ${job.head}`].filter(Boolean).join('\n');
  renderApplied(job.settings ?? {});
  byId('expiry').textContent = job['reports-expired'] ? 'Reports expired' : '';
  let progress = job.stage || '';
  const pull = byId('created-pr');
  pull.hidden = !job['pull-url'];
  if (!pull.hidden) pull.href = job['pull-url'];
  if (pending.has(job.id)) progress = job.repository ? 'Creating pull request…' : 'Publishing suggestions…';
  else if (job.status === 'published') progress = job.repository ? `Fixes in PR: ${job.published}` : `Published suggestions: ${job.published ?? job.suggestions?.length ?? 0}`;
  else if (job.status === 'unknown') progress = 'Publication outcome unknown. Check GitHub before submitting again.';
  byId('progress').textContent = progress;
  byId('job-error').textContent = job.error || '';
  byId('approval-error').textContent = job.error ? '' : approvalErrors.get(job.id) || '';
  byId('file-panel').hidden = !job.files;
  byId('analysis').hidden = !job.suggestions;
  if (filesChanged) renderFiles(job.files ?? []);
  if (checksChanged) renderChecks(job);
  renderAI(job.ai);
  renderSuggestions(job);
  if (!publish.hidden) byId('review-status').append(job.repository
    ? ` Create a branch and pull request into ${job.branch} with approved fixes only.`
    : ' Only approved suggestions will be published.');
  byId('detail').hidden = false;
}

// A new selection or mutation supersedes both requests in an older refresh.
async function refresh(force = false) {
  clearTimeout(timer);
  const version = ++generation;
  let retry = false;
  try {
    const known = jobs.map(job => [job.id, job.updated]);
    const result = await post('/api/queue', { start: pageStart, known });
    if (version !== generation) return;
    const next = jobs.slice(0, result.size);
    for (const [index, change] of result.changes) {
      next[index] = typeof change === 'number' ? jobs[change] : change;
    }
    jobs = next;
    byId('job-count').textContent = result.total;
    byId('pages').hidden = !pageStart && !result.older;
    byId('newer').disabled = !pageStart;
    byId('older').disabled = !result.older;
    byId('newer').onclick = () => openPage(result.newer);
    byId('older').onclick = () => openPage(result.older);
    byId('queue-error').textContent = '';
    let summary = jobs.find(job => job.id === selected);
    if (!summary) {
      summary = jobs[0];
      select(summary?.id ?? null);
    } else if (result.changes.length) renderHistory();
    if (!summary) return;
    if (current && current.updated > summary.updated) {
      jobs[jobs.indexOf(summary)] = current;
      renderHistory();
      retry = true;
      return;
    }
    const unchanged = current && current.updated === summary.updated && current.status === summary.status &&
      (!summary.head || current.head === summary.head);
    if (!force && unchanged) return;
    if (!unchanged) publish.hidden = true;
    const job = await post('/api/job', { id: selected });
    if (version !== generation) return;
    if (job.id !== selected || job.updated < summary.updated) throw new Error('Review changed. Refresh to load the latest version.');
    if (job.status !== 'ready') approvalErrors.delete(job.id);
    jobs[jobs.indexOf(summary)] = job;
    if (job.status !== summary.status) renderHistory();
    renderJob(job);
  } catch (error) {
    if (version !== generation) return;
    retry = true;
    byId('queue-error').textContent = error.message;
    byId('pr-status').textContent = '';
    publish.hidden = true;
  } finally {
    if (version === generation && (retry || jobs.some(active))) {
      timer = setTimeout(() => refresh(retry), retry ? 5000 : 2000);
    }
  }
}

publish.onclick = async () => {
  const job = current;
  if (publish.hidden || !canPublish(job)) return;
  const approved = approvedIndices(job);
  if (!approved.length) return;
  const issues = (job.checks ?? []).filter(check => !['passed', 'disabled'].includes(check.status));
  const warning = issues.length ? issues.map(check => `${check.name}: ${check.status}`).join(' · ') + '\n\n' : '';
  const action = job.repository
    ? `Commit ${approved.length} approved fix(es) to a new branch in ${job.repo} and open a pull request into ${job.branch}?\n\nThis may trigger CI. It will not merge the pull request.`
    : `Publish ${approved.length} approved suggestion(s) to ${job.url} as a GitHub COMMENT review only?\n\nThis does not approve the pull request or apply changes.`;
  if (!window.confirm(warning + action)) return;
  const { id, preview } = job;
  pending.add(id);
  renderJob(job);
  try {
    const updated = await post('/api/approve', { id, preview, approved, action: job.repository ? 'create-pr' : 'comment' });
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
    if (version === selectionVersion) openPage(null, job.id);
    else refresh();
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
    const { analysis, execution, retention, review, profiles } = await post('/api/settings', { repo: target, settings });
    if (repo.value !== target) return unload();
    const profile = byId('profile');
    const names = profiles ?? (settings && Array.from(profile.options, option => option.value));
    const selectedProfile = execution?.profile ?? 'clojure';
    const values = {
      timeout: execution?.timeout, 'memory-mb': execution?.['memory-mb'], cpus: execution?.cpus,
      'report-days': retention?.['report-days'],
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
    retention: { 'report-days': byId('report-days').valueAsNumber },
    review: { 'max-suggestions': byId('limit').valueAsNumber }
  }, 'Settings saved.');
});
byId('reset').addEventListener('click', () => {
  if (loadedRepo && window.confirm(`Restore default settings for ${loadedRepo}?`)) {
    requestSettings({}, 'Default settings restored.');
  }
});
