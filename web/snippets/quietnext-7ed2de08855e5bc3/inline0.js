
const DB = "quietnext-library", STORE = "kv", KEY = "snapshot";
let _db = null;
function open() {
  if (_db) return Promise.resolve(_db);
  return new Promise((resolve, reject) => {
    const r = indexedDB.open(DB, 1);
    r.onupgradeneeded = () => { const d = r.result; if (!d.objectStoreNames.contains(STORE)) d.createObjectStore(STORE); };
    r.onsuccess = () => { _db = r.result; resolve(_db); };
    r.onerror = () => reject(r.error);
  });
}
export function qn_load() {
  return open().then(db => new Promise((resolve, reject) => {
    const q = db.transaction(STORE, "readonly").objectStore(STORE).get(KEY);
    q.onsuccess = () => resolve(q.result ? new Uint8Array(q.result) : null);
    q.onerror = () => reject(q.error);
  })).catch(() => null);
}
export function qn_save(bytes) {
  return open().then(db => new Promise((resolve, reject) => {
    const tx = db.transaction(STORE, "readwrite");
    tx.objectStore(STORE).put(bytes, KEY);
    tx.oncomplete = () => resolve(true);
    tx.onerror = () => reject(tx.error);
  }));
}
export function qn_wait(ms) { return new Promise(r => setTimeout(r, ms)); }
