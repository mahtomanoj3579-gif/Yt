const express = require('express');
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');

const PORT = process.env.PORT || 10000;
const API_KEY = process.env.API_KEY || '';
const HEIGHT = parseInt(process.env.VIDEO_HEIGHT || '720', 10);
const VBITRATE = process.env.VIDEO_BITRATE || '3000k';
const PRESET = process.env.FFMPEG_PRESET || 'veryfast';
const STATE_FILE = path.join(fs.existsSync('/data') ? '/data' : '/tmp', 'state.json');

let cfg = null;
let desired = false;
let proc = null;
let startedAt = null;
let restarts = 0;
let lastError = '';
let lastProgress = '';
let progressAt = 0;
let backoff = 2000;
let timer = null;

function saveState() {
  try { fs.writeFileSync(STATE_FILE, JSON.stringify({ desired, cfg })); } catch (e) {}
}
function loadState() {
  try {
    const s = JSON.parse(fs.readFileSync(STATE_FILE, 'utf8'));
    if (s.desired && s.cfg) { cfg = s.cfg; desired = true; }
  } catch (e) {}
}

function buildArgs() {
  const isHttp = /^https?:/i.test(cfg.sourceUrl);
  const a = ['-hide_banner', '-loglevel', 'warning', '-stats', '-re', '-stream_loop', '-1'];
  if (isHttp) a.push('-reconnect', '1', '-reconnect_streamed', '1', '-reconnect_delay_max', '5');
  a.push('-i', cfg.sourceUrl);
  if (process.env.COPY_MODE === '1') {
    a.push('-c:v', 'copy');
  } else {
    a.push('-vf', `scale=-2:${HEIGHT},format=yuv420p`,
      '-c:v', 'libx264', '-preset', PRESET, '-profile:v', 'high',
      '-b:v', VBITRATE, '-maxrate', VBITRATE, '-bufsize', '6000k',
      '-r', '30', '-g', '60', '-keyint_min', '60', '-sc_threshold', '0');
  }
  a.push('-c:a', 'aac', '-b:a', '128k', '-ar', '44100', '-ac', '2',
    '-flvflags', 'no_duration_filesize', '-f', 'flv', cfg.rtmpUrl);
  return a;
}

function launch() {
  timer = null;
  if (!desired || !cfg || proc) return;
  const p = spawn('ffmpeg', buildArgs(), { stdio: ['ignore', 'ignore', 'pipe'] });
  proc = p;
  startedAt = Date.now();
  progressAt = 0;
  const t0 = startedAt;
  p.stderr.on('data', (d) => {
    d.toString().split(/[\r\n]+/).forEach((l) => {
      if (!l.trim()) return;
      if (l.includes('frame=')) { lastProgress = l.trim(); progressAt = Date.now(); }
      else lastError = l.trim().replace(/rtmps?:\/\/\S+/g, '[hidden]').slice(0, 300);
    });
  });
  p.on('error', (e) => { lastError = String(e.message); });
  p.on('exit', () => {
    if (proc === p) proc = null;
    if (!desired) return;
    if (Date.now() - t0 > 60000) backoff = 2000;
    restarts++;
    timer = setTimeout(launch, backoff);
    backoff = Math.min(backoff * 2, 30000);
  });
}

function startLive(c) {
  stopProc();
  cfg = c; desired = true; backoff = 2000; restarts = 0; lastError = '';
  saveState();
  launch();
}
function stopProc() {
  if (timer) { clearTimeout(timer); timer = null; }
  if (proc) { try { proc.kill('SIGTERM'); } catch (e) {} }
}
function stopLive() {
  desired = false;
  stopProc();
  saveState();
}

function status() {
  let state = 'offline';
  if (desired) {
    if (!proc) state = 'reconnecting';
    else if (progressAt && Date.now() - progressAt < 15000) state = 'live';
    else state = 'starting';
  }
  return {
    state,
    uptimeSec: proc && startedAt ? Math.floor((Date.now() - startedAt) / 1000) : 0,
    restarts,
    progress: lastProgress,
    lastError
  };
}

const app = express();
app.use(express.json());
app.get('/health', (req, res) => res.send('ok'));
app.use((req, res, next) => {
  if (API_KEY && req.get('x-api-key') !== API_KEY) return res.status(401).json({ error: 'bad api key' });
  next();
});
app.post('/start', (req, res) => {
  const { rtmpUrl, sourceUrl } = req.body || {};
  if (!/^rtmps?:\/\//i.test(rtmpUrl || '')) return res.status(400).json({ error: 'rtmpUrl must start with rtmp:// or rtmps://' });
  if (!/^https?:\/\//i.test(sourceUrl || '')) return res.status(400).json({ error: 'sourceUrl must be a direct http(s) video link' });
  startLive({ rtmpUrl, sourceUrl });
  res.json(status());
});
app.post('/stop', (req, res) => { stopLive(); res.json(status()); });
app.get('/status', (req, res) => res.json(status()));

loadState();
if (desired) launch();
const server = app.listen(PORT, () => console.log('listening', PORT));
process.on('SIGTERM', () => { stopProc(); server.close(() => process.exit(0)); });
