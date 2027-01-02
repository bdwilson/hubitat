// Scrypted Connect — Hubitat bridge (Scrypted Script)
// Version: 0.4.0
//
// Install: Scrypted -> Plugins -> Scripts -> "+" -> paste this file -> SAVE
// (Save, not Run: Scrypted only stores a script on Save). The console prints
// the Bridge URL and Bridge Token to paste into the Hubitat "Scrypted Connect" app.
// Nothing in this file needs editing; Hubitat pushes its settings to the bridge.
//
// What it does
//   * Detections -> Hubitat. Listens to every camera's ObjectDetector events
//     (verified Scrypted NVR detections; raw "motion" and internal "clip" frames
//     are ignored). The first matching detection opens a session ("active");
//     the session closes ("inactive") after `gapSeconds` with no further matches.
//   * Hubitat -> Scrypted notification muting. Muting a camera adds it to
//     "Custom Notifications" on every Scrypted NVR notifier (phones, Mac, browser)
//     with no notification types selected. Recording and detection keep running.
//     If a camera is extended with the Advanced Notifier plugin, its own
//     per-camera "Notifications enabled" switch is turned off too (Advanced
//     Notifier ignores NVR custom notifications). `muteTarget` picks which:
//     auto (default: NVR + Advanced Notifier where present), nvr, advanced, both.
//     Unmuting restores exactly what was there before. Mutes can be timed or
//     indefinite and survive a Scrypted restart.
//   * Camera snapshots. Every camera gets a local snapshot link and, if turned on
//     in the Hubitat app, a cloud link through the Scrypted Cloud plugin. Image
//     tiles can't send the bearer token, so each link contains its own secret that
//     is only good for that camera's picture. `resetSnapshots` replaces them all.
//   * Last detection pictures, for the cameras chosen in the Hubitat app. Keeps one
//     picture per camera: the detection's own frame if Scrypted offers one, else a
//     snapshot taken when the detection starts.
//
// HTTP API (all under the Bridge URL; every call needs
// "Authorization: Bearer <token>" except GET on the bare URL
// and snapshot links, which carry their own secret):
//   GET  status                 -> bridge + camera state
//   POST config  {callback, classes, minScore, gapSeconds, muteTarget, cloudSnapshots,
//                lastDetectionCameras: [key, ...]}
//   POST mute    {cameras: [key|name, ...] | "all", seconds?}   (no seconds = until unmuted)
//   POST unmute  {cameras: [key|name, ...] | "all"}
//   POST resetSnapshots         -> every old snapshot link stops working
//   GET  snapshot/<secret>.jpg  -> JPEG

const VERSION = '0.4.0';
const IGNORED_CLASSES = new Set(['motion', 'clip']);
// Camera-native (e.g. Reolink) class names folded into Scrypted NVR's names.
const CLASS_ALIASES: Record<string, string> = { people: 'person', dog_cat: 'animal', car: 'vehicle' };
const MUTE_TARGETS = ['auto', 'nvr', 'advanced', 'both'];
const DEFAULT_CONFIG = { callback: '', classes: ['person', 'vehicle', 'animal', 'package'], minScore: 0.6, gapSeconds: 30, muteTarget: 'auto', cloudSnapshots: false, lastDetectionCameras: [] as string[] };
// Advanced Notifier (@apocaliss92/scrypted-advanced-notifier) camera mixin setting.
const AN_ENABLED_KEY = 'homeassistantMetadata:notificationsEnabled';
const CAMERA_RESCAN_MS = 60_000;
const SNAPSHOT_REUSE_MS = 3_000;    // share one picture between requests this close together
const SNAPSHOT_TIMEOUT_MS = 15_000;
const MAX_FRAME_FAILURES = 3;      // per detection; some cameras never offer the frame
const BETTER_FRAME_SCORE = 0.1;    // how much more confident a later frame must be to replace the picture
const MAX_TIMER_MS = 2_000_000_000; // setTimeout limit is ~24.8 days

const g: any = globalThis as any;
try { g.__scryptedConnectBridge?.dispose(); } catch { }

// ---------- persistence (Script device storage) ----------
const store = {
    get<T>(key: string, def: T): T {
        try { const v = localStorage.getItem(key); return v == null ? def : JSON.parse(v); } catch { return def; }
    },
    set(key: string, value: any) {
        if (value === undefined) localStorage.removeItem(key);
        else localStorage.setItem(key, JSON.stringify(value));
    },
};

let token: string = store.get('token', '');
if (!token) {
    token = require('crypto').randomBytes(16).toString('hex');
    store.set('token', token);
}

type Config = typeof DEFAULT_CONFIG;
const getConfig = (): Config => ({ ...DEFAULT_CONFIG, ...store.get<Partial<Config>>('config', {}) });

// ---------- cameras ----------
interface Cam { id: string; key: string; name: string; dev: any; hasDetector: boolean; hasPicture: boolean; }
let cameras = new Map<string, Cam>();   // key -> Cam

// Scrypted device ids can change when a camera is re-added, so cameras are keyed
// by plugin + native id, and API callers may also address them by name.
function cameraKey(d: any): string {
    return d.pluginId && d.nativeId ? `${d.pluginId}:${d.nativeId}` : `name:${d.name}`;
}

function scanCameras(): Map<string, Cam> {
    const found = new Map<string, Cam>();
    for (const id of Object.keys(systemManager.getSystemState())) {
        const d: any = systemManager.getDeviceById(id);
        if (!d?.interfaces?.includes(ScryptedInterface.VideoCamera)) continue;
        const key = cameraKey(d);
        found.set(key, {
            id, key, name: d.name, dev: d,
            hasDetector: d.interfaces.includes(ScryptedInterface.ObjectDetector),
            hasPicture: d.interfaces.includes(ScryptedInterface.Camera),
        });
    }
    return found;
}

function resolveCamera(ref: string): Cam | undefined {
    return cameras.get(ref) || [...cameras.values()].find(c => c.name === ref);
}

// ---------- detection sessions ----------
interface Session { cam: Cam; startMs: number; lastMs: number; classes: Set<string>; labels: Set<string>; maxScore: number; timer?: any; wantedRank: number; savedRank: number; triedSnapshot?: boolean; frameFailures: number; }
const sessions = new Map<string, Session>();   // camera key -> open session
const detectorListeners = new Map<string, any>(); // device id -> listener registration

function onDetections(cam: Cam, data: any, eventId?: string) {
    const cfg = getConfig();
    const wanted = new Set(cfg.classes);
    const hits = (data?.detections || [])
        .map((x: any) => ({ ...x, className: CLASS_ALIASES[x.className] || x.className }))
        .filter((x: any) => x.className && !IGNORED_CLASSES.has(x.className)
            && wanted.has(x.className) && (x.score ?? 1) >= cfg.minScore);
    if (!hits.length) return;

    const now = Date.now();
    let s = sessions.get(cam.key);
    const isNew = !s;
    if (!s) {
        s = { cam, startMs: now, lastMs: now, classes: new Set(), labels: new Set(), maxScore: 0, wantedRank: -1, savedRank: -1, frameFailures: 0 };
        sessions.set(cam.key, s);
    }
    const classCount = s.classes.size;
    s.lastMs = now;
    for (const x of hits) {
        s.classes.add(x.className);
        if (x.label) s.labels.add(String(x.label));
        s.maxScore = Math.max(s.maxScore, x.score ?? 1);
    }
    clearTimeout(s.timer);
    s.timer = setTimeout(() => endSession(cam.key), cfg.gapSeconds * 1000);

    if (isNew || s.classes.size > classCount)
        postToHubitat({ type: 'detection', state: 'active', update: !isNew, ...sessionPayload(s) });
    if (wantsLastDetection(cam)) pictureForDetection(s, hits, data.detectionId, eventId);
}

function endSession(key: string) {
    const s = sessions.get(key);
    if (!s) return;
    clearTimeout(s.timer);
    sessions.delete(key);
    postToHubitat({ type: 'detection', state: 'inactive', ...sessionPayload(s), durationSec: Math.round((s.lastMs - s.startMs) / 1000) });
}

function sessionPayload(s: Session) {
    return {
        camera: { key: s.cam.key, name: s.cam.name },
        classes: [...s.classes], labels: [...s.labels],
        maxScore: Math.round(s.maxScore * 100) / 100,
        startedAt: s.startMs,
    };
}

function refreshCameras() {
    cameras = scanCameras();
    const liveIds = new Set([...cameras.values()].map(c => c.id));
    for (const [id, reg] of detectorListeners) {
        if (!liveIds.has(id)) { try { reg.removeListener(); } catch { } detectorListeners.delete(id); }
    }
    for (const cam of cameras.values()) {
        if (!cam.hasDetector || detectorListeners.has(cam.id)) continue;
        // listenDevice (not systemManager.listen) is what receives the NVR's detection frames.
        detectorListeners.set(cam.id, systemManager.listenDevice(cam.id, ScryptedInterface.ObjectDetector,
            (_src: any, details: any, data: any) => {
                const current = [...cameras.values()].find(c => c.id === cam.id);
                if (current) onDetections(current, data, details?.eventId);
            }));
    }
}

// ---------- Hubitat callback ----------
let postChain: Promise<any> = Promise.resolve();   // keeps active/inactive in order
function postToHubitat(body: any) {
    const url = getConfig().callback;
    if (!url) return;
    postChain = postChain.then(async () => {
        const ctrl = new AbortController();
        const t = setTimeout(() => ctrl.abort(), 5000);
        try {
            const r = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal: ctrl.signal });
            if (!r.ok) console.warn(`Hubitat returned HTTP ${r.status} for ${body.type}`);
        } catch (e: any) {
            console.warn(`Hubitat post failed (${body.type}): ${e?.message || e}`);
        } finally { clearTimeout(t); }
    });
}

// ---------- notification muting ----------
// mutes[cameraKey] = { name, camId, until: epoch ms | null (indefinite),
//                      originals: { [notifierId]: { inCustom, value } } }
//                      advancedOriginal?: boolean (Advanced Notifier switch before mute) }
interface MuteRecord { name: string; camId: string; until: number | null; originals: Record<string, { inCustom: boolean; value: any }>; advancedOriginal?: boolean; }
const getMutes = () => store.get<Record<string, MuteRecord>>('mutes', {});
const muteTimers = new Map<string, any>();

let opChain: Promise<any> = Promise.resolve();   // serialize notifier setting writes
function serial<T>(fn: () => Promise<T>): Promise<T> {
    const p = opChain.then(fn, fn);
    opChain = p.catch(() => { });
    return p;
}

function nvrNotifiers(): any[] {
    return Object.keys(systemManager.getSystemState())
        .map(id => systemManager.getDeviceById(id) as any)
        .filter(d => d?.interfaces?.includes(ScryptedInterface.Notifier)
            && d.interfaces.includes(ScryptedInterface.Settings)
            && d.interfaces.includes('@scrypted/nvr:Notifier'));
}

async function settingValue(dev: any, key: string): Promise<any> {
    const settings = await dev.getSettings();
    return settings.find((s: any) => s.key === key)?.value;
}

async function silenceOnNotifier(n: any, camId: string, rec: MuteRecord) {
    const custom: string[] = (await settingValue(n, 'customCameras')) || [];
    const typesKey = `custom-notifications-${camId}`;
    if (!rec.originals[n.id]) {
        rec.originals[n.id] = { inCustom: custom.includes(camId), value: await settingValue(n, typesKey) };
    }
    if (!custom.includes(camId)) await n.putSetting('customCameras', [...custom, camId]);
    await n.putSetting(typesKey, []);
}

function muteNvr(target: string) { return target !== 'advanced'; }
function muteAdvanced(target: string) { return target !== 'nvr'; }

// Returns the camera's Advanced Notifier switch, or undefined if the camera isn't extended with it.
async function advancedEnabled(camId: string): Promise<boolean | undefined> {
    const dev: any = systemManager.getDeviceById(camId);
    if (!dev?.interfaces?.includes(ScryptedInterface.Settings)) return undefined;
    const v = await settingValue(dev, AN_ENABLED_KEY);
    return v === undefined ? undefined : v !== false && v !== 'false';
}

async function setAdvancedEnabled(camId: string, enabled: boolean) {
    const dev: any = systemManager.getDeviceById(camId);
    await dev?.putSetting(AN_ENABLED_KEY, enabled);
}

function muteCamera(cam: Cam, seconds?: number | null) {
    return serial(async () => {
        const mutes = getMutes();
        const until = seconds && seconds > 0 ? Date.now() + seconds * 1000 : null;
        let rec = mutes[cam.key];
        if (rec) {
            // already muted: indefinite wins, otherwise extend to the later end time
            rec.until = rec.until === null || until === null ? null : Math.max(rec.until, until);
        } else {
            rec = { name: cam.name, camId: cam.id, until, originals: {} };
        }
        mutes[cam.key] = rec;
        const target = getConfig().muteTarget;
        // Record originals before changing anything, so a crash mid-way can still be undone.
        if (muteNvr(target)) {
            for (const n of nvrNotifiers()) {
                try {
                    await silenceOnNotifier(n, rec.camId, rec);
                    store.set('mutes', mutes);
                } catch (e: any) { console.warn(`mute ${cam.name} on ${n.name} failed: ${e?.message || e}`); }
            }
        }
        if (muteAdvanced(target)) {
            try {
                const cur = await advancedEnabled(rec.camId);
                if (cur === undefined) {
                    if (target !== 'auto') console.warn(`${cam.name} is not extended with Advanced Notifier; nothing to mute there`);
                } else {
                    if (rec.advancedOriginal === undefined) { rec.advancedOriginal = cur; store.set('mutes', mutes); }
                    await setAdvancedEnabled(rec.camId, false);
                }
            } catch (e: any) { console.warn(`Advanced Notifier mute ${cam.name} failed: ${e?.message || e}`); }
        }
        store.set('mutes', mutes);
        scheduleUnmute(cam.key);
        console.log(`Muted notifications for ${cam.name} ${rec.until ? 'until ' + new Date(rec.until).toLocaleString() : 'until unmuted'}`);
        postToHubitat({ type: 'mute', camera: { key: cam.key, name: cam.name }, muted: true, until: rec.until });
    });
}

function unmuteCamera(key: string) {
    return serial(async () => {
        const mutes = getMutes();
        const rec = mutes[key];
        clearTimeout(muteTimers.get(key));
        muteTimers.delete(key);
        if (!rec) return;
        const typesKey = `custom-notifications-${rec.camId}`;
        for (const [nid, orig] of Object.entries(rec.originals)) {
            const n: any = systemManager.getDeviceById(nid);
            if (!n) continue;
            try {
                await n.putSetting(typesKey, orig.value);
                if (!orig.inCustom) {
                    const custom: string[] = (await settingValue(n, 'customCameras')) || [];
                    await n.putSetting('customCameras', custom.filter(id => id !== rec.camId));
                }
            } catch (e: any) { console.warn(`unmute ${rec.name} on ${n.name} failed: ${e?.message || e}`); }
        }
        if (rec.advancedOriginal !== undefined) {
            try { await setAdvancedEnabled(rec.camId, rec.advancedOriginal); }
            catch (e: any) { console.warn(`Advanced Notifier unmute ${rec.name} failed: ${e?.message || e}`); }
        }
        delete mutes[key];
        store.set('mutes', mutes);
        console.log(`Restored notifications for ${rec.name}`);
        postToHubitat({ type: 'mute', camera: { key, name: rec.name }, muted: false, until: null });
    });
}

function scheduleUnmute(key: string) {
    clearTimeout(muteTimers.get(key));
    muteTimers.delete(key);
    const rec = getMutes()[key];
    if (!rec || rec.until === null) return;
    const delay = rec.until - Date.now();
    if (delay <= 0) { unmuteCamera(key); return; }
    muteTimers.set(key, setTimeout(() => {
        const r = getMutes()[key];
        if (r && r.until !== null && r.until > Date.now()) scheduleUnmute(key);   // long mute: re-arm
        else unmuteCamera(key);
    }, Math.min(delay, MAX_TIMER_MS)));
}

// ---------- snapshots ----------
// Link secrets are derived from one stored secret, so they survive restarts and can all be
// replaced at once. Local and cloud links differ, so turning cloud links off really stops them.
type LinkKind = 'local' | 'cloud' | 'last-local' | 'last-cloud';

function newSnapshotSecret(): string {
    const s = require('crypto').randomBytes(32).toString('hex');
    store.set('snapshotSecret', s);
    return s;
}
let snapshotSecret: string = store.get('snapshotSecret', '') || newSnapshotSecret();

function snapshotPath(key: string, kind: LinkKind): string {
    const mac = require('crypto').createHmac('sha256', snapshotSecret).update(`${kind}:${key}`).digest('hex');
    return `snapshot/${mac.slice(0, 32)}.jpg`;
}

// The picture a link leads to, or undefined if it isn't a current link.
function pictureForRoute(route: string): { cam: Cam; get: () => Promise<Buffer> } | undefined {
    const cloud = getConfig().cloudSnapshots;
    const matches = (cam: Cam, local: LinkKind, remote: LinkKind) =>
        secretEquals(route, snapshotPath(cam.key, local)) || (cloud && secretEquals(route, snapshotPath(cam.key, remote)));
    for (const cam of cameras.values()) {
        if (cam.hasPicture && matches(cam, 'local', 'cloud')) return { cam, get: () => takeSnapshot(cam) };
        if (wantsLastDetection(cam) && matches(cam, 'last-local', 'last-cloud')) return { cam, get: () => readLastPicture(cam.key) };
    }
}

function withTimeout<T>(p: Promise<T>): Promise<T> {
    let timer: any;
    const limit = new Promise<T>((_, reject) => { timer = setTimeout(() => reject(new Error('timed out')), SNAPSHOT_TIMEOUT_MS); });
    return Promise.race([p, limit]).finally(() => clearTimeout(timer));
}

const snapshots = new Map<string, { picture: Promise<Buffer>; doneMs?: number }>();   // camera key -> latest request
function takeSnapshot(cam: Cam): Promise<Buffer> {
    const last = snapshots.get(cam.key);
    if (last && (last.doneMs === undefined || Date.now() - last.doneMs < SNAPSHOT_REUSE_MS)) return last.picture;
    const entry: { picture: Promise<Buffer>; doneMs?: number } = {
        // 'periodic' lets Scrypted answer from its cache and leaves sleeping battery cameras asleep.
        picture: withTimeout((async () => mediaManager.convertMediaObjectToBuffer(await cam.dev.takePicture({ reason: 'periodic' }), 'image/jpeg'))()),
    };
    const done = () => { entry.doneMs = Date.now(); };
    entry.picture.then(done, done);
    snapshots.set(cam.key, entry);
    return entry.picture;
}

// ---------- last detection pictures ----------
interface LastDetection { at: number; classes: string[]; labels: string[]; score: number; source: 'detection' | 'snapshot'; }
const getLastDetections = () => store.get<Record<string, LastDetection>>('lastDetections', {});

function wantsLastDetection(cam: Cam): boolean {
    return cam.hasDetector && getConfig().lastDetectionCameras.includes(cam.key);
}

async function lastPictureFile(key: string): Promise<string> {
    const dir = require('path').join(await mediaManager.getFilesPath(), 'scrypted-connect');
    await require('fs').promises.mkdir(dir, { recursive: true });
    return require('path').join(dir, require('crypto').createHash('sha256').update(key).digest('hex').slice(0, 32) + '.jpg');
}

async function readLastPicture(key: string): Promise<Buffer> {
    return require('fs').promises.readFile(await lastPictureFile(key));
}

// Only frames Scrypted decided to keep have a detectionId. Pictures are ranked so the best one of a
// detection wins whatever order they arrive in: a snapshot is 0, a detection frame is 1 + its confidence.
function pictureForDetection(s: Session, hits: any[], detectionId?: string, eventId?: string) {
    const score = Math.max(...hits.map(x => x.score ?? 1));
    if (detectionId && s.frameFailures < MAX_FRAME_FAILURES) {
        const rank = 1 + score;
        if (s.wantedRank < 1 || rank >= s.wantedRank + BETTER_FRAME_SCORE) capture(s, hits, score, rank, detectionId, eventId);
    } else if (s.wantedRank < 0) {
        capture(s, hits, score, 0);
    }
}

async function capture(s: Session, hits: any[], score: number, rank: number, detectionId?: string, eventId?: string): Promise<void> {
    const cam = s.cam;
    const source = detectionId ? 'detection' : 'snapshot';
    const at = Date.now();
    s.wantedRank = rank;
    try {
        const jpeg = await withTimeout((async () => {
            const mo = detectionId ? await cam.dev.getDetectionInput(detectionId, eventId) : await cam.dev.takePicture({ reason: 'event' });
            if (!mo) throw new Error('Scrypted returned no picture');
            return mediaManager.convertMediaObjectToBuffer(mo, 'image/jpeg') as Promise<Buffer>;
        })());
        if (!jpeg?.length) throw new Error('Scrypted returned an empty picture');
        await serialPicture(async () => {
            // Something better, or from a newer detection, may have been saved meanwhile.
            if (rank <= s.savedRank || !wantsLastDetection(cam) || (latestSaved.get(cam.key) ?? 0) > s.startMs) return;
            const file = await lastPictureFile(cam.key);
            await require('fs').promises.writeFile(file + '.tmp', jpeg);
            await require('fs').promises.rename(file + '.tmp', file);
            s.savedRank = rank;
            latestSaved.set(cam.key, s.startMs);
            const info: LastDetection = {
                at, source, score: Math.round(score * 100) / 100,
                classes: [...new Set<string>(hits.map(x => String(x.className)))],
                labels: [...new Set<string>(hits.filter(x => x.label).map(x => String(x.label)))],
            };
            store.set('lastDetections', { ...getLastDetections(), [cam.key]: info });
            console.log(`Last detection picture for ${cam.name}: ${info.classes.join(', ')} ${info.score}, from ${source === 'detection' ? 'the detection frame' : 'a snapshot'}, ${Math.round(jpeg.length / 1024)} KB`);
            postToHubitat({ type: 'lastDetection', camera: { key: cam.key, name: cam.name }, lastDetection: lastDetectionStatus(cam) });
        });
    } catch (e: any) {
        console.warn(`Last detection picture for ${cam.name} from ${source === 'detection' ? 'the detection frame' : 'a snapshot'} failed: ${e?.message || e}`);
        if (s.wantedRank === rank) s.wantedRank = Math.max(s.savedRank, 0);   // let a later frame try again
        if (source === 'detection') s.frameFailures++;
        if (source === 'detection' && s.savedRank < 0 && cam.hasPicture && !s.triedSnapshot) {
            s.triedSnapshot = true;
            const wanted = s.wantedRank;
            await capture(s, hits, score, 0);
            s.wantedRank = Math.max(s.wantedRank, wanted);
        }
    }
}

const latestSaved = new Map<string, number>();   // camera key -> start of the detection its picture is from
let pictureChain: Promise<any> = Promise.resolve();
function serialPicture(fn: () => Promise<void>): Promise<void> {
    const p = pictureChain.then(fn);
    pictureChain = p.catch(() => { });
    return p;
}

// Don't keep pictures of cameras that are no longer chosen.
function dropUnwantedPictures() {
    return serialPicture(async () => {
        const wanted = getConfig().lastDetectionCameras;
        for (const key of Object.keys(getLastDetections()).filter(k => !wanted.includes(k))) {
            await require('fs').promises.rm(await lastPictureFile(key), { force: true });
            const rest = getLastDetections();
            delete rest[key];
            store.set('lastDetections', rest);
        }
    }).catch((e: any) => console.warn(`Removing old detection pictures failed: ${e?.message || e}`));
}

function lastDetectionStatus(cam: Cam) {
    const info = wantsLastDetection(cam) ? getLastDetections()[cam.key] : undefined;
    return info ? { ...info, snapshotPath: snapshotPath(cam.key, 'last-local'), snapshotCloudUrl: cloudUrlFor(cam, 'last-cloud') } : null;
}

// ---------- cloud links ----------
// Cloud links come from the Scrypted Cloud plugin, one per picture and limited to that picture's path.
// They're stored so a link already pasted into a dashboard tile doesn't change when Scrypted restarts.
let cloudError: string | null = null;
let cloudRefreshing = false;
let cloudRefreshAgain = false;

type CloudKind = 'cloud' | 'last-cloud';
const cloudKey = (cam: Cam, kind: CloudKind) => kind === 'cloud' ? cam.key : `last:${cam.key}`;

function cloudUrlFor(cam: Cam, kind: CloudKind): string | null {
    if (!getConfig().cloudSnapshots || !(kind === 'cloud' ? cam.hasPicture : wantsLastDetection(cam))) return null;
    const url = store.get<Record<string, string>>('cloudUrls', {})[cloudKey(cam, kind)];
    return url && new URL(url).pathname.endsWith('/' + snapshotPath(cam.key, kind)) ? url : null;
}

const linksSummary = () => JSON.stringify([cloudError, ...[...cameras.values()].map(c => [cloudUrlFor(c, 'cloud'), cloudUrlFor(c, 'last-cloud')])]);

async function refreshCloudUrls() {
    if (cloudRefreshing) { cloudRefreshAgain = true; return; }
    if (!getConfig().cloudSnapshots) return;
    cloudRefreshing = true;
    const before = linksSummary();
    try {
        const base = await endpointManager.getLocalEndpoint(device.nativeId, { public: true, insecure: true });
        const links = [...cameras.values()].flatMap(cam => [
            ...(cam.hasPicture ? [{ cam, kind: 'cloud' as CloudKind }] : []),
            ...(wantsLastDetection(cam) ? [{ cam, kind: 'last-cloud' as CloudKind }] : []),
        ]);
        for (const { cam, kind } of links) {
            const local = Buffer.from(base + snapshotPath(cam.key, kind));
            const mo = await mediaManager.createMediaObject(local, ScryptedMimeTypes.LocalUrl);
            const url = await mediaManager.convertMediaObjectToUrl(mo, ScryptedMimeTypes.LocalUrl);
            const place = (u: string) => { const p = new URL(u); return p.origin + p.pathname; };
            const urls = store.get<Record<string, string>>('cloudUrls', {});
            const k = cloudKey(cam, kind);
            if (!urls[k] || place(urls[k]) !== place(url)) store.set('cloudUrls', { ...urls, [k]: url });
        }
        cloudError = null;
    } catch (e: any) {
        const msg = String(e?.message || e);
        if (msg !== cloudError) console.warn(`Cloud snapshot links unavailable (is the Scrypted Cloud plugin installed and logged in?): ${msg}`);
        cloudError = msg;
    } finally { cloudRefreshing = false; }
    if (linksSummary() !== before) postToHubitat({ type: 'hello', status: status() });
    if (cloudRefreshAgain) { cloudRefreshAgain = false; await refreshCloudUrls(); }   // settings changed meanwhile
}

async function resetSnapshotLinks() {
    snapshotSecret = newSnapshotSecret();
    store.set('cloudUrls', undefined);
    console.log('Snapshot links reset; all earlier links have stopped working');
}

// ---------- status ----------
function status() {
    const mutes = getMutes();
    const cfg = getConfig();
    return {
        version: VERSION,
        callbackConfigured: !!cfg.callback,
        config: { classes: cfg.classes, minScore: cfg.minScore, gapSeconds: cfg.gapSeconds, muteTarget: cfg.muteTarget, cloudSnapshots: cfg.cloudSnapshots },
        cloudSnapshots: { enabled: cfg.cloudSnapshots, error: cfg.cloudSnapshots ? cloudError : null },
        notifiers: nvrNotifiers().map(n => ({ id: n.id, name: n.name })),
        cameras: [...cameras.values()].map(c => ({
            key: c.key, name: c.name, id: c.id, hasDetector: c.hasDetector,
            active: sessions.has(c.key), classes: sessions.has(c.key) ? [...sessions.get(c.key)!.classes] : [],
            muted: !!mutes[c.key], until: mutes[c.key]?.until ?? null,
            snapshotPath: c.hasPicture ? snapshotPath(c.key, 'local') : null, snapshotCloudUrl: cloudUrlFor(c, 'cloud'),
            lastDetection: lastDetectionStatus(c),
        })),
    };
}

// ---------- HTTP ----------
function secretEquals(x: string, y: string): boolean {
    const a = Buffer.from(x), b = Buffer.from(y);
    return a.length === b.length && require('crypto').timingSafeEqual(a, b);
}

function tokenOk(request: any): boolean {
    const h = request.headers || {};
    const auth = String(h.authorization || h.Authorization || '');
    const supplied = auth.startsWith('Bearer ') ? auth.slice(7).trim() : '';
    return secretEquals(supplied, token);
}

function parseBody(request: any): any {
    if (!request.body) return {};
    if (typeof request.body === 'object') return request.body;
    try { return JSON.parse(String(request.body)); } catch { return {}; }
}

function camerasFrom(ref: any): Cam[] {
    if (ref === 'all') return [...cameras.values()];
    const refs: string[] = Array.isArray(ref) ? ref.map(String) : ref ? [String(ref)] : [];
    return refs.map(resolveCamera).filter((c): c is Cam => !!c);
}

class ScryptedConnectBridge extends ScryptedDeviceBase {
    async onRequest(request: any, response: any) {
        const send = (code: number, obj: any) =>
            response.send(JSON.stringify(obj), { code, headers: { 'Content-Type': 'application/json' } });
        try {
            const path = String(request.url || '').split('?')[0];
            const route = (path.split('/public/')[1] || '').replace(/\/+$/, '');
            if (!route) return send(200, { scryptedConnect: VERSION });
            if (route.startsWith('snapshot/')) {
                const picture = pictureForRoute(route);
                if (!picture) return send(404, { error: 'unknown snapshot link' });
                try {
                    const jpeg = await picture.get();
                    // A dashboard that adds its own _t= timestamp reuses the URL when it wants the same picture
                    // again (e.g. redrawing its tiles), so let the browser keep that one.
                    const stamped = /[?&]_t=/.test(String(request.url));
                    const cache = stamped ? 'private, max-age=3600' : 'no-store';
                    return response.send(jpeg, { code: 200, headers: { 'Content-Type': 'image/jpeg', 'Cache-Control': cache } });
                } catch (e: any) {
                    console.warn(`picture of ${picture.cam.name} failed: ${e?.message || e}`);
                    return send(503, { error: 'snapshot unavailable' });
                }
            }
            if (!tokenOk(request)) return send(401, { error: 'bad or missing bearer token' });

            const body = parseBody(request);
            switch (route) {
                case 'status':
                    return send(200, status());
                case 'config': {
                    const cur = getConfig();
                    const next: Config = {
                        callback: typeof body.callback === 'string' && /^https?:\/\//.test(body.callback) ? body.callback : cur.callback,
                        classes: Array.isArray(body.classes) && body.classes.length ? body.classes.map(String) : cur.classes,
                        minScore: Number.isFinite(+body.minScore) && body.minScore !== null && body.minScore !== '' ? Math.min(1, Math.max(0, +body.minScore)) : cur.minScore,
                        gapSeconds: Number.isFinite(+body.gapSeconds) && +body.gapSeconds >= 5 ? Math.round(+body.gapSeconds) : cur.gapSeconds,
                        muteTarget: MUTE_TARGETS.includes(body.muteTarget) ? body.muteTarget : cur.muteTarget,
                        cloudSnapshots: typeof body.cloudSnapshots === 'boolean' ? body.cloudSnapshots : cur.cloudSnapshots,
                        lastDetectionCameras: Array.isArray(body.lastDetectionCameras) ? body.lastDetectionCameras.map(String) : cur.lastDetectionCameras,
                    };
                    store.set('config', next);
                    dropUnwantedPictures();
                    refreshCloudUrls();   // in the background; new links reach Hubitat in a 'hello' event
                    return send(200, status());
                }
                case 'mute': {
                    const cams = camerasFrom(body.cameras);
                    if (!cams.length) return send(404, { error: 'no matching cameras', cameras: body.cameras });
                    const seconds = body.seconds === undefined || body.seconds === null ? null : Number(body.seconds);
                    for (const c of cams) await muteCamera(c, seconds);
                    return send(200, status());
                }
                case 'unmute': {
                    const keys = body.cameras === 'all' ? Object.keys(getMutes()) : camerasFrom(body.cameras).map(c => c.key);
                    for (const k of keys) await unmuteCamera(k);
                    return send(200, status());
                }
                case 'resetSnapshots': {
                    if (request.method !== 'POST') return send(405, { error: 'use POST' });
                    await resetSnapshotLinks();
                    refreshCloudUrls();
                    return send(200, status());
                }
                default:
                    return send(404, { error: `unknown route ${route}` });
            }
        } catch (e: any) {
            console.error('request failed', e);
            return send(500, { error: String(e?.message || e) });
        }
    }
}

// ---------- startup / shutdown ----------
refreshCameras();
const rescan = setInterval(refreshCameras, CAMERA_RESCAN_MS);
for (const key of Object.keys(getMutes())) scheduleUnmute(key);   // resume or expire mutes

g.__scryptedConnectBridge = {
    dispose() {
        clearInterval(rescan);
        for (const reg of detectorListeners.values()) { try { reg.removeListener(); } catch { } }
        detectorListeners.clear();
        for (const key of [...sessions.keys()]) endSession(key);   // don't leave Hubitat sensors stuck active
        for (const t of muteTimers.values()) clearTimeout(t);
        muteTimers.clear();
    },
};

(async () => {
    const url = await endpointManager.getLocalEndpoint(device.nativeId, { public: true, insecure: true });
    console.log(`Scrypted Connect bridge ${VERSION} running: ${cameras.size} cameras, ${nvrNotifiers().length} NVR notifiers, ${Object.keys(getMutes()).length} active mutes`);
    console.log(`Bridge URL:   ${url}`);
    console.log(`Bridge Token: ${token}`);
    postToHubitat({ type: 'hello', status: status() });
    refreshCloudUrls();
})();

export default ScryptedConnectBridge;
