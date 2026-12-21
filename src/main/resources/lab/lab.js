const form = document.querySelector('form');
const button = form.querySelector('button');
const connection = document.querySelector('#connection');
const error = document.querySelector('#error');
const providers = ['Seoul', 'Busan', 'Incheon'];
const ms = value => value.toLocaleString('en-US') + ' ms';
const $ = id => document.getElementById(id);

function element(tag, className, text) {
  const node = document.createElement(tag);
  node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function createChart(phase) {
  const section = $(phase);
  const output = section.querySelector('output');
  const timeline = element('div', 'timeline');
  const grid = element('div', 'grid');
  timeline.append(grid);
  const ticks = [0, 1, 2, 3].map(index => {
    const tick = element('div', 'tick');
    tick.style.left = (index * 100 / 3) + '%';
    const label = element('span', '');
    tick.append(label);
    grid.append(tick);
    return label;
  });
  function row(label, extra = '') {
    const line = element('div', 'row ' + extra);
    const track = element('div', 'track');
    line.append(element('span', '', label), track);
    timeline.append(line);
    return track;
  }
  const tracks = Array.from({length: 12}, (_, i) =>
    row(Math.floor(i / 3) + 1 + ' ' + providers[i % 3]));
  const probes = row('Loop probes', 'probes');
  section.append(timeline);
  return {output, ticks, tracks, probes};
}

const charts = {sequential: createChart('sequential'), concurrent: createChart('concurrent')};
let scale;
let animation;

function reset() {
  scale = 0;
  for (const chart of Object.values(charts)) {
    chart.output.textContent = '-';
    chart.requests = [];
    chart.replies = [];
    chart.tracks.forEach(track => track.replaceChildren());
    chart.probes.replaceChildren();
  }
  document.querySelectorAll('dd').forEach(node => node.textContent = '-');
  $('errors').className = '';
  $('thread').textContent = '';
  error.hidden = true;
  fitScale(3000);
}

function percent(time) {
  return Math.min(100, time * 100 / scale) + '%';
}

function fitScale(elapsed) {
  if (elapsed <= scale) return;
  // Both charts share an axis even when one run exceeds the initial three seconds.
  scale = Math.ceil(elapsed / 300) * 300;
  for (const chart of Object.values(charts)) {
    chart.ticks.forEach((tick, i) => {
      tick.textContent = i === 0 ? '0' : (scale * i / 3000) + 's';
    });
    chart.requests.forEach(request => {
      request.bar.style.left = percent(request.startMs);
      if (request.endMs !== undefined) {
        request.bar.style.width = percent(request.endMs - request.startMs);
      }
    });
    chart.replies.forEach(({mark, atMs}) => mark.style.left = percent(atMs));
  }
}

function animate(now) {
  for (const chart of Object.values(charts)) {
    for (const request of chart.requests) {
      if (request.endMs !== undefined) continue;
      const duration = Math.min(scale - request.startMs, Math.max(0, now - request.received));
      request.bar.style.width = percent(duration);
    }
  }
  animation = requestAnimationFrame(animate);
}

function update(frame) {
  if (frame.event === 'error') throw new Error('Comparison failed. Try again.');
  connection.textContent = 'Connected';
  connection.className = 'connected';
  $('thread').textContent = frame.thread;
  const chart = charts[frame.phase];
  switch (frame.event) {
    case 'start': {
      fitScale(frame.startMs);
      const bar = element('div', 'bar pending');
      bar.style.left = percent(frame.startMs);
      chart.tracks[frame.index].append(bar);
      chart.requests[frame.index] = {bar, startMs: frame.startMs, received: performance.now()};
      break;
    }
    case 'finish': {
      fitScale(frame.endMs);
      const request = chart.requests[frame.index];
      request.endMs = frame.endMs;
      const duration = ms(frame.endMs - frame.startMs);
      request.bar.style.width = percent(frame.endMs - frame.startMs);
      request.bar.className = frame.status === 'UNAVAILABLE' ? 'bar failed' : 'bar';
      request.bar.title = frame.provider + ' / ' + frame.status + ' / ' + duration;
      request.bar.setAttribute('role', 'img');
      request.bar.setAttribute('aria-label', request.bar.title);
      break;
    }
    case 'probe': {
      fitScale(frame.atMs);
      const mark = element('i', '');
      mark.title = ms(frame.atMs) + ' / ' + frame.thread;
      mark.style.left = percent(frame.atMs);
      chart.probes.append(mark);
      chart.replies.push({mark, atMs: frame.atMs});
      break;
    }
    case 'summary':
      fitScale(frame.elapsedMs);
      chart.output.textContent = ms(frame.elapsedMs);
      break;
    case 'result': {
      const run = frame.concurrent;
      $('saved').textContent = ms(frame.timeSavedMs);
      $('peak').textContent = run.peakInFlight + ' / ' + frame.concurrency;
      $('replies').textContent = run.probeReplies;
      $('errors').textContent = run.providerErrors;
      $('errors').classList.toggle('failed', run.providerErrors > 0);
      break;
    }
  }
}

async function run() {
  if (button.disabled) return;
  const params = new URLSearchParams(new FormData(form));
  reset();
  for (const control of form.elements) control.disabled = true;
  button.querySelector('span').textContent = 'Running...';
  if (!matchMedia('(prefers-reduced-motion: reduce)').matches) animate(performance.now());
  try {
    const response = await fetch('/demo/compare?' + params, {
      method: 'POST', headers: {Accept: 'application/x-ndjson'}, signal: AbortSignal.timeout(30000)
    });
    if (!response.ok) {
      if (response.status === 503) {
        connection.textContent = 'Busy';
        connection.className = '';
        error.textContent = (await response.json()).message;
        error.hidden = false;
        return;
      }
      throw new Error('The comparison returned HTTP ' + response.status + '.');
    }
    const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
    let buffer = '';
    let complete = false;
    while (true) {
      const {done, value} = await reader.read();
      if (done) break;
      const lines = (buffer + value).split('\n');
      buffer = lines.pop();
      for (const line of lines) {
        const frame = JSON.parse(line);
        update(frame);
        if (frame.event === 'result') complete = true;
      }
    }
    if (!complete) throw new Error('The comparison ended before all responses arrived.');
  } catch (cause) {
    connection.textContent = 'Interrupted';
    connection.className = 'offline';
    error.textContent = cause.message + ' Check the local server and run again.';
    error.hidden = false;
  } finally {
    cancelAnimationFrame(animation);
    for (const control of form.elements) control.disabled = false;
    button.querySelector('span').textContent = 'Run comparison';
  }
}

form.addEventListener('submit', event => {
  event.preventDefault();
  run();
});
form.addEventListener('change', reset);
run();
