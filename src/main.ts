import { registerPlugin, type PluginListenerHandle } from '@capacitor/core';

interface SparkEvent {
  peerId: string;
  peerName: string;
  count: number;
  lastDay: number;
  status: 'new' | 'continued' | 'already_sparked_today' | 'restarted';
  timeVerified: boolean;
  peerReceiptValid: boolean;
  role: 'READER' | 'HCE';
}

interface StreakItem {
  peerId: string;
  peerName: string;
  count: number;
  lastDay: number;
  sparkedToday: boolean;
  isAlive: boolean;
}

interface TorchNfcPlugin {
  startEngine(opts: { displayName: string }): Promise<{
    status: string;
    userId: string;
    displayName: string;
    clockVerified: boolean;
  }>;
  updateDisplayName(opts: { displayName: string }): Promise<{ displayName: string }>;
  stopEngine(): Promise<{ status: string }>;
  syncClock(): Promise<{ synced: boolean; clockVerified: boolean; epochSec: number }>;
  getStreaks(): Promise<{ streaks: StreakItem[]; todayDay: number }>;
  addListener(event: 'spark', cb: (data: SparkEvent) => void): Promise<PluginListenerHandle>;
  addListener(event: 'nfcStatus', cb: (data: { code: string }) => void): Promise<PluginListenerHandle>;
  addListener(
    event: 'clockStatus',
    cb: (data: { synced: boolean; clockVerified: boolean; epochSec: number }) => void
  ): Promise<PluginListenerHandle>;
}

const TorchNfc = registerPlugin<TorchNfcPlugin>('TorchNfc');

document.querySelector<HTMLDivElement>('#app')!.innerHTML = `
  <style>
    * { box-sizing: border-box; font-family: system-ui, -apple-system, sans-serif; }
    body { margin: 0; background: #0e0e11; color: #f4f4f5; }
    .wrap { max-width: 480px; margin: 0 auto; padding: 20px 16px 40px; }
    .card { background: #18181d; border: 1px solid #27272f; border-radius: 14px; padding: 14px; margin-bottom: 14px; }
    .row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
    .badge { font-size: 12px; padding: 4px 10px; border-radius: 99px; font-weight: 600; }
    .ok { background: #143625; color: #4ade80; }
    .warn { background: #3b2a10; color: #fbbf24; }
    .err { background: #3b1219; color: #f87171; }
    .torch-ring {
      width: 96px; height: 96px; margin: 14px auto; border-radius: 50%;
      background: #231814; border: 2px solid #f97316;
      display: flex; align-items: center; justify-content: center; font-size: 40px;
      transition: transform 0.2s ease;
    }
    .torch-ring.pulse { transform: scale(1.18); border-color: #fde047; }
    input {
      flex: 1; background: #0e0e11; color: #fff; border: 1px solid #32323c;
      border-radius: 8px; padding: 8px 10px; font-size: 14px;
    }
    button {
      background: #f97316; color: #111; border: none; border-radius: 8px;
      padding: 8px 12px; font-weight: 700; font-size: 13px; cursor: pointer;
    }
    button.sec { background: #27272f; color: #e4e4e7; }
    .streak-item {
      display: flex; justify-content: space-between; align-items: center;
      padding: 10px 0; border-bottom: 1px solid #24242c;
    }
    .streak-item:last-child { border-bottom: none; }
    .muted { color: #9ca3af; font-size: 12px; }
    pre {
      background: #09090b; color: #a3e635; padding: 10px; border-radius: 10px;
      font-size: 11px; max-height: 180px; overflow-y: auto; white-space: pre-wrap; margin: 0;
    }
  </style>

  <div class="wrap">
    <div class="row" style="margin-bottom: 12px;">
      <h2 style="margin:0;">Torch Streak</h2>
      <span id="clockBadge" class="badge warn">Clock: Syncing...</span>
    </div>

    <div class="card" style="text-align:center;">
      <div id="torchIcon" class="torch-ring">🔥</div>
      <div id="engineStatus" style="font-weight:600;">Menyalakan NFC...</div>
      <div id="uidText" class="muted" style="margin-top:4px;">ID: -</div>
    </div>

    <div class="card">
      <div class="muted" style="margin-bottom:6px;">Nama Tampilan (maks 16 byte)</div>
      <div class="row">
        <input id="nameInput" maxlength="16" placeholder="Nama kamu..." />
        <button id="saveNameBtn">Simpan</button>
        <button id="syncClockBtn" class="sec">Sync Jam</button>
      </div>
    </div>

    <div class="card">
      <div class="row" style="margin-bottom:6px;">
        <strong>Obor Aktif</strong>
        <span id="streakTotal" class="muted">0 teman</span>
      </div>
      <div id="streakList" class="muted">Belum ada streak. Tempelkan 2 HP yang sama-sama buka aplikasi ini.</div>
    </div>

    <div class="card">
      <div class="muted" style="margin-bottom:6px;">Log Handshake</div>
      <pre id="log"></pre>
    </div>
  </div>
`;

const logEl = document.querySelector<HTMLPreElement>('#log')!;
const engineStatusEl = document.querySelector<HTMLDivElement>('#engineStatus')!;
const uidTextEl = document.querySelector<HTMLDivElement>('#uidText')!;
const clockBadgeEl = document.querySelector<HTMLSpanElement>('#clockBadge')!;
const torchIconEl = document.querySelector<HTMLDivElement>('#torchIcon')!;
const streakListEl = document.querySelector<HTMLDivElement>('#streakList')!;
const streakTotalEl = document.querySelector<HTMLSpanElement>('#streakTotal')!;
const nameInputEl = document.querySelector<HTMLInputElement>('#nameInput')!;
const saveNameBtn = document.querySelector<HTMLButtonElement>('#saveNameBtn')!;
const syncClockBtn = document.querySelector<HTMLButtonElement>('#syncClockBtn')!;

function log(msg: string) {
  const time = new Date().toLocaleTimeString();
  logEl.textContent = `[${time}] ${msg}\n` + logEl.textContent;
}

function setClockBadge(verified: boolean) {
  clockBadgeEl.className = `badge ${verified ? 'ok' : 'warn'}`;
  clockBadgeEl.textContent = verified ? 'Clock: Verified (NTP)' : 'Clock: Offline Local';
}

function pulseTorch() {
  torchIconEl.classList.add('pulse');
  setTimeout(() => torchIconEl.classList.remove('pulse'), 350);
}

async function renderStreaks() {
  try {
    const { streaks } = await TorchNfc.getStreaks();
    streakTotalEl.textContent = `${streaks.length} teman`;
    if (streaks.length === 0) {
      streakListEl.innerHTML =
        '<div class="muted">Belum ada streak. Tempelkan 2 HP yang sama-sama buka aplikasi ini.</div>';
      return;
    }

    streakListEl.innerHTML = streaks
      .map((s) => {
        const dot = s.sparkedToday
          ? '<span class="badge ok">Menyala hari ini</span>'
          : s.isAlive
            ? '<span class="badge warn">Perlu ditempel hari ini</span>'
            : '<span class="badge err">Padam</span>';
        return `
          <div class="streak-item">
            <div>
              <div style="font-weight:600;">${escapeHtml(s.peerName)}</div>
              <div class="muted">${s.peerId}</div>
            </div>
            <div style="text-align:right;">
              <div style="font-weight:700; font-size:16px;">🔥 ${s.count}</div>
              <div style="margin-top:4px;">${dot}</div>
            </div>
          </div>
        `;
      })
      .join('');
  } catch (err) {
    log(`Gagal load streaks: ${String(err)}`);
  }
}

function escapeHtml(str: string): string {
  return str.replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[c]!));
}

async function boot() {
  const savedName = localStorage.getItem('torch_name') || 'PenjagaObor';
  nameInputEl.value = savedName;

  saveNameBtn.addEventListener('click', async () => {
    const name = nameInputEl.value.trim() || 'Anon';
    localStorage.setItem('torch_name', name);
    try {
      const res = await TorchNfc.updateDisplayName({ displayName: name });
      nameInputEl.value = res.displayName;
      log(`Nama diubah ke "${res.displayName}"`);
    } catch (err) {
      log(`Gagal ubah nama: ${String(err)}`);
    }
  });

  syncClockBtn.addEventListener('click', async () => {
    log('Sinkronisasi waktu NTP/HTTPS...');
    try {
      const res = await TorchNfc.syncClock();
      setClockBadge(res.clockVerified);
      log(res.synced ? 'Waktu berhasil diverifikasi.' : 'Gagal kontak server waktu (offline).');
    } catch (err) {
      log(`Error sync clock: ${String(err)}`);
    }
  });

  await TorchNfc.addListener('clockStatus', (data) => {
    setClockBadge(data.clockVerified);
  });

  await TorchNfc.addListener('spark', async (ev) => {
    pulseTorch();
    navigator.vibrate?.([40, 30, 90]);
    const sigTag = ev.peerReceiptValid ? 'ECDSA OK' : 'First/Reset';
    log(
      `🔥 SPARK [${ev.role}] dgn ${ev.peerName} -> Streak ${ev.count} (${ev.status}, ${sigTag})`
    );
    await renderStreaks();
  });

  await TorchNfc.addListener('nfcStatus', ({ code }) => {
    if (code === 'peer_app_closed') {
      log('⚠️ Temanmu terdeteksi, tapi aplikasinya belum dibuka di layar.');
    } else if (code === 'clock_mismatch') {
      log('⛔ Selisih jam terlalu jauh. Pastikan minimal 1 HP sudah Sync Jam.');
    } else if (code === 'receipt_mismatch') {
      log('⛔ Rekonsiliasi ditolak (indikasi data lokal tidak sinkron/diubah).');
    }
  });

  try {
    const info = await TorchNfc.startEngine({ displayName: savedName });
    engineStatusEl.textContent = 'Obor Siap! Tempelkan punggung 2 HP.';
    uidTextEl.textContent = `Hardware ID: ${info.userId}`;
    setClockBadge(info.clockVerified);
    log(`Engine aktif (${info.userId})`);
    await renderStreaks();
  } catch (err) {
    engineStatusEl.textContent = 'NFC tidak aktif / tidak didukung';
    log(`❌ ${String(err)}`);
  }
}

boot();
